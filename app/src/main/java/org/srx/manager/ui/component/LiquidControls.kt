package org.srx.manager.ui.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.itos.coui.switch.Switch as CouiSwitch
import org.srx.manager.LocalSrxBackdrop
import org.srx.manager.ui.coui.couiCardFill
import org.srx.manager.ui.liquid.lens
import org.srx.manager.ui.liquid.vibrancy
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.isSrxLiquidGlassEnabled
import org.srx.manager.ui.theme.isSrxThemeCoui
import org.srx.manager.ui.theme.srxGlassSupported
import org.srx.manager.ui.theme.srxLiquidActive
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.blur.blur
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.material.EdgeLightSource
import top.yukonga.miuix.kmp.material.EdgePeak
import top.yukonga.miuix.kmp.material.EdgeStroke
import top.yukonga.miuix.kmp.material.drawEdgeStroke

/**
 * 控件级液态玻璃表面。
 *
 * 按钮、输入框、胶囊等小尺寸控件的折射半径远小于卡片和底栏，这里统一按控件尺寸给出更浅的 折射高度与幅度，避免小控件被过度弯曲。液态玻璃关闭时退回纯色背景，背景模糊单独关闭时
 * 只保留折射与高光，行为与卡片、底栏一致。
 */
@Composable
internal fun Modifier.liquidGlassControl(
    shape: Shape,
    tint: Color,
    refractionHeight: Dp = 9.dp,
    refractionAmount: Dp = 11.dp,
    blurRadius: Dp = 3.dp,
    chromaticAberration: Float = 0.28f,
    highlightAlpha: Float = 0.6f,
): Modifier {
  if (isSrxThemeCoui()) {
    return this.clip(shape).background(couiCardFill(), shape)
  }
  val effectsSupported = srxGlassSupported()
  val liquid = isSrxLiquidGlassEnabled() && effectsSupported
  val backdrop = LocalSrxBackdrop.current
  if (!liquid || backdrop == null) {
    return this.clip(shape)
        .then(if (tint.isSpecified) Modifier.background(tint, shape) else Modifier)
  }
  val dark = isSrxDarkTheme()
  return this.drawBackdrop(
      backdrop = backdrop,
      shape = { shape },
      effects = {
        vibrancy()
        blur(blurRadius.toPx(), blurRadius.toPx())
        lens(
            refractionHeight = refractionHeight.toPx(),
            refractionAmount = refractionAmount.toPx(),
            depthEffect = true,
            chromaticAberration = chromaticAberration,
        )
      },
      onDrawSurface = { if (tint.isSpecified) drawRect(tint) },
      onDrawFront = {
        drawEdgeStroke(shape = shape, stroke = controlStroke(dark), alpha = highlightAlpha)
      },
  )
}

/** 按压时的液态回弹。液态玻璃开启时按压会轻微放大并压暗折射层，关闭时不产生额外动画， 保持原有的即时反馈。 */
@Composable
internal fun Modifier.liquidPressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.97f,
): Modifier {
  val liquid = srxLiquidActive()
  val pressed by interactionSource.collectIsPressedAsState()
  val progress by
      animateFloatAsState(
          targetValue = if (pressed) 1f else 0f,
          animationSpec = spring(dampingRatio = 0.62f, stiffness = 620f),
          label = "liquidPressScale",
      )
  if (!liquid) return this
  return this.graphicsLayer {
    val scale = lerp(1f, pressedScale, progress)
    scaleX = scale
    scaleY = scale
  }
}

/**
 * 参考 AndroidLiquidGlass 的 LiquidToggle：液态玻璃开启且 backdrop 可用时，轨道和滑块使用 小尺寸折射；backdrop 或 RenderEffect
 * 不可用时使用静态玻璃表面，避免退回灰色原生开关。 液态玻璃关闭时仍使用 Miuix 开关。两种路径均保留触觉反馈和无障碍语义。
 */
@Composable
internal fun LiquidSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
) {
  // 震动必须在开关本身上触发：只点行会走行回调，点滑块/轨道走的是这里。
  val switchHaptics = LocalHapticFeedback.current
  val toggleWithHaptic: (Boolean) -> Unit = { next ->
    switchHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
    onCheckedChange(next)
  }
  // 两套主题各用各自的官方开关，不再自绘液态开关：
  // Miuix 的 Switch 已内置弹簧拖动动画；COUI 的滑块更宽、轨道更扁，是 COUI 的原生形态。
  if (isSrxThemeCoui()) {
    CouiSwitch(
        modifier = modifier,
        checked = checked,
        onCheckedChange = toggleWithHaptic,
        enabled = enabled,
    )
  } else {
    Switch(
        checked = checked,
        onCheckedChange = toggleWithHaptic,
        modifier = modifier,
        enabled = enabled,
    )
  }
}

private fun controlStroke(dark: Boolean): EdgeStroke =
    EdgeStroke(
        width = 1.dp,
        bevel = 1.5.dp,
        color = Color.White.copy(alpha = if (dark) 0.1f else 0.16f),
        primary = EdgeLightSource(0.5f, 0.5f, -0.5f, intensity = 0.4f),
        secondary = EdgeLightSource(0.5f, 0.6f, -0.5f, intensity = 0.25f),
        peak = EdgePeak.Axial,
    )
