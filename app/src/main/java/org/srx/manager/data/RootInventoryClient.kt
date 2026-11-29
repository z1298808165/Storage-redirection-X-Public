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
                ?: Connection().also {
                  RootService.bind(Intent(context, AppInventoryService::class.java), it)
                  connection = it
                }
        var connected = false
        try {
          val service =
              withTimeoutOrNull(15000) { current.ready.await() } ?: throw IOException("连接应用查询服务超时")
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
