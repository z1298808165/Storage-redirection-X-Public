package org.srx.manager

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop as KyantBackdrop
import org.srx.manager.data.BottomBarStyle
import org.srx.manager.data.ConfigTemplate
import org.srx.manager.data.UiPreferences
import org.srx.manager.ui.component.BarActionButton
import org.srx.manager.ui.component.FloatingBottomBar
import org.srx.manager.ui.component.FloatingBottomBarItem
import org.srx.manager.ui.coui.CouiBottomNavigation
import org.srx.manager.ui.liquid.BlurredBar
import org.srx.manager.ui.screen.TemplatePickerDialog
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxText as Text
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.isSrxThemeCoui
import org.srx.manager.ui.theme.srxAccentColor
import org.srx.manager.ui.theme.srxBarColor
import org.srx.manager.ui.theme.srxIconVector
import org.srx.manager.ui.theme.srxPrimaryTextColor
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarDisplayMode
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassFloatingToolbar
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun BottomNavigation(
    page: Page,
    // 手势滑动过程中底栏高亮要立刻跟随，不能等 pager 停稳（settledPage 太晚）。
    barSelectedIndex: Int = page.ordinal,
    onPageChange: (Page) -> Unit,
    enabled: Boolean,
    prefs: UiPreferences,
    blurBackdrop: LayerBackdrop?,
    backdrop: Backdrop?,
    kyantBackdrop: KyantBackdrop?,
) {
  val items = Page.entries
  val index = barSelectedIndex.coerceIn(0, items.lastIndex)
  if (isSrxThemeCoui()) {
    CouiBottomNavigation(
        page,
        barSelectedIndex,
        onPageChange,
        enabled,
        prefs,
        backdrop,
        kyantBackdrop,
    )
    return
  }
  // 底栏只在页面数变化时重建条目，避免每次重组都新建列表让玻璃面板重排。
  val navIcons = items.map { srxIconVector(it.icon) }
  val navItems =
      remember(navIcons) {
        items.mapIndexed { index, item ->
          GlassNavigationItem(icon = navIcons[index], label = item.label)
        }
      }

  // 没有可采样的 backdrop 时液态档退回玻璃胶囊档（见 effectiveBottomBarStyle）。
  val style = effectiveBottomBarStyle(prefs.bottomBarStyle, backdrop)
  when (style) {
    BottomBarStyle.Standard -> {
      BlurredBar(backdrop = blurBackdrop) {
        NavigationBar(
            modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.52f),
            color =
                if (blurBackdrop != null) {
                  Color.Transparent
                } else {
                  srxBarColor()
                },
            mode = NavigationBarDisplayMode.IconWithSelectedLabel,
        ) {
          items.forEach { item ->
            NavigationBarItem(
                selected = page == item,
                onClick = { if (enabled) onPageChange(item) },
                icon = navIcons[item.ordinal],
                label = item.label,
                modifier = Modifier.weight(1f),
            )
          }
        }
      }
    }

    BottomBarStyle.Glass -> {
      Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        GlassNavigationBar(
            items = navItems,
            selectedIndex = index,
            onSelect = { if (enabled) onPageChange(items[it]) },
            backdrop = backdrop,
            alpha = if (enabled) 1f else 0.52f,
            selectedColor = srxAccentColor(),
            unselectedColor = srxPrimaryTextColor(),
            height = 64.dp,
            modifier = Modifier.widthIn(max = 340.dp),
        )
      }
    }

    BottomBarStyle.Liquid -> {
      LiquidBottomNavigationBar(
          page = page,
          barSelectedIndex = index,
          onPageChange = onPageChange,
          enabled = enabled,
          backdrop = requireNotNull(backdrop),
          kyantBackdrop = kyantBackdrop,
      )
    }
  }
}

