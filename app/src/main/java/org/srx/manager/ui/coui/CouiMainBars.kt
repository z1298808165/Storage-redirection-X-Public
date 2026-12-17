package org.srx.manager.ui.coui

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.button.Button
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.effect.couiNavigationFeedback
import com.itos.coui.icon.Icon
import com.itos.coui.shape.CouiShape
import com.itos.coui.theme.CouiTheme
import com.kyant.backdrop.Backdrop as KyantBackdrop
import org.srx.manager.BatchAction
import org.srx.manager.BatchActionIcons
import org.srx.manager.LiquidBottomNavigationBar
import org.srx.manager.Page
import org.srx.manager.batchActions
import org.srx.manager.data.BottomBarStyle
import org.srx.manager.data.ConfigTemplate
import org.srx.manager.data.UiPreferences
import org.srx.manager.effectiveBottomBarStyle
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.srxAccentColor
import org.srx.manager.ui.theme.srxBarColor
import org.srx.manager.ui.theme.srxErrorColor
import org.srx.manager.ui.theme.srxNavigationIconVector
import org.srx.manager.ui.theme.srxPrimaryTextColor
import org.srx.manager.ui.theme.srxSecondaryTextColor
import org.srx.manager.ui.theme.srxTertiaryTextColor
import top.yukonga.miuix.kmp.blur.Backdrop

/** COUI 主题的底栏：标准档为贴边栏，胶囊档使用 COUI 圆角与图标语言，液态档沿用项目管线。 */
@Composable
internal fun CouiBottomNavigation(
    page: Page,
    barSelectedIndex: Int,
    onPageChange: (Page) -> Unit,
    enabled: Boolean,
    prefs: UiPreferences,
    backdrop: Backdrop?,
    kyantBackdrop: KyantBackdrop?,
) {
  val destinations = Page.entries
  val index = barSelectedIndex.coerceIn(0, destinations.lastIndex)
  when (effectiveBottomBarStyle(prefs.bottomBarStyle, backdrop)) {
    BottomBarStyle.Standard -> CouiStandardBottomBar(destinations, page, enabled, onPageChange)
    BottomBarStyle.Glass -> CouiFloatingCapsuleBottomBar(destinations, page, enabled, onPageChange)
    BottomBarStyle.Liquid ->
        if (backdrop != null) {
          LiquidBottomNavigationBar(
              page = page,
              barSelectedIndex = index,
              onPageChange = onPageChange,
              enabled = enabled,
              backdrop = backdrop,
              kyantBackdrop = kyantBackdrop,
          )
        } else {
          CouiFloatingCapsuleBottomBar(destinations, page, enabled, onPageChange)
        }
  }
}

