package org.srx.manager.ui.screen

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.dialog.CouiDialogAction
import com.itos.coui.dialog.CouiSingleChoiceItem
import com.itos.coui.dialog.SingleChoiceDialog as CouiSingleChoiceDialog
import com.itos.coui.menu.CouiMenuAnchor
import com.itos.coui.menu.CouiMenuItem
import com.itos.coui.menu.Menu as CouiMenu
import com.itos.coui.menu.rememberCouiWindowBackdrop
import org.srx.manager.CenteredDialog
import org.srx.manager.SrxDialogButton
import org.srx.manager.data.ConfigTemplate
import org.srx.manager.glassSurfaceColor
import org.srx.manager.ui.coui.CouiSettingRow
import org.srx.manager.ui.coui.LocalCouiBlurEnabled
import org.srx.manager.ui.coui.SrxCouiDialog
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxShapes
import org.srx.manager.ui.theme.SrxText as Text
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.isSrxLiquidGlassEnabled
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.basic.DropdownImpl as MiuixDropdownImpl
import top.yukonga.miuix.kmp.basic.ListPopupColumn as MiuixListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider as MiuixPopupPositionProvider
import top.yukonga.miuix.kmp.overlay.OverlayListPopup as MiuixOverlayListPopup
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun TemplatePickerDialog(
    show: Boolean,
    templates: List<ConfigTemplate>,
    title: String,
    emptyText: String,
    onDismiss: () -> Unit,
    onPick: (ConfigTemplate) -> Unit,
) {
  if (isSrxThemeCoui()) {
    if (templates.isEmpty()) {
      SrxCouiDialog(
          show = show,
          title = title,
          summary = emptyText,
          onDismissRequest = onDismiss,
      )
    } else {
      val windowBackdrop = if (LocalCouiBlurEnabled.current) rememberCouiWindowBackdrop() else null
      CouiSingleChoiceDialog(
          visible = show,
          title = title,
          items =
              templates.map { template ->
                CouiSingleChoiceItem(value = template.id, text = template.name)
              },
          selectedValue = null,
          onItemSelected = { id ->
            templates.firstOrNull { it.id == id }?.let(onPick)
            onDismiss()
          },
          onDismissRequest = onDismiss,
          placement = com.itos.coui.dialog.CouiDialogPlacement.Bottom,
          backdrop = windowBackdrop,
      )
    }
    return
  }
  // Miuix：统一接入 CenteredDialog，贴底对齐但离开底边；OverlayBottomSheet 是 edge-to-edge 贴死屏底。
  CenteredDialog(
      show = show,
      title = title,
      onDismiss = onDismiss,
      actions = listOf(SrxDialogButton("关闭", onDismiss)),
  ) {
    if (templates.isEmpty()) {
      Text(
          emptyText,
          modifier = Modifier.fillMaxWidth(),
          color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
          fontSize = 13.sp,
          lineHeight = 18.sp,
          textAlign = TextAlign.Center,
      )
    } else {
      LazyColumn(
          modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        items(templates, key = { it.id }) { template ->
          TemplatePickRow(template, onClick = { onPick(template) })
        }
      }
    }
  }
}

