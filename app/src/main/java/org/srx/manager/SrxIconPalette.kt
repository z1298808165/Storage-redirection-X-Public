package org.srx.manager

import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.min

/**
 * 图标配色的**唯一**推导入口。
 *
 * 桌面图标（RRO 覆盖的资源）、启动闪屏（同一批颜色资源）、应用内的标记 （`SrxAppMark`）都必须由这里算出来，否则同一个强调色会因为公式不同而算出不同的值——
 * 之前就出现过"桌面一个色、闪屏一个色、概览页又一个色"。
 *
 * 规则：
 * - 卡片底色 = 强调色压暗一档、加饱和，白条才有对比
 * - 左上圆点 = 互补色相，中等饱和，比底色亮
 * - 右下圆点 = 同色相浅色，靠色相之外再给一点明度差
 */
/** 图标配色链路（overlay 写入、桌面刷新）共用的 logcat 标签；分散写字符串会让 logcat 过滤漏掉一半。 */
internal const val IconOverlayLogTag = "SrxIconOverlay"

internal object SrxIconPalette {

  /**
   * 页面当前实际使用的底色，由 `SrxTheme` 在每次组合后上报。
   *
   * 退出应用时 `onStop` 要读它写 overlay；主题有 COUI/Miuix 两个分支，在 `SrxTheme` 外层读到的 primary
   * 未必等于页面真正用的那个，所以只认这里上报的值。
   */
  var currentTile: Int? by mutableStateOf(null)
    private set

  /** 值没变就不写，避免多余的快照失效。 */
  fun reportTile(tile: Int) {
    if (currentTile != tile) currentTile = tile
  }

  /** 图标里的四条横条：固定暖白，不跟随强调色（与矢量资源里的默认值一致）。 */
  private const val BAR: Int = 0xFFFEFCF8.toInt()

  fun tile(accent: Int): Int {
    val hsv = FloatArray(3)
    Color.colorToHSV(accent, hsv)
    hsv[1] = (hsv[1] * 1.35f).coerceAtMost(1f)
    hsv[2] = hsv[2] * 0.78f
    return Color.HSVToColor(hsv)
  }

  /** 左上：互补色相。 */
  fun dotTop(tile: Int): Int = shift(tile, hueShift = 180f, sat = 0.50f, valAbove = 0.45f)

  /** 右下：同色相浅色。 */
  fun dotBottom(tile: Int): Int = shift(tile, hueShift = 0f, sat = 0.28f, valAbove = 0.55f)

  /** 已经拿到底色时用这个，避免再算一次 tile() 造成二次压暗。 */
  fun colorsFromTile(tile: Int): IntArray = intArrayOf(tile, BAR, dotTop(tile), dotBottom(tile))

  private fun shift(base: Int, hueShift: Float, sat: Float, valAbove: Float): Int {
    val hsv = FloatArray(3)
    Color.colorToHSV(base, hsv)
    hsv[0] = (hsv[0] + hueShift + 360f) % 360f
    hsv[1] = sat
    hsv[2] = min(1f, hsv[2] + valAbove)
    return Color.HSVToColor(hsv)
  }
}