@Composable
private fun CouiStandardBottomBar(
    destinations: List<Page>,
    page: Page,
    enabled: Boolean,
    onPageChange: (Page) -> Unit,
) {
  val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  Box(
      modifier =
          Modifier.fillMaxWidth()
              .background(srxBarColor())
              .padding(bottom = bottomInset)
              .alpha(if (enabled) 1f else 0.52f)
  ) {
    Row(
        modifier = Modifier.fillMaxWidth().height(56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      destinations.forEach { destination ->
        CouiNavItem(
            destination = destination,
            selected = destination == page,
            enabled = enabled,
            onClick = { onPageChange(destination) },
            modifier = Modifier.weight(1f),
        )
      }
    }
  }
}

/** COUI 悬浮胶囊底栏：用 COUI 圆角、卡片色和图标语言实现，避免依赖厂商私有渲染器， 在模拟器与各 Android 版本上保持稳定。 */
@Composable
private fun CouiFloatingCapsuleBottomBar(
    destinations: List<Page>,
    page: Page,
    enabled: Boolean,
    onPageChange: (Page) -> Unit,
) {
  val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  val shape = CouiShape(32.dp, 3f)
  Box(
      modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp + bottomInset),
      contentAlignment = Alignment.BottomCenter,
  ) {
    Row(
        modifier =
            Modifier.widthIn(max = 340.dp)
                .fillMaxWidth()
                .height(64.dp)
                .clip(shape)
                .background(couiCardFill(), shape)
                .couiPanelEdge(32.dp)
                .padding(horizontal = 6.dp)
                .alpha(if (enabled) 1f else 0.52f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      destinations.forEach { destination ->
        CouiNavItem(
            destination = destination,
            selected = destination == page,
            enabled = enabled,
            onClick = { onPageChange(destination) },
            modifier = Modifier.weight(1f),
        )
      }
    }
  }
}

@Composable
private fun CouiNavItem(
    destination: Page,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
  val tint = if (selected) srxAccentColor() else srxSecondaryTextColor()
  val interactionSource = remember { MutableInteractionSource() }
  val itemShape = CouiShape(24.dp, 3f)
  val itemFill =
      if (selected) {
        tint.copy(alpha = if (isSrxDarkTheme()) 0.16f else 0.10f)
      } else {
        androidx.compose.ui.graphics.Color.Transparent
      }
  Column(
      modifier =
          modifier
              // 官方底栏反馈只做胶囊 hover/focus 蒙层，不绘制整项矩形按压蒙层，
              // 避免胶囊/普通底栏点按后出现直角灰块。
              .couiNavigationFeedback(
                  dark = isSrxDarkTheme(),
                  interactionSource = interactionSource,
              )
              .selectable(
                  selected = selected,
                  interactionSource = interactionSource,
                  indication = null,
                  enabled = enabled,
                  role = Role.Tab,
                  onClick = onClick,
              )
              .clip(itemShape)
              .background(itemFill, itemShape)
              .padding(vertical = 6.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    Icon(
        modifier = Modifier.size(24.dp),
        imageVector = srxNavigationIconVector(destination.icon, selected),
        contentDescription = null,
        tint = tint,
    )
    // 官方 NavigationBar 项标签：10sp / 12sp Medium，不再用 13sp 的列表摘要字号。
    // CouiText 的 fontSize 重载在库内是 internal，这里用官方 typography.label 派生同样式。
    BasicText(
        text = destination.label,
        style =
            CouiTheme.typography.label.copy(
                color = tint,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
            ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
  }
}

/** COUI 主题的批量操作条：标准档贴边，玻璃/液态档优先使用 COUI 玻璃面板，API 33 回退实色胶囊。 */
@Composable
internal fun CouiAppBatchActionBar(
    selectedCount: Int,
    enabled: Boolean,
    templates: List<ConfigTemplate>,
    onApplyTemplate: (ConfigTemplate) -> Unit,
    onSelectAll: () -> Unit,
    onCancel: () -> Unit,
    prefs: UiPreferences,
) {
  var showTemplates by remember { mutableStateOf(false) }
  val itemAlpha = if (enabled) 1f else 0.52f
  val actions =
      batchActions(
          selectedCount = selectedCount,
          icons = CouiBatchActionIcons,
          onTemplates = { if (enabled) showTemplates = true },
          onSelectAll = onSelectAll,
          onCancel = onCancel,
      )
  when (prefs.bottomBarStyle) {
    BottomBarStyle.Standard -> {
      val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
      Box(
          modifier =
              Modifier.fillMaxWidth()
                  .background(srxBarColor())
                  .padding(bottom = bottomInset)
                  .alpha(itemAlpha)
      ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(64.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
          actions.forEach { action ->
            CouiBatchActionButton(
                action = action,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            )
          }
        }
      }
    }
    BottomBarStyle.Glass,
    BottomBarStyle.Liquid -> CouiFlatBatchActionBar(actions, enabled, itemAlpha)
  }
  SrxCouiDialog(
      show = showTemplates,
      title = "选择配置模板",
      summary = if (templates.isEmpty()) "还没有配置模板" else null,
      onDismissRequest = { showTemplates = false },
  ) {
    if (templates.isNotEmpty()) {
      LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
        items(templates, key = { it.id }) { template ->
          CouiSettingRow(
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

@Composable
private fun CouiFlatBatchActionBar(
    actions: List<BatchAction>,
    enabled: Boolean,
    itemAlpha: Float,
) {
  val shape = CouiShape(32.dp, 3f)
  val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  Box(
      modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp + bottomInset),
      contentAlignment = Alignment.BottomCenter,
  ) {
    Row(
        modifier =
            Modifier.widthIn(max = 340.dp)
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clip(shape)
                .background(couiCardFill(), shape)
                .couiPanelEdge(32.dp)
                .padding(horizontal = 4.dp)
                .alpha(itemAlpha),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      actions.forEach { action ->
        CouiBatchActionButton(
            action = action,
            enabled = enabled,
            modifier = Modifier.weight(1f),
        )
      }
    }
  }
}

@Composable
private fun CouiBatchActionButton(
    action: BatchAction,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
  val tint =
      when {
        !enabled -> srxTertiaryTextColor()
        action.destructive -> srxErrorColor()
        else -> srxPrimaryTextColor()
      }
  Button(
      modifier = modifier.height(52.dp),
      onClick = action.onClick,
      enabled = enabled,
      style = CouiButtonStyle.Transparent,
      contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
  ) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      // 与底栏联合规范保持一致：24dp 图标 + 10sp/12sp Medium 标签。
      SrxThemeIcon(
          modifier = Modifier.size(24.dp),
          icon = action.icon,
          contentDescription = null,
          tint = tint,
      )
      BasicText(
          text = action.label,
          style =
              CouiTheme.typography.label.copy(
                  color = tint,
                  fontSize = 10.sp,
                  lineHeight = 12.sp,
                  fontWeight = FontWeight.Medium,
                  textAlign = TextAlign.Center,
              ),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

private val CouiBatchActionIcons =
    BatchActionIcons(
        ok = SrxIcon.Ok,
        tune = SrxIcon.Tune,
        selectAll = SrxIcon.SelectAll,
        close = SrxIcon.Close,
    )