@Composable
internal fun AutoTemplatePickerDialog(
    show: Boolean,
    templates: List<ConfigTemplate>,
    currentTemplateId: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
  val currentTemplateExists =
      remember(templates, currentTemplateId) {
        currentTemplateId.isNotBlank() && templates.any { it.id == currentTemplateId }
      }
  if (isSrxThemeCoui()) {
    val windowBackdrop = if (LocalCouiBlurEnabled.current) rememberCouiWindowBackdrop() else null
    val options = buildList {
      add(CouiSingleChoiceItem(value = "", text = "仅开启重定向"))
      templates.forEach { template ->
        add(CouiSingleChoiceItem(value = template.id, text = template.name))
      }
    }
    CouiSingleChoiceDialog(
        visible = show,
        title = "新应用默认配置",
        message = "选择一个模板后，新安装应用会自动使用该模板生成配置。",
        items = options,
        selectedValue =
            if (currentTemplateExists && currentTemplateId.isNotBlank()) currentTemplateId else "",
        onItemSelected = { id ->
          onDismiss()
          onPick(id)
        },
        onDismissRequest = onDismiss,
        actionRows = listOf(listOf(CouiDialogAction("取消", onDismiss))),
        placement = com.itos.coui.dialog.CouiDialogPlacement.Bottom,
        backdrop = windowBackdrop,
    )
    return
  }
  val listMaxHeight =
      (LocalConfiguration.current.screenHeightDp.dp * 0.48f).coerceIn(220.dp, 340.dp)
  CenteredDialog(
      show = show,
      title = "新应用默认配置",
      onDismiss = onDismiss,
      actions = listOf(SrxDialogButton("关闭", onDismiss)),
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text(
          text = "选择一个模板后，新安装应用会自动使用该模板生成配置。",
          color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
          fontSize = 13.sp,
          lineHeight = 19.sp,
      )
      LazyColumn(
          modifier = Modifier.fillMaxWidth().heightIn(max = listMaxHeight),
          verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        item {
          AutoTemplateDefaultRow(
              selected = currentTemplateId.isBlank() || !currentTemplateExists,
              onClick = { onPick("") },
          )
        }
        items(templates, key = { it.id }) { template ->
          TemplatePickRow(
              template = template,
              selected = currentTemplateExists && template.id == currentTemplateId,
              onClick = { onPick(template.id) },
          )
        }
      }
    }
  }
}

@Composable
internal fun AutoRedirectTemplateStatusRow(
    template: ConfigTemplate?,
    templateId: String,
    fallbackNoticeId: String,
    onClick: () -> Unit,
) {
  val missingTemplate =
      (templateId.isNotBlank() && template == null) || fallbackNoticeId.isNotBlank()
  val accentColor =
      if (missingTemplate) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary
  val summary =
      when {
        template != null -> "使用模板：${template.name}"
        missingTemplate -> "模板已失效，已回退为仅开启重定向"
        else -> "仅开启重定向，无其它规则配置"
      }
  Column(Modifier.fillMaxWidth()) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(start = 24.dp, end = 16.dp)
                .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      // 二级行用同一套圆角底座，但小一号（22dp/7dp）并整体右缩进，
      // 既与一级行同一语言，又能一眼看出层级；之前的 34dp 圆形既不一致又偏大。
      SettingsRowIcon(SrxIcon.Widget, size = 22.dp, radius = 7.dp)
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            "自动配置模板",
            fontSize = 14.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            summary,
            color =
                if (missingTemplate) accentColor
                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
      }
      SrxRowChevron(
          tint = if (missingTemplate) accentColor else MiuixTheme.colorScheme.onSurface,
      )
    }
    ConfigDivider()
  }
}

@Composable
internal fun SettingSelectRow(
    title: String,
    // 与 CompactSwitchRow 一致：副标题可选，Eta 风格只留标题。
    summary: String? = null,
    value: String,
    onClick: () -> Unit,
    showDivider: Boolean = true,
    leading: @Composable (() -> Unit)? = null,
) {
  if (isSrxThemeCoui()) {
    CouiSettingRow(
        title = title,
        summary = summary,
        leading = leading,
        value = value,
        showChevron = true,
        onClick = onClick,
    )
    return
  }
  // Miuix：与开关行、下拉行同一个官方容器 BasicComponent——标题字号/字重、行高、
  // 右侧值文本的排版全部由库给，不会出现「同一屏里有的行加粗有的行不加粗」。
  Column(Modifier.fillMaxWidth()) {
    top.yukonga.miuix.kmp.basic.BasicComponent(
        title = title,
        summary = summary,
        startAction = leading,
        endActions = {
          Text(
              text = value,
              color = org.srx.manager.ui.theme.LocalSrxColorScheme.current.onSurfaceVariantSummary,
              fontSize = MiuixTheme.textStyles.body2.fontSize,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              textAlign = TextAlign.End,
              // 官方 endActions 的 Row 是顶对齐的，值文本比右侧箭头矮，会看起来偏上；
              // 显式按行高中线对齐。
              modifier = Modifier.widthIn(max = 108.dp).align(Alignment.CenterVertically),
          )
          SrxRowChevron(
              tint = MiuixTheme.colorScheme.onSurface,
              modifier = Modifier.align(Alignment.CenterVertically),
          )
        },
        onClick = onClick,
        insideMargin =
            androidx.compose.foundation.layout.PaddingValues(
                horizontal = 16.dp,
                vertical = 9.dp,
            ),
    )
    if (showDivider) {
      ConfigDivider(startInset = if (leading != null) RowTextInset else 16.dp, endInset = 16.dp)
    }
  }
}

