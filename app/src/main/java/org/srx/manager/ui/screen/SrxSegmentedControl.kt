package org.srx.manager.ui.screen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.itos.coui.segmentbutton.SegmentedControl as CouiSegmentedControl
import org.srx.manager.capsuleContainerColor
import org.srx.manager.capsuleSelectedColor
import org.srx.manager.srxPrimaryColor
import org.srx.manager.ui.theme.LocalSrxColorScheme
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.TabRowDefaults
import top.yukonga.miuix.kmp.basic.TabRowWithContour

/**
 * 分段控件（应用列表筛选、主题模式）。
 * - Miuix：直接用官方 [TabRow]——选中指示块的位置/尺寸动画、滚动居中、主题色（ `surface` 底 + `surfaceContainer` 选中块 +
 *   主题色文字）全部由库负责；我们只把 圆角调大（默认 12dp → 16dp），保持项目原有的“大圆角胶囊”观感。
 * - COUI：使用官方 `SegmentedControl`，选中胶囊、拖动手势、按压反馈与无障碍语义由库提供。
 */
@Composable
internal fun SrxSegmentedControl(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    itemMinWidth: Dp? = null,
    itemHeight: Dp = 34.dp,
    containerPadding: Dp = 4.dp,
    itemGap: Dp = 4.dp,
) {
  if (labels.isEmpty()) return
  val index = selectedIndex.coerceIn(0, labels.lastIndex)
  if (!isSrxThemeCoui()) {
    val scheme = LocalSrxColorScheme.current
    // 官方 TabRow 内部硬编码 `.fillMaxWidth()`：从外面加 width 会被它的固定约束吃掉，
    // 所以定宽场景必须用一层**父容器**限制可用宽度，TabRow 的 fillMaxWidth 就会填满这层容器。
    val fixedWidth =
        if (itemMinWidth != null) {
          itemMinWidth * labels.size + itemGap * (labels.size - 1) + 10.dp
        } else {
          null
        }
    val tabRow: @Composable () -> Unit = {
      TabRowWithContour(
          tabs = labels,
          selectedTabIndex = index,
          onTabSelected = onSelect,
          colors =
              TabRowDefaults.tabRowColors(
                  backgroundColor = capsuleContainerColor(),
                  contentColor = scheme.onSurfaceVariantSummary,
                  selectedBackgroundColor = capsuleSelectedColor(),
                  selectedContentColor = srxPrimaryColor(),
              ),
          minWidth = itemMinWidth ?: 0.dp,
          maxWidth = if (itemMinWidth != null) itemMinWidth else 400.dp,
          // WithContour 版是「一个胶囊容器 + 只有选中项有底色」的形态：height 是外层高度，
          // 内部还要留 5dp 轮廓内边距，所以要 +10dp 才能让选中块保持原来的 itemHeight。
          height = itemHeight + 10.dp,
          cornerRadius = 14.dp,
          itemSpacing = itemGap,
      )
    }
    if (fixedWidth != null) {
      Box(modifier.width(fixedWidth)) { tabRow() }
    } else {
      Box(modifier.fillMaxWidth()) { tabRow() }
    }
    return
  }
  val couiWidthModifier =
      if (itemMinWidth != null) {
        Modifier.width(
            itemMinWidth * labels.size + itemGap * (labels.size - 1) + containerPadding * 2
        )
      } else {
        Modifier.fillMaxWidth()
      }
  // 官方默认内边距为 4dp；按原 itemHeight 反推总高，保持两套主题的行高节奏不变。
  CouiSegmentedControl(
      modifier = modifier.then(couiWidthModifier).height(itemHeight + 8.dp),
      labels = labels,
      selectedIndex = index,
      onSelected = onSelect,
  )
}
