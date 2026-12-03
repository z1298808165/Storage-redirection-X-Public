package org.srx.manager.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.srx.manager.data.UserProfile
import org.srx.manager.glassSurfaceColor
import org.srx.manager.ui.component.LiquidSwitch
import org.srx.manager.ui.theme.SrxIcons
import org.srx.manager.ui.theme.SrxRowMetrics
import org.srx.manager.ui.theme.isSrxLiquidGlassEnabled
import org.srx.manager.ui.theme.isSrxThemeCoui
import org.srx.manager.ui.theme.srxAccentColor
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton

internal val DisabledDefaultProfile = UserProfile(enabled = false)

/** 带图标时的文字起始内缩：16dp 边距 + 30dp 图标 + 14dp 间距。分隔线从这里画起。 */
internal val RowTextInset: Dp = 60.dp

@Composable
internal fun CompactSwitchRow(
    title: String,
    // 副标题改为可选：Eta 风格的列表行只保留图标 + 标题。
    summary: String? = null,
    icon: ImageVector? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    showDivider: Boolean = true,
) {
  val couiHaptics = LocalHapticFeedback.current
  if (isSrxThemeCoui()) {
    // 文档规则 4：直接用与 ColorOS 控件一一对应的官方组件，
    // 按压高光、行内边距、分隔线位置、文字样式都由 COUI 负责。
    io.github.suqi8.coui.kmp.preference.SwitchPreference(
        checked = checked,
        onCheckedChange = { next ->
          couiHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
          onCheckedChange(next)
        },
        title = title,
        summary = summary,
        startAction = icon?.let { { SettingsRowIcon(it) } },
    )
    return
  }
  // Miuix：整行用官方 BasicComponent（行高、内边距、标题排版、按压反馈由库给定），
  // 右侧放官方 Switch 的液态/官方分支（LiquidSwitch 内部已是官方 Switch）。
  val haptics = LocalHapticFeedback.current
  Column(Modifier.fillMaxWidth()) {
    top.yukonga.miuix.kmp.basic.BasicComponent(
        title = title,
        summary = summary,
        startAction = icon?.let { image -> { SettingsRowIcon(image) } },
        endActions = {
          LiquidSwitch(
              checked = checked,
              onCheckedChange = onCheckedChange,
          )
        },
        onClick = {
          haptics.performHapticFeedback(HapticFeedbackType.LongPress)
          onCheckedChange(!checked)
        },
        insideMargin =
            androidx.compose.foundation.layout.PaddingValues(
                horizontal = 16.dp,
                vertical = 9.dp,
            ),
    )
    if (showDivider) {
      // Eta：分隔线从文字起始处画起，不再压到图标下面；右侧同样留 16dp。
      ConfigDivider(startInset = if (icon != null) RowTextInset else 16.dp, endInset = 16.dp)
    }
  }
}

/** 设置行左侧的图标底座：强调色 12% 圆角块 + 强调色图标，两个主题共用。 */
@Composable
internal fun SettingsRowIcon(
    icon: ImageVector,
    size: Dp? = null,
    radius: Dp? = null,
) {
  val iconBox = size ?: SrxRowMetrics.iconSize()
  if (isSrxThemeCoui()) {
    // Eta 的 COUI 行是裸图标（24dp、强调色、无底座）；Miuix 行才有圆角底座，
    // 这是两套风格最直观的差异之一。
    Box(Modifier.size(iconBox), contentAlignment = Alignment.Center) {
      Icon(
          imageVector = icon,
          contentDescription = null,
          tint = srxAccentColor(),
          modifier = Modifier.size(iconBox),
      )
    }
    return
  }
  Box(
      modifier =
          Modifier.size(iconBox)
              .clip(RoundedCornerShape(radius ?: SrxRowMetrics.iconRadius()))
              .background(srxAccentColor().copy(alpha = 0.12f)),
      contentAlignment = Alignment.Center,
  ) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = srxAccentColor(),
        modifier = Modifier.size(18.dp),
    )
  }
}

/** 与 [SettingsRowIcon] 同形状的方形图标按钮：用于卡片标题右侧的「＋」等动作，避免出现圆形按钮。 */
@Composable
internal fun RowIconAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
  // 行内小图标按钮（模板库/路径映射的「+」等）统一走官方 IconButton：
  // 底色、圆角、按压缩放由库负责；需要玻璃质感时由外层卡片提供，不再单独画一层。
  IconButton(
      onClick = onClick,
      modifier = modifier,
      backgroundColor =
          srxAccentColor()
              .copy(alpha = if (org.srx.manager.ui.theme.isSrxDarkTheme()) 0.16f else 0.10f),
      cornerRadius = 10.dp,
      minWidth = 32.dp,
      minHeight = 32.dp,
  ) {
    Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        tint = srxAccentColor(),
        modifier = Modifier.size(18.dp),
    )
  }
}

/**
 * 设置列表行尾的统一箭头：24dp 圆形底座（液态玻璃开时带玻璃底）+ 18dp 图标。
 *
 * 所有「可点进去 / 触发动作」的行都用它，不要各写一个裸 Icon —— 之前 ActionRow 用的是 18dp 裸图标、透明底、onSurfaceVariantSummary
 * 着色，和相邻行放在一起能看出两套箭头。
 */
@Composable
internal fun SrxRowChevron(tint: Color, modifier: Modifier = Modifier) {
  Box(
      modifier =
          modifier
              .size(24.dp)
              .clip(CircleShape)
              .background(
                  if (isSrxLiquidGlassEnabled()) glassSurfaceColor(0.5f) else Color.Transparent,
                  CircleShape,
              ),
      contentAlignment = Alignment.Center,
  ) {
    Icon(
        imageVector = SrxIcons.ChevronForward,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(18.dp),
    )
  }
}
