package org.srx.manager.ui.screen

import android.annotation.SuppressLint
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import org.srx.manager.CenteredDialog
import org.srx.manager.SectionTitle
import org.srx.manager.SettingGroup
import org.srx.manager.SrxConfirmDialog
import org.srx.manager.SrxDialogButton
import org.srx.manager.SrxDialogButtonRole
import org.srx.manager.SrxIconPalette
import org.srx.manager.SrxProgressiveListPage
import org.srx.manager.SrxTextField
import org.srx.manager.SrxThemeOverlay
import org.srx.manager.appMeshBackground
import org.srx.manager.data.BottomBarStyle
import org.srx.manager.data.TopBarStyle
import org.srx.manager.data.UiColorSpec
import org.srx.manager.data.UiColorStyle
import org.srx.manager.data.UiPreferences
import org.srx.manager.data.UiThemeMode
import org.srx.manager.data.UiThemeStyle
import org.srx.manager.data.effectiveColorSpec
import org.srx.manager.srxPrimaryColor
import org.srx.manager.srxRememberListState
import org.srx.manager.ui.theme.LocalSrxColorScheme
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxRowMetrics
import org.srx.manager.ui.theme.SrxText as Text
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val PageScaleMinPercent = 80
private const val PageScaleMaxPercent = 110

