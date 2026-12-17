package org.srx.manager.ui.coui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.itos.coui.effect.LocalCouiContourGlowEnabled
import com.itos.coui.shape.CouiShape
import com.itos.coui.theme.CouiTheme
import org.srx.manager.ui.theme.isSrxDarkTheme

/**
 * 卡片、弹窗和圆钮共用的 COUI 原生卡片色。
 *
 * 深色预设的 `card` 是半透明白色叠层，作为容器底色时由 Compose 叠在页面底上， 与 COUI 官方 `Group` / `Card` 的语义一致。
 */
@Composable fun couiPanelSurface(): Color = CouiTheme.colorScheme.card

/** 需要不透明实色时的卡片填充色：把 COUI 的 `card` 叠到当前 `background` 上， 避免共享 Miuix 容器透出下层内容或页面底色。 */
@Composable
fun couiCardFill(): Color = couiPanelSurface().compositeOver(CouiTheme.colorScheme.background)

/** 与 COUI 卡片一致的 24dp 平滑圆角。 */
val CouiPanelCornerRadius: Dp = 24.dp

/**
 * COUI 卡片/面板的内部轮廓高光。
 *
 * 复用 COUI 官方 [CouiShape] 几何，只画柔和的 rim/inner glow；轮廓光总开关由库的 `LocalCouiContourGlowEnabled`
 * 管理，不再依赖旧版材质开关。
 */
@Composable
fun Modifier.couiPanelEdge(cornerRadius: Dp = CouiPanelCornerRadius): Modifier {
  if (!LocalCouiContourGlowEnabled.current) return this
  val dark = isSrxDarkTheme()
  val shape: Shape = CouiShape(cornerRadius, 3f)
  val lineAlpha = if (dark) 0.035f else 0.056f
  val innerGlowAlpha = if (dark) 0.02f else 0.05f
  val innerShadowAlpha = if (dark) 0.08f else 0.05f
  val rimBrush =
      Brush.verticalGradient(
          colors =
              listOf(
                  Color.White.copy(alpha = lineAlpha),
                  Color.White.copy(alpha = innerGlowAlpha),
                  Color.Black.copy(alpha = innerShadowAlpha),
              ),
      )
  return this.drawWithContent {
    drawContent()
    drawPanelContour(shape = shape, rimBrush = rimBrush, lineWidthPx = 1.5.dp.toPx())
  }
}

private fun DrawScope.drawPanelContour(
    shape: Shape,
    rimBrush: Brush,
    lineWidthPx: Float,
) {
  val w = size.width.coerceAtLeast(1f)
  val h = size.height.coerceAtLeast(1f)
  val inset = lineWidthPx / 2f
  val innerSize = Size((w - lineWidthPx).coerceAtLeast(1f), (h - lineWidthPx).coerceAtLeast(1f))
  val outline = shape.createOutline(innerSize, layoutDirection, this)
  val rimPath = Path()
  when (outline) {
    is Outline.Rectangle -> rimPath.addRect(outline.rect)
    is Outline.Rounded -> rimPath.addRoundRect(outline.roundRect)
    is Outline.Generic -> rimPath.addPath(outline.path)
  }
  translate(left = inset, top = inset) {
    drawPath(path = rimPath, brush = rimBrush, style = Stroke(width = lineWidthPx))
  }
}
