package org.srx.manager.ui.coui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.NavigationBar
import io.github.suqi8.coui.kmp.basic.NavigationBarItem
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.Close
import io.github.suqi8.coui.kmp.icon.extended.Ok
import io.github.suqi8.coui.kmp.icon.extended.SelectAll
import io.github.suqi8.coui.kmp.icon.extended.Settings
import org.srx.manager.BatchActionIcons
import org.srx.manager.batchActions
import org.srx.manager.data.BottomBarStyle
import org.srx.manager.data.ConfigTemplate
import org.srx.manager.data.UiPreferences
import org.srx.manager.effectiveBottomBarStyle
import org.srx.manager.glassBottomBarInset
import org.srx.manager.ui.component.BarActionButton
import org.srx.manager.ui.theme.srxErrorColor
import org.srx.manager.ui.theme.srxGlassSupported
import org.srx.manager.ui.theme.srxPrimaryTextColor
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassFloatingToolbar

/**
 * COUI 主题下的批量操作条。
 *
 * 布局与 Miuix 侧保持一致（同一套 [BarActionButton] + 官方 [GlassFloatingToolbar]），差异只在图标与配色： COUI 用自己的图标集，颜色走统一
 * token。底栏本身不再需要单独的 COUI 实现 —— 全站共用 [org.srx.manager.MainBarsKt] 里的官方 `GlassNavigationBar`，颜色由
 * `srxAccentColor()` 统一提供。
 */
@Composable
internal fun CouiAppBatchActionBar(
    selectedCount: Int,
    enabled: Boolean,
    templates: List<ConfigTemplate>,
    onApplyTemplate: (ConfigTemplate) -> Unit,
    onSelectAll: () -> Unit,
    onCancel: () -> Unit,
    prefs: UiPreferences,
    backdrop: Backdrop?,
) {
  var showTemplates by remember { mutableStateOf(false) }
  val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  val itemAlpha = if (enabled) 1f else 0.52f
  val primary = srxPrimaryTextColor()

  fun runAction(action: () -> Unit) {
    if (!enabled) return
    action()
  }

  val actions =
      batchActions(
          selectedCount = selectedCount,
          icons = CouiBatchActionIcons,
          onTemplates = { runAction { showTemplates = true } },
          onSelectAll = { runAction(onSelectAll) },
          onCancel = { runAction(onCancel) },
      )
  // 与 Miuix 侧同一套三档语义与兜底：贴边档用 COUI 自己的 NavigationBar，
  // 玻璃/液态两档共用官方 GlassFloatingToolbar（COUI 没有液态实现）。
  when (effectiveBottomBarStyle(prefs.bottomBarStyle, backdrop)) {
    BottomBarStyle.Standard -> {
      NavigationBar(modifier = Modifier.fillMaxWidth().alpha(itemAlpha), showDivider = false) {
        actions.forEach { action ->
          NavigationBarItem(
              selected = false,
              onClick = action.onClick,
              icon = action.icon,
              label = action.label,
              modifier = Modifier.weight(1f),
          )
        }
      }
    }

    BottomBarStyle.Glass,
    BottomBarStyle.Liquid -> {
      Box(Modifier.fillMaxWidth()) {
        GlassFloatingToolbar(
            // 与 Miuix 侧完全同一套基线：底栏留白公式、面板宽度、最小高度都对齐，
            // 否则进入多选时两条栏会一高一低、一宽一窄。
            modifier =
                Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = glassBottomBarInset(bottomInset)),
            backdrop = if (srxGlassSupported()) backdrop else null,
        ) {
          Row(
              modifier = Modifier.width(340.dp).heightIn(min = 64.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceEvenly,
          ) {
            actions.forEach { action ->
              BarActionButton(
                  modifier = Modifier.weight(1f).alpha(itemAlpha),
                  onClick = action.onClick,
                  icon = action.icon,
                  label = action.label,
                  tint = if (action.destructive) srxErrorColor() else primary,
                  bold = action.bold,
              )
            }
          }
        }
      }
    }
  }
  if (showTemplates) {
    SrxCouiDialog(
        show = true,
        title = "选择配置模板",
        summary = if (templates.isEmpty()) "还没有配置模板" else null,
        onDismissRequest = { showTemplates = false },
    ) {
      LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
        templates.forEach { template ->
          item {
            BasicComponent(
                title = template.name,
                summary = "点击应用",
                onClick = {
                  showTemplates = false
                  onApplyTemplate(template)
                },
            )
          }
        }
      }
    }
  }
}

private val CouiBatchActionIcons =
    BatchActionIcons(
        ok = COUIIcons.Ok,
        tune = COUIIcons.Settings,
        selectAll = COUIIcons.SelectAll,
        close = COUIIcons.Close,
    )