@Composable
internal fun ThemeSettingsScreen(
    prefs: UiPreferences,
    onBack: () -> Unit,
    onBottomBarStyle: (BottomBarStyle) -> Unit,
    onTopBarStyle: (TopBarStyle) -> Unit,
    onBlurEffect: (Boolean) -> Unit,
    onDynamicColor: (Boolean) -> Unit,
    onAccentColor: (Int) -> Unit,
    onColorStyle: (UiColorStyle) -> Unit,
    onColorSpec: (UiColorSpec) -> Unit,
    onThemeMode: (UiThemeMode) -> Unit,
    onThemeStyle: (UiThemeStyle) -> Unit,
    onPredictiveBack: (Boolean) -> Unit,
    onSwipeBack: (Boolean) -> Unit,
    onPageSwipe: (Boolean) -> Unit,
    onPageScale: (Float) -> Unit,
) {
  var showPageScaleEditor by remember { mutableStateOf(false) }
  var showRefreshIconConfirm by remember { mutableStateOf(false) }
  val context = LocalContext.current
  // overlay 图标底色随主题色走，必须在可组合作用域里算好（点击回调里取不到 CompositionLocal）。
  val primaryColor = srxPrimaryColor()
  val iconTile = remember(primaryColor) { SrxIconPalette.tile(primaryColor.toArgb()) }

  // 这里的 LazyColumn 内容 lambda 不是 @Composable，取不了 CompositionLocal，
  // 所以先在可组合作用域里算好，下面只用布尔值。
  val couiStyle = isSrxThemeCoui()
  val listState = srxRememberListState("theme")
  val bottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  SrxProgressiveListPage(
      title = "主题与外观",
      onBack = onBack,
      listState = listState,
      bottomPadding = bottomPadding,
      topSpacing = 18.dp,
      verticalArrangement = Arrangement.spacedBy(SrxRowMetrics.groupSpacing()),
  ) {
    item { ThemePreview(prefs = prefs, modifier = Modifier.fillMaxWidth()) }
    item {
      SectionTitle("主题模式")
      ThemeModeSelector(
          mode = prefs.themeMode,
          onMode = onThemeMode,
          modifier = Modifier.fillMaxWidth(),
      )
    }
    item {
      SectionTitle("主题风格")
      SettingGroup() {
        item {
          SettingMenuRow(
              title = "主题风格",
              leading = { SettingsRowIcon(SrxIcon.SplitScreenHorizontal) },
              value = themeStyleLabel(prefs.themeStyle),
              options = ThemeStyleSelectOptions,
              selected = prefs.themeStyle,
              onSelect = onThemeStyle,
          )
        }
      }
    }
    // COUI 下整节颜色设置都不显示：动态取色对 COUI 无效，强调色也由 COUI 原生色板接管。
    if (!couiStyle) {
      item {
        SectionTitle("颜色")
        SettingGroup() {
          item {
            CompactSwitchRow(
                title = "动态取色",
                icon = SrxIcon.Refresh,
                checked = prefs.dynamicColor,
                onCheckedChange = onDynamicColor,
                showDivider = prefs.dynamicColor,
            )
          }
          if (prefs.dynamicColor) {
            item {
              SettingMenuRow(
                  title = "强调色",
                  leading = { SettingsRowIcon(SrxIcon.Stylus) },
                  value = accentColorLabel(prefs.accentColor),
                  options = AccentColorOptions,
                  selected = prefs.accentColor,
                  onSelect = onAccentColor,
                  showDivider = prefs.accentColor != 0,
              )
            }
          }
          if (prefs.dynamicColor && prefs.accentColor != 0) {
            item {
              SettingMenuRow(
                  title = "色彩风格",
                  leading = { SettingsRowIcon(SrxIcon.Tags) },
                  value = colorStyleLabel(prefs.colorStyle),
                  options = ColorStyleOptions,
                  selected = prefs.colorStyle,
                  onSelect = onColorStyle,
              )
            }
            item {
              SettingMenuRow(
                  title = "色彩标准",
                  leading = { SettingsRowIcon(SrxIcon.Cycle) },
                  // 显示与实际都是 effectiveColorSpec：风格不支持 2025 时一律 2021，
                  // 界面上不会再出现「显示 2021、实际传 2025」的错位。
                  value = colorSpecLabel(effectiveColorSpec(prefs.colorStyle, prefs.colorSpec)),
                  // 色彩标准按当前风格联动（官方规则：Cmf 与不支持 2025 的风格只有 2021）。
                  options = colorSpecOptionsFor(prefs.colorStyle),
                  selected = effectiveColorSpec(prefs.colorStyle, prefs.colorSpec),
                  onSelect = onColorSpec,
              )
            }
          }
        }
      }
    }
    item {
      SectionTitle("显示")
      SettingGroup() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
          item {
            CompactSwitchRow(
                title = "预测性返回手势",
                icon = SrxIcon.BackChevron,
                checked = prefs.predictiveBack,
                onCheckedChange = onPredictiveBack,
            )
          }
        }
        item {
          PageScaleControl(
              scale = prefs.pageScale,
              onOpenEditor = { showPageScaleEditor = true },
              onScaleChange = onPageScale,
          )
        }
      }
    }
    item {
      SectionTitle("手势")
      SettingGroup() {
        item {
          CompactSwitchRow(
              title = "横移返回手势",
              icon = SrxIcon.SwapSmallWindows,
              checked = prefs.swipeBackGesture,
              onCheckedChange = onSwipeBack,
          )
        }
        item {
          CompactSwitchRow(
              title = "页面切换手势",
              icon = SrxIcon.MultiScreen,
              checked = prefs.pageSwipeGesture,
              onCheckedChange = onPageSwipe,
              showDivider = false,
          )
        }
      }
    }
    item {
      SectionTitle("视觉效果")
      SettingGroup() {
        // 官方示例的 "Enable Blur Effect"：只在设备支持 RuntimeShader 时出现。
        // 关闭后顶栏 / 底栏 / 弹窗都不再录制背景，全部回落为不透明表面；
        // 顶栏样式与底栏样式里的「模糊 / 渐进模糊」保持可选，重新打开后立刻生效。
        if (isRuntimeShaderSupported()) {
          item {
            CompactSwitchRow(
                title = "模糊效果",
                icon = SrxIcon.PaperTexture,
                checked = prefs.blurEffect,
                onCheckedChange = onBlurEffect,
            )
          }
        }
        // 顶栏样式是 Miuix 的折叠模糊档位；COUI 顶栏固定为原生渐进模糊，不再展示无效设置。
        if (!couiStyle) {
          item { TopBarStyleRow(style = prefs.topBarStyle, onSelect = onTopBarStyle) }
        }
        item { BottomBarStyleRow(style = prefs.bottomBarStyle, onSelect = onBottomBarStyle) }
        item {
          ActionRow(
              title = "刷新桌面图标",
              icon = SrxIcon.Refresh,
              // 重建桌面会让当前桌面短暂闪烁/黑一下，先弹确认再执行（此前点一下就直接重建）。
              onClick = { showRefreshIconConfirm = true },
              showDivider = false,
          )
        }
      }
    }
  }
  PageScaleDialog(
      show = showPageScaleEditor,
      scale = prefs.pageScale,
      onDismiss = { showPageScaleEditor = false },
      onSave = {
        onPageScale(it)
        showPageScaleEditor = false
      },
  )
  // 刷新桌面图标要先确认：部分桌面会黑屏/闪一下，属于"能看见副作用"的操作。
  // 用项目通用的 SrxConfirmDialog（与 MainActivity 里几处确认弹窗同一套 44dp 按钮布局），
  // 不再手写 CenteredDialog + 两个 GlassTextButton。
  SrxConfirmDialog(
      show = showRefreshIconConfirm,
      title = "刷新桌面图标",
      summary = "将请求桌面重新加载图标缓存。部分系统桌面会短暂闪一下，已打开的文件夹可能收起。",
      onDismiss = { showRefreshIconConfirm = false },
      onConfirm = {
        showRefreshIconConfirm = false
        // 与页面配色同源：把"当前该有的底色"一并传下去，先写 overlay 再重建桌面。
        SrxThemeOverlay.requestLauncherRefresh(context, iconTile)
      },
      confirmText = "刷新",
  )
}

