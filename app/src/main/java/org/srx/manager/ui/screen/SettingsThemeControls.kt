package org.srx.manager.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.dp
import org.srx.manager.data.UiColorSpec
import org.srx.manager.data.UiColorStyle
import org.srx.manager.data.UiThemeMode
import org.srx.manager.data.supportsSpec2025
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.isSrxLiquidGlassEnabled
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 强调色：官方示例 `ui/Theme.kt` 的 KeyColors（Default 之外的 7 个官方种子色）。 */
internal val AccentColorOptions =
    listOf(
        0 to "默认",
        0xFF3482FF.toInt() to "蓝色",
        0xFF36D167.toInt() to "绿色",
        0xFF7C4DFF.toInt() to "紫色",
        0xFFFFB21D.toInt() to "黄色",
        0xFFFF5722.toInt() to "橙色",
        0xFFE91E63.toInt() to "粉色",
        0xFF00BCD4.toInt() to "青色",
    )

/**
 * 色彩风格的显示名。
 *
 * 档位跟官方 `ThemePaletteStyle` 走（10 档，含 Cmf），文案仍是中文——界面语言归项目自己管，
 * 只有枚举值需要和官方对齐。表里没有的档位（官方将来新增）会回落成枚举名，至少不会从菜单里消失。
 */
private val ColorStyleLabels: Map<UiColorStyle, String> =
    mapOf(
        UiColorStyle.TonalSpot to "柔和",
        UiColorStyle.Neutral to "中性",
        UiColorStyle.Vibrant to "鲜艳",
        UiColorStyle.Expressive to "表现",
        UiColorStyle.Rainbow to "彩虹",
        UiColorStyle.FruitSalad to "果蔬",
        UiColorStyle.Monochrome to "单色",
        UiColorStyle.Fidelity to "保真",
        UiColorStyle.Content to "内容",
        UiColorStyle.Cmf to "材质",
    )

internal val ColorStyleOptions: List<Pair<UiColorStyle, String>> =
    UiColorStyle.entries.map { it to colorStyleLabel(it) }

/** 色彩标准：按当前风格决定可选档位，与官方示例的联动规则一致（`supportsSpec2025()`）。 */
internal fun colorSpecOptionsFor(style: UiColorStyle): List<Pair<UiColorSpec, String>> =
    if (style.supportsSpec2025()) {
      UiColorSpec.entries.map { it to colorSpecLabel(it) }
    } else {
      listOf(UiColorSpec.Spec2021 to colorSpecLabel(UiColorSpec.Spec2021))
    }

internal fun accentColorLabel(color: Int): String =
    AccentColorOptions.firstOrNull { it.first == color }?.second ?: "自定义"

internal fun colorStyleLabel(style: UiColorStyle): String = ColorStyleLabels[style] ?: style.name

/** 只去掉 `Spec` 前缀：显示成「2021 / 2025」，官方将来加 2027 也不用改这里。 */
internal fun colorSpecLabel(spec: UiColorSpec): String = spec.name.removePrefix("Spec")

@Composable
internal fun ThemeModeSelector(
    mode: UiThemeMode,
    onMode: (UiThemeMode) -> Unit,
    modifier: Modifier = Modifier,
) {
  val modes = listOf(UiThemeMode.System, UiThemeMode.Light, UiThemeMode.Dark)
  SrxSegmentedControl(
      labels = listOf("跟随系统", "浅色", "深色"),
      selectedIndex = modes.indexOf(mode).coerceAtLeast(0),
      onSelect = { onMode(modes[it]) },
      modifier = modifier,
  )
}

@Composable
internal fun AccentColorPenIcon(color: Int, selected: Boolean = false) {
  val tint = if (color == 0) MiuixTheme.colorScheme.primary else Color(color)
  val shape = CircleShape
  val backgroundAlpha =
      when {
        selected -> if (isSrxDarkTheme()) 0.26f else 0.2f
        isSrxLiquidGlassEnabled() -> 0.16f
        else -> 0.1f
      }
  Box(
      modifier =
          Modifier.size(34.dp)
              .then(
                  if (selected) {
                    Modifier.dropShadow(
                        shape,
                        Shadow(
                            radius = 10.dp,
                            color = tint,
                            alpha = if (isSrxDarkTheme()) 0.18f else 0.12f,
                        ),
                    )
                  } else {
                    Modifier
                  },
              )
              .clip(shape)
              .background(tint.copy(alpha = backgroundAlpha), shape)
              .border(
                  1.dp,
                  tint.copy(alpha = if (selected) 0.34f else if (isSrxDarkTheme()) 0.12f else 0.1f),
                  shape,
              ),
      contentAlignment = Alignment.Center,
  ) {
    Box(
        modifier =
            Modifier.size(17.dp).drawBehind {
              val stroke = 1.6.dp.toPx()
              val tip = Offset(size.width * 0.18f, size.height * 0.84f)
              val lowerShoulder = Offset(size.width * 0.36f, size.height * 0.78f)
              val upperShoulder = Offset(size.width * 0.23f, size.height * 0.64f)
              val bodyEnd = Offset(size.width * 0.78f, size.height * 0.22f)
              val bodyEndLower = Offset(size.width * 0.88f, size.height * 0.32f)
              drawLine(
                  color = tint,
                  start = upperShoulder,
                  end = Offset(size.width * 0.68f, size.height * 0.19f),
                  strokeWidth = stroke,
                  cap = StrokeCap.Round,
              )
              drawLine(
                  color = tint,
                  start = lowerShoulder,
                  end = bodyEndLower,
                  strokeWidth = stroke,
                  cap = StrokeCap.Round,
              )
              drawLine(
                  color = tint,
                  start = upperShoulder,
                  end = lowerShoulder,
                  strokeWidth = stroke,
                  cap = StrokeCap.Round,
              )
              drawLine(
                  color = tint,
                  start = tip,
                  end = lowerShoulder,
                  strokeWidth = stroke,
                  cap = StrokeCap.Round,
              )
              drawLine(
                  color = tint,
                  start = tip,
                  end = upperShoulder,
                  strokeWidth = stroke,
                  cap = StrokeCap.Round,
              )
              drawLine(
                  color = tint,
                  start = Offset(size.width * 0.64f, size.height * 0.18f),
                  end = Offset(size.width * 0.86f, size.height * 0.4f),
                  strokeWidth = stroke,
                  cap = StrokeCap.Round,
              )
              drawLine(
                  color = tint,
                  start = bodyEnd,
                  end = bodyEndLower,
                  strokeWidth = stroke,
                  cap = StrokeCap.Round,
              )
            },
    )
  }
}
