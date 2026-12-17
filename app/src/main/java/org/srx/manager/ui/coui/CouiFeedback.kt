package org.srx.manager.ui.coui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.itos.coui.progressbar.ProgressBar
import com.itos.coui.shape.CouiShape
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme
import kotlin.math.roundToInt
import org.srx.manager.SrxProgressRing
import org.srx.manager.ui.theme.SrxShapes
import org.srx.manager.ui.theme.srxAccentColor
import org.srx.manager.ui.theme.srxPrimaryTextColor

/** COUI 主题的忙碌遮罩：官方进度条/进度环与原生面板。 */
@Composable
internal fun CouiBusyOverlay(message: String, progress: Float? = null) {
  val safeProgress = progress?.coerceIn(0f, 1f)
  val panel = couiCardFill()
  val shape = CouiShape(SrxShapes.card, 3f)
  val animatedProgress by
      animateFloatAsState(
          targetValue = safeProgress ?: 0f,
          animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
          label = "couiBusyProgress",
      )
  val shownProgress = safeProgress?.let { animatedProgress }
  Column(
      modifier =
          Modifier.widthIn(min = 220.dp, max = 320.dp)
              .clip(shape)
              .background(panel, shape)
              .padding(horizontal = 24.dp, vertical = 22.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    if (shownProgress == null) {
      CouiLoadingIndicator(modifier = Modifier.size(34.dp))
    } else {
      val percentText = "${(shownProgress * 100f).roundToInt().coerceIn(0, 100)}%"
      Box(modifier = Modifier.size(44.dp), contentAlignment = Alignment.Center) {
        SrxProgressRing(progress = shownProgress, size = 44.dp, strokeWidth = 4.dp)
        Text(
            text = percentText,
            kind = CouiTextKind.ItemValue,
            color = srxPrimaryTextColor(),
        )
      }
    }
    Text(
        text = message,
        kind = CouiTextKind.ItemTitle,
        color = srxPrimaryTextColor(),
    )
    if (shownProgress != null) {
      ProgressBar(
          modifier = Modifier.fillMaxWidth(),
          progress = shownProgress,
          playing = true,
          thickness = 5.dp,
          color = srxAccentColor(),
          trackColor = CouiTheme.colorScheme.outlineVariant,
      )
    }
  }
}

/** COUI 主题的内联刷新状态：用 COUI 自绘加载环与文字，不混用 Miuix 刷新指示器。 */
@Composable
internal fun CouiInlineLoadingRow(text: String, modifier: Modifier = Modifier) {
  Row(
      modifier = modifier,
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    CouiLoadingIndicator(modifier = Modifier.size(16.dp))
    Text(
        text = text,
        kind = CouiTextKind.ItemSummary,
        color = CouiTheme.colorScheme.onSurfaceVariant,
    )
  }
}

/** COUI 主题的轻提示胶囊。 */
@Composable
internal fun CouiToastPill(text: String, modifier: Modifier = Modifier) {
  Row(
      modifier =
          modifier
              .clip(CircleShape)
              .background(couiCardFill(), CircleShape)
              .padding(horizontal = 18.dp, vertical = 11.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
        text = text,
        kind = CouiTextKind.ItemValue,
        color = srxPrimaryTextColor(),
    )
  }
}

/** 页面加载/忙碌状态的 COUI 无进度环。 */
@Composable
internal fun CouiLoadingIndicator(modifier: Modifier = Modifier.size(34.dp)) {
  val transition = rememberInfiniteTransition(label = "couiLoading")
  val angle by
      transition.animateFloat(
          initialValue = 0f,
          targetValue = 360f,
          animationSpec = infiniteRepeatable(tween(1000, easing = LinearEasing)),
          label = "couiLoadingAngle",
      )
  val track = CouiTheme.colorScheme.outlineVariant
  val accent = srxAccentColor()
  Canvas(modifier) {
    val stroke = size.minDimension * 0.11f
    val inset = stroke / 2f
    val arcSize =
        Size((size.width - stroke).coerceAtLeast(1f), (size.height - stroke).coerceAtLeast(1f))
    drawArc(
        color = track,
        startAngle = 0f,
        sweepAngle = 360f,
        useCenter = false,
        topLeft = Offset(inset, inset),
        size = arcSize,
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
    drawArc(
        color = accent,
        startAngle = angle,
        sweepAngle = 96f,
        useCenter = false,
        topLeft = Offset(inset, inset),
        size = arcSize,
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
  }
}