@SuppressLint("ConfigurationScreenWidthHeight")
@Composable
internal fun ThemePreview(prefs: UiPreferences, modifier: Modifier = Modifier) {
  // 预览卡在两个主题下共用，必须读统一色板：COUI 分支里没有 MiuixTheme，
  // 读 MiuixTheme 会回落到库默认蓝，预览色就和实际主题不一致（用户看到的"预览不对"）。
  val colors = LocalSrxColorScheme.current
  val configuration = LocalConfiguration.current
  val screenRatio =
      configuration.screenWidthDp.toFloat() / configuration.screenHeightDp.coerceAtLeast(1)
  val frameShape = RoundedCornerShape(20.dp)
  val rowShape = RoundedCornerShape(12.dp)
  val glassSurface = colors.surface.copy(alpha = 0.58f)
  val hairline = colors.onSurface.copy(alpha = 0.08f)
  Box(modifier = modifier, contentAlignment = Alignment.Center) {
    Box(
        modifier =
            Modifier.fillMaxWidth(0.4f)
                .widthIn(max = 190.dp)
                .aspectRatio(screenRatio)
                .clip(frameShape)
                .appMeshBackground()
                .border(1.dp, colors.onSurface.copy(alpha = 0.12f), frameShape),
    ) {
      Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Box(modifier = Modifier.fillMaxWidth().height(24.dp)) {
            Box(
                Modifier.align(Alignment.BottomStart)
                    .width(48.dp)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(colors.onSurface),
            )
            Box(
                Modifier.align(Alignment.TopEnd)
                    .width(20.dp)
                    .height(5.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(colors.onSurface.copy(alpha = 0.34f)),
            )
          }
          Box(
              Modifier.fillMaxWidth()
                  .weight(1.2f)
                  .clip(RoundedCornerShape(16.dp))
                  .background(colors.primary.copy(alpha = 0.88f)),
          )
          Column(
              modifier = Modifier.fillMaxWidth().weight(1f),
              verticalArrangement = Arrangement.spacedBy(7.dp),
          ) {
            repeat(3) {
              Box(
                  Modifier.fillMaxWidth()
                      .weight(1f)
                      .clip(rowShape)
                      .background(glassSurface)
                      .border(1.dp, hairline, rowShape),
              )
            }
          }
        }
        BottomBarMock(
            style = prefs.bottomBarStyle,
            glassSurface = glassSurface,
            hairline = hairline,
        )
      }
    }
  }
}

/**
 * 底栏预览：与 [BottomNavigation] 的三档一一对应——贴边全宽、玻璃胶囊、悬浮液态胶囊。
 *
 * 之前只看 `floatingBottomBar` 这一个历史开关，用户切了样式预览图也不动，等于预览在骗人。
 */
