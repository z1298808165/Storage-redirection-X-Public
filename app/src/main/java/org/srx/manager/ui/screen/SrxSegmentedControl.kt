package org.srx.manager.ui.screen

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.srx.manager.capsuleContainerColor
import org.srx.manager.capsuleSelectedColor
import org.srx.manager.srxPrimaryColor
import org.srx.manager.ui.theme.LocalSrxColorScheme
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.TabRowDefaults
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.basic.Text

private val SegmentContainerShape = RoundedCornerShape(18.dp)
private val SegmentItemShape = RoundedCornerShape(14.dp)
private const val SEGMENT_ANIM_MS = 260

/**
 * 分段控件（应用列表筛选、主题模式）。
 * - Miuix：直接用官方 [TabRow]——选中指示块的位置/尺寸动画、滚动居中、主题色（ `surface` 底 + `surfaceContainer` 选中块 +
 *   主题色文字）全部由库负责；我们只把 圆角调大（默认 12dp → 16dp），保持项目原有的“大圆角胶囊”观感。
 * - COUI：保持项目自绘的分段控件（COUI 側没有等价组件，样式按 Eta 对齐）。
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
  SrxCouiSegmentedControl(
      labels = labels,
      index = index,
      onSelect = onSelect,
      modifier = modifier,
      itemMinWidth = itemMinWidth,
      itemHeight = itemHeight,
      containerPadding = containerPadding,
      itemGap = itemGap,
  )
}

/** COUI 側的分段控件：等宽分项 + 会横移的选中胶囊（与改动前的实现一致）。 */
@Composable
private fun SrxCouiSegmentedControl(
    labels: List<String>,
    index: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier,
    itemMinWidth: Dp?,
    itemHeight: Dp,
    containerPadding: Dp,
    itemGap: Dp,
) {
  val scheme = LocalSrxColorScheme.current
  BoxWithConstraints(
      modifier =
          modifier
              .clip(SegmentContainerShape)
              .background(capsuleContainerColor(), SegmentContainerShape)
              .padding(containerPadding),
  ) {
    val totalGap = itemGap * (labels.size - 1)
    val itemWidth = itemMinWidth ?: ((maxWidth - totalGap) / labels.size).coerceAtLeast(0.dp)
    val targetX = (itemWidth + itemGap) * index
    val x by
        animateDpAsState(
            targetValue = targetX,
            animationSpec = tween(SEGMENT_ANIM_MS, easing = FastOutSlowInEasing),
            label = "segmentX",
        )
    Box {
      // 选中胶囊画在文字下面，只做视觉指示，不接收点击。
      Box(
          Modifier.offset(x = x)
              .width(itemWidth)
              .height(itemHeight)
              .dropShadow(
                  SegmentItemShape,
                  Shadow(
                      radius = 10.dp,
                      color = scheme.primary,
                      alpha = if (isSrxDarkTheme()) 0.12f else 0.09f,
                  ),
              )
              .clip(SegmentItemShape)
              .background(capsuleSelectedColor(), SegmentItemShape)
      )
      Row(horizontalArrangement = Arrangement.spacedBy(itemGap)) {
        labels.forEachIndexed { itemIndex, label ->
          val selected = itemIndex == index
          // 关掉按压水波纹：选中的表达已经由滑块位置 + 文字颜色承担，
          // 再叠一层灰色高亮会先闪一下灰块、再等滑块动画过去。
          val pressSource = remember { MutableInteractionSource() }
          Box(
              modifier =
                  Modifier.width(itemWidth).height(itemHeight).clip(SegmentItemShape).clickable(
                      interactionSource = pressSource,
                      indication = null,
                  ) {
                    onSelect(itemIndex)
                  },
              contentAlignment = Alignment.Center,
          ) {
            Text(
                text = label,
                color = if (selected) srxPrimaryColor() else scheme.onSurface,
                fontWeight = if (selected) FontWeight.Black else FontWeight.SemiBold,
                fontSize = 12.sp,
                maxLines = 1,
            )
          }
        }
      }
    }
  }
}
