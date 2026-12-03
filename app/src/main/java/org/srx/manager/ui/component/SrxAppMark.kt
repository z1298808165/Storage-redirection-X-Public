package org.srx.manager.ui.component

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.math.min
import org.srx.manager.SrxIconPalette
import org.srx.manager.srxPrimaryColor

// 行几何由图标生成器按「内容宽度 = 1」归一化后导出，与 drawable 里的矢量同源。
// 之所以改成运行时绘制：这张标记出现在应用内（概览页、引导页），必须跟随用户选的强调色，
// 而 PNG/矢量资源是烘死的，没法在运行时换色。
// 代价：少了矢量里那套多层叠加投影，观感会平一些；换来的是永远和主题一致。
private val ROWS =
    arrayOf(
        floatArrayOf(-0.3373f, 0.4970f, -0.3479f),
        floatArrayOf(-0.4970f, 0.5000f, -0.1175f),
        floatArrayOf(-0.4970f, 0.5000f, 0.1152f),
        floatArrayOf(-0.5025f, 0.3373f, 0.3472f),
    )
private const val BAR_H = 0.12197f
private val DOT_TOP = floatArrayOf(-0.4399f, -0.3508f, 0.0587f)
private val DOT_BOTTOM = floatArrayOf(0.4399f, 0.3479f, 0.0587f)

/** 内容宽度占卡片边长的比例，与桌面图标「内容 34dp / 可见 72dp」同比例。 */
private const val CONTENT_RATIO = 0.472f
private const val TILE_RADIUS = 0.25f

private val BarColor = Color(0xFFFEFCF8)

@Composable
internal fun SrxAppMark(modifier: Modifier = Modifier) {
  // 与桌面图标、闪屏共用 SrxIconPalette，保证三处颜色完全一致。
  // 桌面图标/闪屏用的是同一套公式算出的底色：桌面图标由"刷新桌面图标"写进 overlay，
  // 这里只负责画，取值口径保持一致。
  // 三次 HSV 换算只在主色变化时做一次：这张标记会随概览页的计数/动画反复重组。
  val accent = srxPrimaryColor()
  val (tile, lightDot, complementDot) =
      remember(accent) {
        val tileArgb = SrxIconPalette.tile(accent.toArgb())
        Triple(
            Color(tileArgb),
            Color(SrxIconPalette.dotBottom(tileArgb)),
            Color(SrxIconPalette.dotTop(tileArgb)),
        )
      }

  Canvas(modifier) {
    val side = min(size.width, size.height)
    val radius = side * TILE_RADIUS
    drawRoundRect(color = tile, cornerRadius = CornerRadius(radius, radius))

    val cw = side * CONTENT_RATIO
    val cx = size.width / 2f
    val cy = size.height / 2f
    ROWS.forEach { r ->
      val h = BAR_H * cw
      drawRoundRect(
          color = BarColor,
          topLeft = Offset(cx + r[0] * cw, cy + (r[2] - BAR_H / 2f) * cw),
          size = Size((r[1] - r[0]) * cw, h),
          cornerRadius = CornerRadius(h / 2f, h / 2f),
      )
    }
    drawCircle(complementDot, DOT_TOP[2] * cw, Offset(cx + DOT_TOP[0] * cw, cy + DOT_TOP[1] * cw))
    drawCircle(
        lightDot,
        DOT_BOTTOM[2] * cw,
        Offset(cx + DOT_BOTTOM[0] * cw, cy + DOT_BOTTOM[1] * cw),
    )
  }
}
