package org.srx.manager

import android.content.Context
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.srx.manager.data.SrxIconOverlayClient

/**
 * 用运行时 RRO（fabricated overlay）把桌面图标改成当前主题色。
 *
 * 原理：图标读的是「包 + 资源 id 解析成什么」。四个颜色在 `values/overlayable.xml` 里声明为可覆盖，系统 FabricatedOverlay（Android 13
 * 兼容路径为 `cmd overlay fabricate`）能在**不碰 APK** 的前提下改掉它们的值——不需要重新签名、不需要重装。
 *
 * 约束：需要 root。Android 14+ 使用系统级持久 FRRO，owner 为当前管理包，四条颜色在同一个事务里注册并启用给所有已安装管理 App 的现存用户； Android 13
 * 仍使用 `cmd overlay fabricate` 兼容路径（四条临时 overlay，重启后不保证保留）。
 *
 * **两件事分开做**：
 * - 写 overlay（[syncLauncherIcon]）：`onStop` 时写，用户已经离开界面，写的是资源值，界面不会重建；闪屏下次冷启动就生效。
 * - 重建桌面（[requestLauncherRefresh]）：桌面把图标位图缓存在自己的进程里，只对包级事件或进程重建重读， RRO
 *   改了它的解析表也不会重画。重启桌面必然带来一次主页重绘，所以**只由用户手动触发**，不进自动流程。
 */
internal object SrxThemeOverlay {

  /**
   * 进程级作用域：同步发生在 Activity 退到后台之后，用 `lifecycleScope` 会随 onDestroy 取消（用户上滑清任务时表现为「改了色但桌面没变」）， 这里与
   * Activity 生命周期解耦。
   */
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val syncMutex = Mutex()

  /** 最近一次请求的底色；旧任务会在拿锁后自行跳过，避免并发 onStop 乱序覆盖新色。 */
  @Volatile private var requestedTile: Int? = null

  /** 上一次**成功**写入且仍为最新请求的底色；同色直接返回。 */
  @Volatile private var appliedTile: Int? = null

  /**
   * 用户手动点击「刷新桌面图标」时调用：先把当前配色写进 overlay，再结束桌面进程让它重新读。
   *
   * 点击时用户可能还停在主题页（`onStop` 没跑过），所以这里要先写一次。写入失败就没必要重启桌面， 省掉一次无意义的主页重绘。
   */
  fun requestLauncherRefresh(context: Context, tile: Int) {
    val app = context.applicationContext
    requestedTile = tile
    scope.launch {
      syncMutex.withLock {
        if (requestedTile != tile) return@withLock
        if (!writeTile(app, tile)) {
          toast(app, "刷新失败：无法写入系统图标图层")
          return@withLock
        }
        if (requestedTile != tile) return@withLock
        val restarted =
            runCatching { SrxIconOverlayClient.restartLauncher(app) }.getOrNull() == true
        toast(app, if (restarted) "桌面已刷新，图标会立即生效" else "刷新失败：无法重建桌面进程")
      }
    }
  }

  /**
   * 把当前底色写进 overlay（不重启桌面）。
   *
   * 由 `onStop` 调用：用户此刻已经离开界面，写 overlay 不会影响他看到的画面。桌面图标要等用户点「刷新桌面图标」才更新； 闪屏在下一次冷启动时就会用上这里的颜色。
   */
  fun syncLauncherIcon(context: Context, tile: Int) {
    if (tile == appliedTile) {
      Log.d(IconOverlayLogTag, "底色未变，跳过同步：#${Integer.toHexString(tile)}")
      return
    }
    Log.i(
        IconOverlayLogTag,
        "开始同步：tile=#${Integer.toHexString(tile)} 上次=${appliedTile?.let { "#${Integer.toHexString(it)}" }}",
    )
    val app = context.applicationContext
    requestedTile = tile
    scope.launch {
      syncMutex.withLock {
        if (requestedTile != tile) return@withLock
        writeTile(app, tile)
      }
    }
  }

  /** 把底色写进 overlay（fabricate + 幂等启用 + 回读校验）。返回是否真的写成功了。 */
  private suspend fun writeTile(app: Context, tile: Int): Boolean {
    val applied =
        runCatching {
              SrxIconOverlayClient.apply(app, app.packageName, SrxIconPalette.colorsFromTile(tile))
            }
            .getOrNull() == true
    if (!applied) {
      Log.w(IconOverlayLogTag, "同步桌面图标失败：tile=#${Integer.toHexString(tile)}")
      return false
    }
    if (requestedTile == tile) appliedTile = tile
    Log.i(IconOverlayLogTag, "同步完成：#${Integer.toHexString(tile)}")
    return true
  }

  private suspend fun toast(app: Context, message: String) {
    withContext(Dispatchers.Main) { Toast.makeText(app, message, Toast.LENGTH_SHORT).show() }
  }
}