@Composable
private fun BottomBarMock(
    style: BottomBarStyle,
    glassSurface: Color,
    hairline: Color,
) {
  val colors = MiuixTheme.colorScheme
  val widthFraction =
      when (style) {
        BottomBarStyle.Standard -> 1f
        BottomBarStyle.Glass -> 0.82f
        BottomBarStyle.Liquid -> 0.72f
      }
  val bottomPadding =
      when (style) {
        BottomBarStyle.Standard -> 0.dp
        BottomBarStyle.Glass -> 8.dp
        BottomBarStyle.Liquid -> 12.dp
      }
  // 贴边档是方角横条，另外两档都是胶囊。
  val shape =
      if (style == BottomBarStyle.Standard) RoundedCornerShape(0.dp) else RoundedCornerShape(16.dp)
  Box(
      modifier = Modifier.fillMaxWidth().padding(bottom = bottomPadding),
      contentAlignment = Alignment.Center,
  ) {
    Row(
        modifier =
            Modifier.fillMaxWidth(widthFraction)
                .height(32.dp)
                .clip(shape)
                .background(glassSurface)
                .border(1.dp, hairline, shape)
                .padding(horizontal = if (style == BottomBarStyle.Standard) 10.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement =
            if (style == BottomBarStyle.Standard) {
              Arrangement.SpaceEvenly
            } else {
              Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally)
            },
    ) {
      repeat(4) { index ->
        Box(
            Modifier.size(8.dp)
                .clip(CircleShape)
                .background(
                    if (index == 0) {
                      colors.primary
                    } else {
                      colors.onSurfaceVariantSummary.copy(alpha = 0.42f)
                    }
                ),
        )
      }
    }
  }
}

@Composable
private fun PageScaleControl(
    scale: Float,
    onOpenEditor: () -> Unit,
    onScaleChange: (Float) -> Unit,
) {
  var sliderValue by remember(scale) { mutableFloatStateOf(scale.coerceIn(0.8f, 1.1f)) }
  // 官方容器 BasicComponent：标题/摘要/右侧值/底部动作的排版与行高都归库；
  // 滑块本来就是官方 Slider，“点数值精确输入”只挂在右侧值上——如果把整行做成点击，
  // 拖动滑块会被行的 clickable 抢走。
  if (org.srx.manager.ui.theme.isSrxThemeCoui()) {
    // COUI：标题行与滑块均由官方组件负责；拖动松手后才提交设置，右侧数值可点开精确输入。
    val scheme = LocalSrxColorScheme.current
    Column(Modifier.fillMaxWidth()) {
      com.itos.coui.layout.Item(
          title = {
            com.itos.coui.text.Text(
                text = "界面缩放",
                kind = com.itos.coui.text.CouiTextKind.ItemTitle,
                color = scheme.onSurface,
            )
          },
          icon = { SettingsRowIcon(SrxIcon.FitToScreen) },
          trailing = {
            com.itos.coui.text.Text(
                modifier =
                    Modifier.clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenEditor)
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                text = pageScalePercentLabel(sliderValue),
                kind = com.itos.coui.text.CouiTextKind.ItemValue,
                color = scheme.onSurfaceVariantSummary,
            )
          },
      )
      com.itos.coui.slider.Slider(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
          value = sliderValue,
          onValueChange = { sliderValue = it },
          onValueChangeFinished = { onScaleChange(sliderValue) },
          valueRange = 0.8f..1.1f,
          // 0.8 / 0.9 / 1.0 / 1.1 四个档位对应两个内部等分点。
          steps = 2,
          showTickMarks = true,
      )
    }
    return
  }
  top.yukonga.miuix.kmp.basic.BasicComponent(
      title = "界面缩放",
      startAction = { SettingsRowIcon(SrxIcon.FitToScreen) },
      endActions = {
        Text(
            text = pageScalePercentLabel(sliderValue),
            color = MiuixTheme.colorScheme.primary,
            fontSize = 14.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Bold,
            modifier =
                Modifier.clickable(onClick = onOpenEditor)
                    .padding(horizontal = 4.dp, vertical = 6.dp),
        )
      },
      insideMargin =
          androidx.compose.foundation.layout.PaddingValues(
              start = 16.dp,
              end = 16.dp,
              top = 12.dp,
              bottom = 6.dp,
          ),
      bottomAction = {
        Slider(
            value = sliderValue,
            onValueChange = { sliderValue = it },
            onValueChangeFinished = { onScaleChange(sliderValue) },
            valueRange = 0.8f..1.1f,
            showKeyPoints = true,
            keyPoints = listOf(0.8f, 0.9f, 1f, 1.1f),
            magnetThreshold = 0.01f,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
        )
      },
  )
}

internal fun themeModeLabel(mode: UiThemeMode): String =
    when (mode) {
      UiThemeMode.Light -> "浅色"
      UiThemeMode.Dark -> "深色"
      UiThemeMode.System -> "跟随系统"
    }

private val ThemeStyleSelectOptions =
    listOf(
        // 与 Eta 一致：只显示风格名，不带括号里的系统名。
        UiThemeStyle.Miuix to "Miuix",
        UiThemeStyle.Coui to "COUI",
    )