/**
 * 与 [SettingSelectRow] 同外观的二级菜单行。
 * - Miuix：整行直接用官方 `GlassDropdownPreference` —— 行的排版、值文本、箭头、`popupViewGlass` 弹层材质、 4dp→24dp
 *   圆角形变与弧形位移、进出场与宿主生命周期全部由库负责，和「底栏样式」那一行完全同源。
 * - COUI：统一设置行 + 官方 `Menu`（由触点锚点定位于下方或上翻）。
 */
@Composable
internal fun <T> SettingMenuRow(
    title: String,
    value: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    showDivider: Boolean = true,
    leading: @Composable (() -> Unit)? = null,
) {
  // 当前值可能不在选项里（例如强调色被设成非预设色）：补成一个显式选项，
  // 否则 indexOfFirst 返回 -1，下拉会把第一项当成已选中。
  val (menuOptions, selectedIndex) = optionsWithCurrent(options, selected, value)
  if (!isSrxThemeCoui()) {
    val backdrop =
        org.srx.manager.LocalSrxOverlayBackdrop.current ?: org.srx.manager.LocalSrxBackdrop.current
    Column(Modifier.fillMaxWidth()) {
      top.yukonga.miuix.kmp.glass.GlassDropdownPreference(
          onSelectedIndexChange = { index ->
            menuOptions.getOrNull(index)?.first?.takeIf { it != selected }?.let(onSelect)
          },
          items = menuOptions.map { it.second },
          selectedIndex = selectedIndex,
          title = title,
          backdrop = backdrop,
          startAction = leading,
      )
      if (showDivider) {
        ConfigDivider(startInset = if (leading != null) RowTextInset else 16.dp, endInset = 16.dp)
      }
    }
    return
  }

  // COUI：走统一设置行 + 官方 Menu + 触点锚定，
  // 与主题页的顶栏/底栏样式行同一个实现，弹层跟随手指位置。
  org.srx.manager.SrxDropdownRow(
      title = title,
      items = menuOptions.map { it.second },
      selectedIndex = selectedIndex,
      onSelectedIndexChange = { index ->
        menuOptions.getOrNull(index)?.first?.takeIf { it != selected }?.let(onSelect)
      },
      startAction = leading,
  )
}

/**
 * 把「当前值不在选项里」补成一个显式选项。
 *
 * 选中这个追加项时回调的正是当前值（调用方用 `takeIf { it != selected }` 过滤掉），等于什么都不改， 但下拉不会再错误地把第一项高亮成已选中。
 */
private fun <T> optionsWithCurrent(
    options: List<Pair<T, String>>,
    selected: T,
    currentLabel: String,
): Pair<List<Pair<T, String>>, Int> {
  if (options.any { it.first == selected }) {
    return options to options.indexOfFirst { it.first == selected }
  }
  return (options + (selected to currentLabel)) to options.size
}

@Composable
private fun TemplatePickRow(
    template: ConfigTemplate,
    onClick: () -> Unit,
    selected: Boolean = false,
) {
  SelectableDialogRow(
      selected = selected,
      title = template.name,
      subtitle = "${template.config.users.size} 个用户配置",
      onClick = onClick,
      leading = {
        SelectableDialogIcon(
            icon = SrxIcon.File,
            selected = selected,
            shape = RoundedCornerShape(SrxShapes.inner),
        )
      },
  )
}

