package org.srx.manager.data

import android.content.ComponentName
import android.content.pm.PackageManager
import android.util.Log
import org.srx.manager.IconOverlayLogTag
import org.srx.manager.root.shellQuote

/**
 * 图标配色资源与它对应的旧版 overlay 名。
 *
 * 合成一个列表而不是两个平行数组：两者必须一一对应，拆成两份时任何一边增删都会静默错位。顺序同时是 colors 数组的顺序（tile / bar / dot_top /
 * dot_bottom），改动要同步 [org.srx.manager.SrxIconPalette]。
 *
 * Android 14+ 使用 [SrxPersistentIconOverlay]，四条资源共用一个持久 overlay；这里的 overlay 名只服务 Android 13 兼容路径。
 */
internal val IconOverlayResources =
    listOf(
        "ic_tile" to "srx_icon_tile",
        "ic_bar" to "srx_icon_bar",
        "ic_dot_top" to "srx_icon_top",
        "ic_dot_bottom" to "srx_icon_bottom",
    )

internal const val IconOverlayableName = "ThemeIcon"

private val LegacyIconOverlayOwners = listOf("com.android.shell", "android", "root")

/**
 * `cmd overlay fabricate` 命令行里的 CONFIG 参数（配置位掩码）。
 *
 * 取 AOSP 示例里的通用值 0x1c：覆盖对所有配置生效，深色模式与不同密度下都不会退回兜底色。改这个值必须重新验证浅色、深色与各密度下的实际取图结果。
 */
private const val IconOverlayConfigFlags = "0x1c"
private const val IconRefreshClass = "org.srx.manager.IconRefresh"

/** 生成 Android 13 兼容路径的一次写入命令。 */
internal fun buildIconOverlayApplyScript(packageName: String, colors: IntArray): String {
  require(colors.size == IconOverlayResources.size)
  val target = shellQuote(packageName)
  return buildString {
    IconOverlayResources.forEachIndexed { index, (resource, name) ->
      val argb = String.format("0x%08X", colors[index])
      append("/system/bin/cmd overlay fabricate --target-name ")
      append(IconOverlayableName)
      append(" --target ")
      append(target)
      append(" --name ")
      append(name)
      append(' ')
      append(shellQuote("$packageName:color/$resource"))
      append(' ')
      append(IconOverlayConfigFlags)
      append(' ')
      append(argb)
      append("; ")
      // 不 disable：只重新 fabricate 就会立即改变解析值；enable 用于重新挂上被系统清掉的临时 overlay。
      append(
          LegacyIconOverlayOwners.joinToString(" || ") {
            "/system/bin/cmd overlay enable --user 0 $it:$name"
          }
      )
      append("; ")
    }
  }
}

/** 按 [IconOverlayResources] 的顺序生成读取实际解析色的命令。 */
internal fun buildIconOverlayLookupScript(packageName: String): String {
  val target = shellQuote(packageName)
  return IconOverlayResources.joinToString("; ") { (resource, _) ->
    "/system/bin/cmd overlay lookup $target ${shellQuote("$packageName:color/$resource")}"
  }
}

/** 解析 [buildIconOverlayLookupScript] 的标准输出；读不到的行按 0 处理。 */
internal fun parseIconOverlayColors(stdout: String): List<Int> {
  val lines = stdout.trim().lines()
  return IconOverlayResources.indices.map { index ->
    lines.getOrNull(index)?.trim()?.removePrefix("#")?.toLongOrNull(16)?.toInt() ?: 0
  }
}

/** 切一次 activity-alias，让包管理器发一次 PACKAGE_CHANGED，促使桌面重读图标。 */
internal fun toggleIconRefreshComponent(pm: PackageManager, packageName: String) {
  runCatching {
        val component = ComponentName(packageName, IconRefreshClass)
        val enabled =
            pm.getComponentEnabledSetting(component) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        pm.setComponentEnabledSetting(
            component,
            if (enabled) {
              PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            } else {
              PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            },
            PackageManager.DONT_KILL_APP,
        )
      }
      .onFailure { error -> Log.w(IconOverlayLogTag, "切换图标刷新组件失败", error) }
}
