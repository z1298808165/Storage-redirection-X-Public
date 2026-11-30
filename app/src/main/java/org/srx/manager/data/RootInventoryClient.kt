package org.srx.manager.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.topjohnwu.superuser.ipc.RootService
import java.io.DataInputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** 等待 root 服务绑定完成的预算；必须大于 libsu `Shell.Builder` 默认的 20 秒 su 启动超时。 */
private const val InventoryConnectTimeoutMs = 30_000L

/** 复用 RootService 绑定，并在 IO dispatcher 上执行 Binder 查询及有界管道读取。 */
internal class RootInventoryClient(private val context: Context) : PackageInventory {
  // 连接状态只在主线程访问；同一轮并发请求共享同一个绑定。
  private inner class Connection : ServiceConnection {
    val ready = CompletableDeferred<IAppInventory>()

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
      ready.complete(IAppInventory.Stub.asInterface(binder))
    }

    override fun onServiceDisconnected(name: ComponentName) {
      if (connection === this) connection = null
      ready.completeExceptionally(IOException("应用查询服务已断开"))
    }

    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)

    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
  }

  private var connection: Connection? = null

  private suspend fun <T> call(block: suspend (IAppInventory) -> T): T =
      withContext(Dispatchers.Main.immediate) {
        val current =
            connection
                ?: Connection().also { pending ->
                  try {
                    RootService.bind(Intent(context, AppInventoryService::class.java), pending)
                  } catch (error: RuntimeException) {
                    // su 不可用/被拒绝时 libsu 抛的是 RuntimeException（NoShellException 等），
                    // 不转成 IOException 的话上层只会当成"不可重试的错误"，一次失败就定格。
                    throw IOException(
                        "无法连接应用查询服务：${error.message ?: error.javaClass.simpleName}",
                        error,
                    )
                  }
                  connection = pending
                }
        var connected = false
        try {
          // 这里的等待必须比 libsu 自己的 su 启动预算长：Shell.Builder 默认超时是 20 秒，
          // 以前写成 15 秒，慢机上「su 还在起、libsu 还没放弃」时我们先判超时，绑定被解除、
          // root 进程随后才起来，于是首屏稳定地报"连接应用查询服务超时"。
          val service =
              withTimeoutOrNull(InventoryConnectTimeoutMs) { current.ready.await() }
                  ?: throw IOException("连接应用查询服务超时（${InventoryConnectTimeoutMs}ms）")
          connected = true
          withContext(Dispatchers.IO) { block(service) }
        } catch (error: Exception) {
          if (connection === current && shouldUnbindInventoryService(error, connected)) close()
          throw error
        }
      }

  override fun close() {
    val current = connection ?: return
    connection = null
    RootService.unbind(current)
  }

  override suspend fun listUsers() = call { service -> parseUserIdentities(service.listUsers()) }

  override suspend fun query(user: UserIdentity, names: Set<String>, all: Boolean) =
      call { service ->
        val pipe =
            service.query(user.id, user.serial, names.toTypedArray(), all)
                ?: throw IOException("应用查询服务没有返回数据")
        readInventory(pipe, user)
      }
}

internal fun shouldUnbindInventoryService(error: Exception, connected: Boolean): Boolean =
    error !is CancellationException && (!connected || error is RemoteException)

internal suspend fun readInventory(
    pipe: ParcelFileDescriptor,
    user: UserIdentity,
    timeoutMs: Long = 30_000,
): InventoryResult = supervisorScope {
  // 取消或超时时先关闭读端，再等待子协程结束，解除对端 pipe 写入可能造成的阻塞。
  val reader =
      async(Dispatchers.IO) {
        DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pipe).buffered()).use { input ->
          try {
            InventoryWire.read(input, user)
          } finally {
            pipe.checkError()
          }
        }
      }
  try {
    withTimeout(timeoutMs) { reader.await() }
        .also { result -> if (result.user != user) throw IOException("用户身份已变化") }
  } catch (error: TimeoutCancellationException) {
    closeInventoryReader(pipe)
    withContext(NonCancellable) { reader.cancelAndJoin() }
    throw IOException("读取应用清单超时", error)
  } catch (error: CancellationException) {
    closeInventoryReader(pipe)
    withContext(NonCancellable) { reader.cancelAndJoin() }
    throw error
  } finally {
    closeInventoryReader(pipe)
  }
}

private fun closeInventoryReader(pipe: ParcelFileDescriptor) {
  try {
    pipe.close()
  } catch (_: IOException) {} catch (_: RuntimeException) {}
}
