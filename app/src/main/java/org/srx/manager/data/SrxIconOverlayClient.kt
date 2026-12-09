package org.srx.manager.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.topjohnwu.superuser.ipc.RootService
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.srx.manager.IconOverlayLogTag

/**
 * 让 root 服务去写图标的 RRO 覆盖。
 *
 * 主进程不直接持有长期 root shell；绑定 RootService 后，由服务在需要执行 `cmd overlay` 时再进入 su 域。 RootService 自身运行在
 * `u:r:ksu:s0`，该域直接执行 `cmd overlay` 不可靠。
 */
internal object SrxIconOverlayClient {

  private const val CONNECT_TIMEOUT_MS = 30_000L

  /** colors 依次对应 ic_tile / ic_bar / ic_dot_top / ic_dot_bottom。 */
  suspend fun apply(context: Context, packageName: String, colors: IntArray): Boolean =
      withService(context, "同步图标") { it.applyIconOverlay(packageName, colors) } == true

  /** 结束桌面进程让它重新读图标；只由用户手动触发。 */
  suspend fun restartLauncher(context: Context): Boolean =
      withService(context, "刷新桌面图标") { it.restartLauncher() } == true

  /**
   * 绑定 root 服务、跑一段调用、再解绑。
   *
   * 绑定/解绑必须在主线程（libsu 的要求），调用本身在 IO；任何一步失败都返回 null， 让调用方按「没做成」处理，而不是让异常冒出来把进程崩掉。
   */
  private suspend fun <T> withService(
      context: Context,
      what: String,
      block: (IAppInventory) -> T,
  ): T? =
      withContext(Dispatchers.IO) {
        val ready = CompletableDeferred<IAppInventory>()
        val connection =
            object : ServiceConnection {
              override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                ready.complete(IAppInventory.Stub.asInterface(binder))
              }

              override fun onServiceDisconnected(name: ComponentName) {
                ready.completeExceptionally(IOException("root 服务已断开"))
              }

              override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)

              override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
            }
        // bind 本身也可能抛（root 被拒、服务未声明等），必须在这里兜住。
        val bound =
            withContext(Dispatchers.Main) {
              runCatching {
                    RootService.bind(Intent(context, AppInventoryService::class.java), connection)
                  }
                  .isSuccess
            }
        if (!bound) {
          Log.w(IconOverlayLogTag, "$what：root 服务绑定失败")
          return@withContext null
        }
        try {
          block(withTimeout(CONNECT_TIMEOUT_MS) { ready.await() })
        } catch (error: Exception) {
          // 失败要可观测：root 被拒 / 服务断开 / 超时都在这里收口，静默返回会让「图标没变」无从排查。
          Log.w(IconOverlayLogTag, "$what：root 服务调用失败", error)
          null
        } finally {
          withContext(Dispatchers.Main) { runCatching { RootService.unbind(connection) } }
        }
      }
}
