package org.srx.manager.ui.coui

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import io.github.suqi8.coui.kmp.theme.COUITheme

/**
 * COUI 主题的排版档位：设置类页面只用这四个来源，避免「同一屏里字号好几套」。
 *
 * 全部取自官方 `COUITheme.textStyles`，因此与 COUI 官方组件（`ArrowPreference` / `SwitchPreference` /
 * `BasicComponent`）自己的行标题、副标题是同一把尺子。 Miuix 主题不走这里，两边互不影响。
 */
internal object SrxCouiType {
  /** 行标题：16sp（官方 bodyXL，与 ArrowPreference 的 title 一致）。 */
  @Composable fun rowTitle(): TextStyle = COUITheme.textStyles.bodyXL

  /** 行尾当前值：14sp 常规、次要色（官方 bodyM）。 */
  @Composable fun rowValue(): TextStyle = COUITheme.textStyles.bodyM

  /** 行副标题：13sp（官方 bodyS，与官方 summary 一致）。 */
  @Composable fun rowSummary(): TextStyle = COUITheme.textStyles.bodyS

  /** 分组标题：13sp Medium（官方 bodyS + 中等字重，配强调色）。 */
  @Composable
  fun section(): TextStyle = COUITheme.textStyles.bodyS.copy(fontWeight = FontWeight.Medium)
}