/** 三档底栏中由项目自绘的 iOS 液态玻璃底栏，Miuix 与 COUI 主题共用。 */
@Composable
internal fun LiquidBottomNavigationBar(
    page: Page,
    barSelectedIndex: Int,
    onPageChange: (Page) -> Unit,
    enabled: Boolean,
    backdrop: Backdrop,
    kyantBackdrop: KyantBackdrop?,
) {
  val items = Page.entries
  val index = barSelectedIndex.coerceIn(0, items.lastIndex)
  val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  Box(Modifier.fillMaxWidth()) {
    FloatingBottomBar(
        modifier =
            Modifier.align(Alignment.BottomCenter)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(bottom = 12.dp + bottomInset),
        selectedIndex = index,
        onSelected = { if (enabled) onPageChange(items[it]) },
        backdrop = backdrop,
        kyantBackdrop = kyantBackdrop,
        tabsCount = items.size,
        isBlurEnabled = true,
        isLiquidGlassEnabled = true,
    ) {
      items.forEach { item ->
        val selected = item == page
        FloatingBottomBarItem(
            onClick = { if (enabled) onPageChange(item) },
            modifier = Modifier.defaultMinSize(minWidth = 76.dp).alpha(if (enabled) 1f else 0.52f),
        ) {
          SrxThemeIcon(
              icon = item.icon,
              contentDescription = item.label,
              tint = srxPrimaryTextColor(),
          )
          Text(
              text = item.label,
              fontSize = 11.sp,
              lineHeight = 14.sp,
              color = srxPrimaryTextColor(),
              fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
              maxLines = 1,
              overflow = TextOverflow.Visible,
          )
        }
      }
    }
  }
}

/** 与官方 `GlassNavigationBar` 的默认底部留白公式一致，用于让批量条和底栏对齐。 */
internal fun glassBottomBarInset(navBottom: Dp): Dp =
    when {
      navBottom <= 16.dp -> 20.dp
      navBottom >= 28.dp -> navBottom
      else -> 12.dp + navBottom
    }

@Composable
internal fun AppBatchActionBar(
    selectedCount: Int,
    enabled: Boolean,
    templates: List<ConfigTemplate>,
    onApplyTemplate: (ConfigTemplate) -> Unit,
    onSelectAll: () -> Unit,
    onCancel: () -> Unit,
    prefs: UiPreferences,
    blurBackdrop: LayerBackdrop?,
    backdrop: Backdrop?,
    dialogBackdrop: Backdrop?,
    kyantBackdrop: KyantBackdrop?,
) {
  var showTemplates by remember { mutableStateOf(false) }
  val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  val itemAlpha = if (enabled) 1f else 0.52f

  fun runAction(action: () -> Unit) {
    if (!enabled) return
    action()
  }

  val actions =
      batchActions(
          selectedCount = selectedCount,
          icons = MiuixBatchActionIcons,
          onTemplates = { runAction { showTemplates = true } },
          onSelectAll = { runAction(onSelectAll) },
          onCancel = { runAction(onCancel) },
      )
  // 批量条与底栏同一套兜底：没有 backdrop 时液态档按玻璃档画，不会再 requireNotNull 崩掉。
  when (effectiveBottomBarStyle(prefs.bottomBarStyle, backdrop)) {
    BottomBarStyle.Standard -> {
      BlurredBar(backdrop = blurBackdrop) {
        NavigationBar(
            modifier = Modifier.fillMaxWidth().alpha(itemAlpha),
            color =
                if (blurBackdrop != null) {
                  Color.Transparent
                } else {
                  srxBarColor()
                },
        ) {
          actions.forEach { action ->
            NavigationBarItem(
                selected = false,
                onClick = action.onClick,
                icon = srxIconVector(action.icon),
                label = action.label,
                modifier = Modifier.weight(1f),
            )
          }
        }
      }
    }

    BottomBarStyle.Glass -> {
      Box(Modifier.fillMaxWidth()) {
        GlassFloatingToolbar(
            // 与玻璃底栏同一基线：底栏自己按系统栏高度算留白（≤16dp→20dp、≥28dp→原值、
            // 其余 12+系统值），批量条套用同一公式，切换选择模式时两条栏不会上下跳。
            modifier =
                Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = glassBottomBarInset(bottomInset)),
            backdrop = backdrop,
            // 宽度和底栏一致（340dp 面板），左右不再额外留白。
            outSidePadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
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
                  tint =
                      if (action.destructive) MiuixTheme.colorScheme.error
                      else srxPrimaryTextColor(),
                  bold = action.bold,
              )
            }
          }
        }
      }
    }

    BottomBarStyle.Liquid -> {
      Box(Modifier.fillMaxWidth()) {
        FloatingBottomBar(
            modifier =
                Modifier.align(Alignment.BottomCenter)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(bottom = 12.dp + bottomInset),
            selectedIndex = 0,
            onSelected = {},
            showSelectionIndicator = false,
            // 由 effectiveBottomBarStyle 保证：能走到液态分支就一定拿得到 backdrop。
            backdrop = requireNotNull(backdrop),
            kyantBackdrop = kyantBackdrop,
            tabsCount = actions.size,
            isBlurEnabled = true,
            isLiquidGlassEnabled = true,
            enableDrag = false,
        ) {
          val primary = srxPrimaryTextColor()
          actions.forEach { action ->
            val tint = if (action.destructive) MiuixTheme.colorScheme.error else primary
            FloatingBottomBarItem(
                onClick = action.onClick,
                modifier = Modifier.defaultMinSize(minWidth = 76.dp).alpha(itemAlpha),
            ) {
              SrxThemeIcon(icon = action.icon, contentDescription = null, tint = tint)
              Text(
                  text = action.label,
                  fontSize = 11.sp,
                  lineHeight = 14.sp,
                  color = tint,
                  fontWeight = if (action.bold) FontWeight.Bold else FontWeight.SemiBold,
                  maxLines = 1,
              )
            }
          }
        }
      }
    }
  }
  CompositionLocalProvider(
      LocalSrxBackdrop provides dialogBackdrop,
      LocalSrxKyantBackdrop provides kyantBackdrop,
  ) {
    TemplatePickerDialog(
        show = showTemplates,
        templates = templates,
        title = "选择配置模板",
        emptyText = "还没有配置模板",
        onDismiss = { showTemplates = false },
        onPick = {
          showTemplates = false
          onApplyTemplate(it)
        },
    )
  }
}