@Composable
private fun AutoTemplateDefaultRow(selected: Boolean, onClick: () -> Unit) {
  SelectableDialogRow(
      selected = selected,
      title = "仅开启重定向",
      subtitle = "不附加允许路径、沙盒路径或映射规则",
      onClick = onClick,
      leading = {
        SelectableDialogIcon(
            icon = SrxIcon.Ok,
            selected = selected,
            shape = CircleShape,
        )
      },
  )
}

@Composable
private fun SelectableDialogRow(
    selected: Boolean,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: @Composable (() -> Unit)? = null,
) {
  val primary = MiuixTheme.colorScheme.primary
  val dark = isSrxDarkTheme()
  val liquid = isSrxLiquidGlassEnabled()
  val shape = RoundedCornerShape(SrxShapes.inner)
  val interactionSource = remember { MutableInteractionSource() }
  val pressed by interactionSource.collectIsPressedAsState()
  val scale by
      animateFloatAsState(
          targetValue = if (pressed) 0.972f else 1f,
          animationSpec = spring(dampingRatio = 0.72f, stiffness = 620f),
          label = "dialog-option-press",
      )
  val container =
      if (selected) {
        primary.copy(alpha = if (dark) 0.16f else 0.09f)
      } else {
        if (liquid) {
          MiuixTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (dark) 0.78f else 0.72f)
        } else {
          glassSurfaceColor(0.9f)
        }
      }
  val borderColor =
      if (selected) {
        primary.copy(alpha = if (dark) 0.42f else 0.3f)
      } else {
        MiuixTheme.colorScheme.onSurface.copy(alpha = if (dark) 0.085f else 0.06f)
      }
  Row(
      modifier =
          modifier
              .fillMaxWidth()
              .graphicsLayer {
                scaleX = scale
                scaleY = scale
              }
              .then(
                  if (selected) {
                    Modifier.dropShadow(
                        shape,
                        Shadow(
                            radius = 14.dp,
                            color = primary,
                            alpha = if (dark) 0.12f else 0.08f,
                        ),
                    )
                  } else {
                    Modifier
                  },
              )
              .clip(shape)
              .background(container, shape)
              .border(1.dp, borderColor, shape)
              .clickable(
                  interactionSource = interactionSource,
                  indication = null,
                  onClick = onClick,
              )
              .padding(horizontal = 12.dp, vertical = if (subtitle == null) 11.dp else 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(11.dp),
  ) {
    leading?.invoke()
    Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(if (subtitle == null) 0.dp else 2.dp),
    ) {
      Text(
          title,
          color = if (selected) primary else MiuixTheme.colorScheme.onSurface,
          fontWeight = if (selected) FontWeight.Black else FontWeight.Bold,
          fontSize = 14.sp,
          lineHeight = 18.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
      if (subtitle != null) {
        Text(
            subtitle,
            color =
                if (selected) {
                  primary.copy(alpha = if (dark) 0.82f else 0.78f)
                } else {
                  MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
            fontSize = 11.sp,
            lineHeight = 15.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
      }
    }
    SelectionCheckMark(selected)
  }
}

@Composable
private fun SelectableDialogIcon(
    icon: SrxIcon,
    selected: Boolean,
    shape: Shape,
    tint: Color = MiuixTheme.colorScheme.primary,
) {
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
                            alpha = if (isSrxDarkTheme()) 0.14f else 0.1f,
                        ),
                    )
                  } else {
                    Modifier
                  },
              )
              .clip(shape)
              .background(
                  tint.copy(
                      alpha = if (selected) 0.2f else if (isSrxLiquidGlassEnabled()) 0.14f else 0.1f
                  ),
                  shape,
              ),
      contentAlignment = Alignment.Center,
  ) {
    SrxThemeIcon(
        icon = icon,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(18.dp),
    )
  }
}

@Composable
private fun SelectionCheckMark(selected: Boolean) {
  Box(
      modifier = Modifier.size(24.dp),
      contentAlignment = Alignment.Center,
  ) {
    if (selected) {
      Box(
          modifier =
              Modifier.size(23.dp)
                  .dropShadow(
                      CircleShape,
                      Shadow(
                          radius = 9.dp,
                          color = MiuixTheme.colorScheme.primary,
                          alpha = if (isSrxDarkTheme()) 0.2f else 0.16f,
                      ),
                  )
                  .clip(CircleShape)
                  .background(MiuixTheme.colorScheme.primary, CircleShape),
          contentAlignment = Alignment.Center,
      ) {
        SrxThemeIcon(
            icon = SrxIcon.Ok,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(14.dp),
        )
      }
    }
  }
}