private fun themeStyleLabel(style: UiThemeStyle): String =
    ThemeStyleSelectOptions.firstOrNull { it.first == style }?.second ?: "Miuix"

private fun pageScalePercent(scale: Float): Int =
    (scale.coerceIn(PageScaleMinPercent / 100f, PageScaleMaxPercent / 100f) * 100).roundToInt()

private fun pageScalePercentLabel(scale: Float): String = "${pageScalePercent(scale)}%"

@Composable
private fun PageScaleDialog(
    show: Boolean,
    scale: Float,
    onDismiss: () -> Unit,
    onSave: (Float) -> Unit,
) {
  var input by remember(show, scale) { mutableStateOf(pageScalePercent(scale).toString()) }
  val parsed = input.toIntOrNull()
  val clamped = parsed?.coerceIn(PageScaleMinPercent, PageScaleMaxPercent)
  val isInvalid = input.isNotBlank() && parsed == null
  // 统一走 CenteredDialog：底部对齐、离开底边，且带 imePadding —— 输入框聚焦时
  // 整块被输入法顶起（旧版居中弹窗做不到这个观感）。
  CenteredDialog(
      show = show,
      title = "界面缩放",
      summary = "降低比例可以缓解 DPI 或字体放大后的文本截断；范围 80% - 110%。",
      onDismiss = onDismiss,
      actions =
          listOf(
              SrxDialogButton("取消", onDismiss),
              SrxDialogButton(
                  "保存",
                  {
                    input.toIntOrNull()?.coerceIn(PageScaleMinPercent, PageScaleMaxPercent)?.let {
                      onSave(it / 100f)
                    }
                  },
                  SrxDialogButtonRole.Primary,
              ),
          ),
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
      SrxTextField(
          value = input,
          onValueChange = { value -> input = value.filter(Char::isDigit).take(3) },
          label = "缩放百分比",
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
      )
      Text(
          text =
              when {
                isInvalid || parsed == null -> "请输入 80 - 110"
                clamped != parsed -> "将保存为 ${clamped}%"
                else -> "当前为 ${clamped}%"
              },
          color =
              if (isInvalid || parsed == null) {
                MiuixTheme.colorScheme.error
              } else {
                MiuixTheme.colorScheme.onSurfaceVariantSummary
              },
          fontSize = 12.sp,
          lineHeight = 16.sp,
      )
    }
  }
}

/**
 * 「底栏样式」设置行：经典（贴边）/ 悬浮胶囊 / iOS 液态玻璃 三选一。
 *
 * 胶囊档在 Miuix 下显示为 HyperOS 4 玻璃，在 COUI 下显示为 COUI 悬浮胶囊；Miuix 使用官方 GlassDropdownPreference，COUI
 * 使用统一设置行 + 官方 Menu。三档实现见 MainBars.kt。
 */
@Composable
private fun BottomBarStyleRow(
    style: BottomBarStyle,
    onSelect: (BottomBarStyle) -> Unit,
) {
  val items =
      if (isSrxThemeCoui()) {
        listOf("经典（贴边）", "COUI 悬浮胶囊", "iOS 液态玻璃")
      } else {
        listOf("经典（贴边）", "HyperOS 4 玻璃", "iOS 液态玻璃")
      }
  org.srx.manager.SrxDropdownRow(
      title = "底栏样式",
      items = items,
      selectedIndex = style.ordinal,
      onSelectedIndexChange = { onSelect(BottomBarStyle.entries[it]) },
      startAction = { SettingsRowIcon(SrxIcon.PadDevice) },
  )
}

/**
 * 「顶栏样式」设置行：模糊 / 渐进模糊，直接对应官方 `GlassTopAppBar(progressiveBlur)`。
 *
 * 材质模糊关闭时顶栏本身就不采样背景（整块实色），这两档只在开启模糊时才有区别。
 */
@Composable
private fun TopBarStyleRow(
    style: TopBarStyle,
    onSelect: (TopBarStyle) -> Unit,
) {
  org.srx.manager.SrxDropdownRow(
      title = "顶栏样式",
      items = listOf("模糊", "渐进模糊"),
      selectedIndex = style.ordinal,
      onSelectedIndexChange = { onSelect(TopBarStyle.entries[it]) },
      startAction = { SettingsRowIcon(SrxIcon.TopNavigation) },
  )
}
