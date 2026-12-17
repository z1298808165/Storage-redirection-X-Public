package org.srx.manager.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowInsetsControllerCompat
import com.itos.coui.dialog.CouiDialogDefaults
import com.itos.coui.menu.ProvideCouiMenuBackdrop
import com.itos.coui.theme.CouiColorScheme
import com.itos.coui.theme.CouiPresets
import com.itos.coui.theme.CouiTheme
import com.itos.coui.theme.CouiTypography
import org.srx.manager.SrxIconPalette
import org.srx.manager.data.TopBarStyle
import org.srx.manager.data.UiColorSpec
import org.srx.manager.data.UiColorStyle
import org.srx.manager.data.UiThemeMode
import org.srx.manager.data.UiThemeStyle
import org.srx.manager.data.effectiveColorSpec
import org.srx.manager.ui.coui.LocalCouiBlurEnabled
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.Colors as MiuixColors
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.lightColorScheme as miuixLightColorScheme

private val LocalSrxDarkTheme = staticCompositionLocalOf { false }
private val LocalSrxLiquidGlass = staticCompositionLocalOf { true }
private val LocalSrxTopBarStyle = staticCompositionLocalOf { TopBarStyle.Progressive }
private val LocalSrxThemeStyle = staticCompositionLocalOf { UiThemeStyle.Miuix }

/**
 * 用户偏好里的「模糊效果」开关（官方示例的 "Enable Blur Effect"）。
 *
 * 只承载偏好值；能力探测（`isRuntimeShaderSupported()`）由设置页决定是否显示该开关， 由各个 backdrop
 * 录制点决定是否真的产生模糊层，避免同一个能力判断散落成两套语义。
 */
val LocalSrxBlurEnabled = staticCompositionLocalOf { true }

/** 是否启用动态取色：Miuix 主题按壁纸/种子生成色板，COUI 主题保持原生色板。 */
val LocalSrxDynamicColor = staticCompositionLocalOf { false }

/** 主题切换会 dispose 内容子树；把 SaveableStateHolder 提到主题之外，由它在子树重建时托管 rememberSaveable 状态。 */
val LocalSrxSaveableStateHolder =
    staticCompositionLocalOf<androidx.compose.runtime.saveable.SaveableStateHolder?> { null }

/**
 * 两个主题共享的项目级语义色板。
 *
 * Miuix 模式直接使用 `ThemeController` 生成的 `Colors`；COUI 模式使用 COUI 原生预设作为中性面， 再把同样的语义角色映射成 `Colors` 供共享的
 * Miuix 宿主组件读取。这样不会出现旧版在 COUI 主题里混入另一套蓝/灰，也不会在页面背景上重复叠色。
 */
val LocalSrxColorScheme = staticCompositionLocalOf<MiuixColors> { miuixLightColorScheme() }