/** 通用「锚定选项菜单」：点触发器后在它下方弹出，两个主题都走官方容器。 */
@Composable
internal fun <T> SrxAnchoredOptionMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    bounds: androidx.compose.ui.unit.IntRect?,
    couiAnchor: CouiMenuAnchor? = null,
) {
  val coui = isSrxThemeCoui()
  if (coui) {
    // COUI：由官方 Menu 负责 POPUP、材质与进退场；调用方只需把触点锚点挂在触发器上。
    CouiMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        items =
            options.map { (option, label) ->
              CouiMenuItem(value = option, text = label, selected = option == selected)
            },
        onItemClick = { item ->
          onDismiss()
          if (item.value != selected) onSelect(item.value)
        },
        showSelectionCheckmark = true,
        anchor = couiAnchor,
    )
    return
  }

  // Miuix：官方 `OverlayListPopup` + `ListPopupColumn` + `DropdownImpl`，材质与进出场动画由库提供。
  // 定位用调用点量好的锚点（窗口坐标），下方放不下时向上翻，避免贴边被裁。
  val gapPx = with(androidx.compose.ui.platform.LocalDensity.current) { 6.dp.roundToPx() }
  val edgePx = with(androidx.compose.ui.platform.LocalDensity.current) { 12.dp.roundToPx() }
  val positionProvider =
      remember(bounds, gapPx, edgePx) {
        object : MiuixPopupPositionProvider {
          override fun calculatePosition(
              anchorBounds: androidx.compose.ui.unit.IntRect,
              windowBounds: androidx.compose.ui.unit.IntRect,
              layoutDirection: androidx.compose.ui.unit.LayoutDirection,
              popupContentSize: androidx.compose.ui.unit.IntSize,
              popupMargin: androidx.compose.ui.unit.IntRect,
              alignment: MiuixPopupPositionProvider.Align,
          ): androidx.compose.ui.unit.IntOffset {
            val anchor = bounds ?: anchorBounds
            // 官方弹层离屏幕边缘有留白，之前用 popupMargin（可能为 0）就贴到边上了。
            val margin = maxOf(popupMargin.left, edgePx)
            val maxX =
                (windowBounds.right - popupContentSize.width - margin).coerceAtLeast(
                    windowBounds.left + margin
                )
            val x = anchor.left.coerceIn(windowBounds.left + margin, maxX)
            val below = anchor.bottom + gapPx
            val above = anchor.top - popupContentSize.height - gapPx
            val maxY =
                (windowBounds.bottom - popupContentSize.height).coerceAtLeast(windowBounds.top)
            val y =
                if (below <= maxY) below.coerceAtLeast(windowBounds.top)
                else above.coerceIn(windowBounds.top, maxY)
            return androidx.compose.ui.unit.IntOffset(x, y)
          }

          override fun getMargins(): PaddingValues = PaddingValues(0.dp)
        }
      }
  MiuixOverlayListPopup(
      show = expanded,
      onDismissRequest = onDismiss,
      popupPositionProvider = positionProvider,
      // 关掉压暗后列表弹层连底色都没有（选项直接浮在列表上），所以保留官方默认的
      // 窗口压暗——这是 Miuix 列表弹层的标准形态。
      // 不再给 popupModifier 套 glassPanel：这个 modifier 作用在**全屏根**上，
      // 结果是整页被模糊（官方 rc03 没有暴露独立的玻璃下拉弹层）。
  ) {
    MiuixListPopupColumn {
      options.forEachIndexed { index, (option, label) ->
        MiuixDropdownImpl(
            text = label,
            optionSize = options.size,
            isSelected = option == selected,
            index = index,
            onSelectedIndexChange = {
              onDismiss()
              if (option != selected) onSelect(option)
            },
        )
      }
    }
  }
}