/**
 * 实际渲染用的底栏样式。
 *
 * 液态档必须有可采样的 backdrop：没有它，玻璃体失去依托会退化成「只有文字和指示器」的透明条， 所以统一退回玻璃胶囊档。底栏、批量条、COUI
 * 批量条都从这里取，避免同一份兜底只写在某一处。
 */
internal fun effectiveBottomBarStyle(style: BottomBarStyle, backdrop: Backdrop?): BottomBarStyle =
    if (backdrop == null && style == BottomBarStyle.Liquid) BottomBarStyle.Glass else style

/** 批量条上的一个动作。三种底栏样式、两套主题共用同一份定义——之前是四处复制，改文案要同步改四遍。 */
internal class BatchAction(
    val icon: SrxIcon,
    val label: String,
    val destructive: Boolean = false,
    val bold: Boolean = false,
    val onClick: () -> Unit,
)

/** 批量条的图标集：动作语义共用，Miuix 与 COUI 各有一套图标。 */
internal class BatchActionIcons(
    val ok: SrxIcon,
    val tune: SrxIcon,
    val selectAll: SrxIcon,
    val close: SrxIcon,
)

internal fun batchActions(
    selectedCount: Int,
    icons: BatchActionIcons,
    onTemplates: () -> Unit,
    onSelectAll: () -> Unit,
    onCancel: () -> Unit,
): List<BatchAction> =
    listOf(
        BatchAction(icons.ok, "已选$selectedCount", bold = true, onClick = {}),
        BatchAction(icons.tune, "模板", onClick = onTemplates),
        BatchAction(icons.selectAll, "全选", onClick = onSelectAll),
        BatchAction(icons.close, "取消", destructive = true, onClick = onCancel),
    )

internal val MiuixBatchActionIcons =
    BatchActionIcons(
        ok = SrxIcon.Ok,
        tune = SrxIcon.Tune,
        selectAll = SrxIcon.SelectAll,
        close = SrxIcon.Close,
    )