@Composable
fun SrxTheme(
    dynamicColor: Boolean = false,
    accentColor: Int = 0,
    colorStyle: UiColorStyle = UiColorStyle.TonalSpot,
    colorSpec: UiColorSpec = UiColorSpec.Spec2025,
    themeMode: UiThemeMode = UiThemeMode.System,
    themeStyle: UiThemeStyle = UiThemeStyle.Miuix,
    liquidGlass: Boolean = true,
    blurEffect: Boolean = true,
    topBarStyle: TopBarStyle = TopBarStyle.Progressive,
    content: @Composable () -> Unit,
) {
  val context = LocalContext.current
  val systemDark = isSystemInDarkTheme()
  val dark =
      when (themeMode) {
        UiThemeMode.Light -> false
        UiThemeMode.Dark -> true
        UiThemeMode.System -> systemDark
      }
  // COUI 主题不使用 Miuix 的动态取色/色彩风格状态；切换回 Miuix 时再由原状态恢复。
  val effectiveDynamicColor = dynamicColor && themeStyle == UiThemeStyle.Miuix
  // 动态取色且没选强调色时必须传 null：ThemeController 在 Monet 模式下会直接走
  // platformDynamicColors()（系统壁纸取色，等于官方示例的结果）。
  val keyColor: Color? =
      when {
        !effectiveDynamicColor -> Color(0xFF8EA8F8)
        accentColor != 0 -> Color(accentColor)
        else -> null
      }
  val paletteSpec = effectiveColorSpec(colorStyle, colorSpec)
  val miuixController =
      remember(dark, effectiveDynamicColor, keyColor, colorStyle, paletteSpec) {
        ThemeController(
            colorSchemeMode =
                when (themeMode) {
                  UiThemeMode.Light ->
                      if (effectiveDynamicColor) ColorSchemeMode.MonetLight
                      else ColorSchemeMode.Light
                  UiThemeMode.Dark ->
                      if (effectiveDynamicColor) ColorSchemeMode.MonetDark else ColorSchemeMode.Dark
                  UiThemeMode.System ->
                      if (effectiveDynamicColor) ColorSchemeMode.MonetSystem
                      else ColorSchemeMode.System
                },
            keyColor = keyColor,
            isDark = dark,
            paletteStyle = colorStyle,
            colorSpec = paletteSpec,
        )
      }
  val miuixColors = miuixController.currentColors()
  val couiColors =
      when (themeStyle) {
        UiThemeStyle.Miuix -> null
        UiThemeStyle.Coui -> if (dark) CouiPresets.Dark else CouiPresets.Light
      }
  val resolvedColors =
      if (couiColors != null) miuixColorsFromCoui(miuixColors, couiColors, dark) else miuixColors

  val scopedContent: @Composable () -> Unit = {
    LaunchedEffect(dark) {
      val window = (context as? Activity)?.window ?: return@LaunchedEffect
      WindowInsetsControllerCompat(window, window.decorView).apply {
        isAppearanceLightStatusBars = !dark
        isAppearanceLightNavigationBars = !dark
      }
    }
    val saveableHolder = LocalSrxSaveableStateHolder.current
    CompositionLocalProvider(
        LocalSrxDarkTheme provides dark,
        LocalSrxLiquidGlass provides liquidGlass,
        LocalSrxBlurEnabled provides blurEffect,
        LocalSrxTopBarStyle provides topBarStyle,
        LocalSrxThemeStyle provides themeStyle,
        LocalSrxDynamicColor provides effectiveDynamicColor,
        LocalSrxColorScheme provides resolvedColors,
    ) {
      val primaryForIcon = LocalSrxColorScheme.current.primary
      val iconTile = remember(primaryForIcon) { SrxIconPalette.tile(primaryForIcon.toArgb()) }
      SideEffect { SrxIconPalette.reportTile(iconTile) }
      if (saveableHolder != null) {
        saveableHolder.SaveableStateProvider("srx-app") { content() }
      } else {
        content()
      }
    }
  }

  when (themeStyle) {
    UiThemeStyle.Miuix -> MiuixTheme(controller = miuixController) { scopedContent() }
    UiThemeStyle.Coui -> {
      val colors = requireNotNull(couiColors)
      // 宿主继续保留唯一的 MiuixTheme，使共享布局组件有完整文字/颜色基础；
      // COUI 组件只在内部 CouiTheme 作用域读取 COUI 原生色板与材质，互不覆盖。
      MiuixTheme(colors = resolvedColors) {
        CouiTheme(darkTheme = dark, colorScheme = colors, typography = CouiTypography()) {
          CompositionLocalProvider(LocalCouiBlurEnabled provides blurEffect) {
            if (blurEffect) {
              // 菜单/弹窗的窗口源必须包住页面正文，但弹窗与菜单自身由独立窗口组合，不会进入该源。
              ProvideCouiMenuBackdrop { modifier ->
                Box(Modifier.fillMaxSize().then(modifier)) { scopedContent() }
              }
            } else {
              scopedContent()
            }
          }
        }
      }
    }
  }
}

@Composable @ReadOnlyComposable fun isSrxDarkTheme(): Boolean = LocalSrxDarkTheme.current

@Composable @ReadOnlyComposable fun isSrxLiquidGlassEnabled(): Boolean = LocalSrxLiquidGlass.current

/** 顶栏是否使用渐进模糊（官方 `GlassTopAppBar(progressiveBlur)`）。 */
@Composable
@ReadOnlyComposable
fun isSrxTopBarProgressiveBlur(): Boolean = LocalSrxTopBarStyle.current == TopBarStyle.Progressive

@Composable
@ReadOnlyComposable
fun isSrxThemeCoui(): Boolean = LocalSrxThemeStyle.current == UiThemeStyle.Coui

/** 把 COUI 原生预设映射到项目共享的 Miuix 颜色角色，COUI 分支只负责语义对齐。 */
private fun miuixColorsFromCoui(
    seed: MiuixColors,
    coui: CouiColorScheme,
    dark: Boolean,
): MiuixColors {
  val error = CouiDialogDefaults.colors(dark).destructive
  val accentContainerAlpha = if (dark) 0.22f else 0.12f
  return seed.copy(
      primary = coui.accent,
      onPrimary = coui.onAccent,
      primaryContainer = coui.accent.copy(alpha = accentContainerAlpha),
      onPrimaryContainer = coui.accent,
      secondaryContainer = coui.container,
      onSecondaryContainer = coui.onSurface,
      tertiaryContainer = coui.accent.copy(alpha = accentContainerAlpha),
      onTertiaryContainer = coui.accent,
      background = coui.background,
      surface = coui.surface,
      surfaceContainer = coui.card,
      surfaceContainerHigh = coui.container,
      surfaceContainerHighest = coui.container,
      onBackground = coui.onSurface,
      onSurface = coui.onSurface,
      onSurfaceContainer = coui.onSurface,
      onSurfaceVariantSummary = coui.onSurfaceVariant,
      onSurfaceVariantActions = coui.onSurfaceVariant,
      outline = coui.outlineVariant,
      error = error,
      onError = Color.White,
  )
}
