package org.srx.manager.ui.coui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.itos.coui.effect.couiButtonFeedback
import com.itos.coui.layout.CouiPageDefaults
import com.itos.coui.layout.Item
import com.itos.coui.switch.Switch
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxRowMetrics
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.srxPrimaryTextColor
import org.srx.manager.ui.theme.srxSecondaryTextColor

/**
 * COUI 设置行统一封装。
 *
 * 行容器、标题/摘要排版、点击反馈由官方 `Item` 负责；右侧当前值与箭头仍复用项目统一视觉， 避免各页面分别手写行高和间距。
 */
@Composable
internal fun CouiSettingRow(
    title: String,
    modifier: Modifier = Modifier,
    summary: String? = null,
    leading: (@Composable () -> Unit)? = null,
    value: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    showChevron: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
  Item(
      modifier = modifier,
      icon = leading,
      iconSize = SrxRowMetrics.iconSize(),
      summary =
          summary?.let { text ->
            {
              Text(
                  text = text,
                  kind = CouiTextKind.ItemSummary,
                  color = srxSecondaryTextColor(),
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
              )
            }
          },
      trailing = {
        if (value != null || trailing != null || showChevron) {
          Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            value?.let { text ->
              Text(
                  text = text,
                  kind = CouiTextKind.ItemValue,
                  color = srxSecondaryTextColor(),
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
              )
            }
            trailing?.invoke()
            if (showChevron) {
              // COUI 官方设置行箭头原生 12×24dp，不再压成 18×18 小箭头。
              SrxThemeIcon(
                  modifier = Modifier.size(width = 12.dp, height = 24.dp),
                  icon = SrxIcon.ChevronForward,
                  contentDescription = null,
                  tint = srxSecondaryTextColor(),
              )
            }
          }
        }
      },
      onClick = onClick,
      enabled = enabled,
  ) {
    Text(
        text = title,
        kind = CouiTextKind.ItemTitle,
        color = srxPrimaryTextColor(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
  }
}

/**
 * COUI 开关设置行：整行可点，滑块区域可拖动并共享同一交互源。
 *
 * 该写法对应 COUI 官方 `Switch` 示例：行负责点击/语义，[Switch] 只处理拖动提交， 从而避免行与滑块各自重复切换一次。
 */
@Composable
internal fun CouiSwitchSettingRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    summary: String? = null,
    icon: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
  val haptics = LocalHapticFeedback.current
  val interactionSource = remember { MutableInteractionSource() }
  val dark = isSrxDarkTheme()
  val commit: (Boolean) -> Unit = { next ->
    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    onCheckedChange(next)
  }
  Row(
      modifier =
          modifier
              .fillMaxWidth()
              .heightIn(min = CouiPageDefaults.rowMinHeight)
              .couiButtonFeedback(
                  dark = dark,
                  interactionSource = interactionSource,
                  enabled = enabled,
                  list = true,
              )
              .toggleable(
                  value = checked,
                  interactionSource = interactionSource,
                  indication = null,
                  enabled = enabled,
                  role = Role.Switch,
                  onValueChange = commit,
              )
              .padding(
                  horizontal = CouiPageDefaults.rowPadding,
                  vertical = CouiPageDefaults.contentPadding,
              ),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    if (icon != null) {
      Box(
          modifier =
              Modifier.padding(end = CouiPageDefaults.iconSpacing).size(SrxRowMetrics.iconSize()),
          contentAlignment = Alignment.Center,
      ) {
        icon()
      }
    }
    Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(CouiPageDefaults.summarySpacing),
    ) {
      Text(
          text = title,
          kind = CouiTextKind.ItemTitle,
          color = srxPrimaryTextColor(),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
      if (!summary.isNullOrBlank()) {
        Text(
            text = summary,
            kind = CouiTextKind.ItemSummary,
            color = srxSecondaryTextColor(),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
      }
    }
    Switch(
        checked = checked,
        onCheckedChange = null,
        onDragCheckedChange = if (enabled) commit else null,
        enabled = enabled,
        interactionSource = interactionSource,
    )
  }
}
