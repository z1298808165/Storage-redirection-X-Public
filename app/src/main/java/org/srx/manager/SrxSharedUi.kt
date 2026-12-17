package org.srx.manager

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.backdrop.couiBackdrop
import com.itos.coui.button.Button as CouiButton
import com.itos.coui.button.CouiButtonDefaults
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.dialog.CouiDialogAction
import com.itos.coui.dialog.CouiDialogDefaults
import com.itos.coui.dialog.CouiDialogPlacement
import com.itos.coui.dialog.Dialog as CouiDialog
import com.itos.coui.layout.Divider as CouiDivider
import com.itos.coui.menu.CouiMenuItem
import com.itos.coui.menu.Menu as CouiMenu
import com.itos.coui.menu.couiMenuAnchor
import com.itos.coui.menu.rememberCouiMenuAnchor
import com.itos.coui.menu.rememberCouiWindowBackdrop
import com.itos.coui.scroll.rememberCouiOverscrollEffect
import com.itos.coui.shape.CouiShape
import com.itos.coui.text.CouiTextKind
import com.itos.coui.textfield.CouiTextFieldDefaults
import com.itos.coui.textfield.TextField as CouiTextField
import com.kyant.backdrop.Backdrop as KyantBackdrop
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.srx.manager.ui.component.rememberSyncedTextFieldState
import org.srx.manager.ui.coui.CouiPageTopBar
import org.srx.manager.ui.coui.CouiRoundIconAction
import org.srx.manager.ui.coui.CouiSettingRow
import org.srx.manager.ui.coui.LocalCouiBlurEnabled
import org.srx.manager.ui.coui.couiCardFill
import org.srx.manager.ui.coui.couiPanelEdge
import org.srx.manager.ui.coui.rememberCouiPageBackdrop
import org.srx.manager.ui.liquid.lens
import org.srx.manager.ui.liquid.vibrancy
import org.srx.manager.ui.theme.LocalSrxBlurEnabled
import org.srx.manager.ui.theme.LocalSrxColorScheme
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxRowMetrics
import org.srx.manager.ui.theme.SrxShapes
import org.srx.manager.ui.theme.SrxText as Text
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.isSrxLiquidGlassEnabled
import org.srx.manager.ui.theme.isSrxThemeCoui
import org.srx.manager.ui.theme.isSrxTopBarProgressiveBlur
import org.srx.manager.ui.theme.srxAccentColor
import org.srx.manager.ui.theme.srxPageBackgroundColor
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TextFieldColors
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.blur
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.utils.overScrollVertical

@Composable
internal fun srxSuccessColor(): Color =
    if (isSrxDarkTheme()) Color(0xFF50E0B1) else Color(0xFF14B37D)

@Composable
internal fun srxWarningColor(): Color =
    if (isSrxDarkTheme()) Color(0xFFF0C45C) else Color(0xFFD48B16)

@Composable
internal fun srxDangerColor(): Color =
    if (isSrxDarkTheme()) Color(0xFFFF7A7A) else Color(0xFFD94D4D)

@Composable internal fun srxPrimaryColor(): Color = LocalSrxColorScheme.current.primary

private val RoundActionSize = 38.dp
private val RoundActionIconSize = 19.dp

internal val LocalSrxBackdrop = staticCompositionLocalOf<Backdrop?> { null }

internal val LocalSrxOverlayBackdrop = staticCompositionLocalOf<Backdrop?> { null }
internal val LocalSrxKyantBackdrop = staticCompositionLocalOf<KyantBackdrop?> { null }

@Composable
internal fun glassSurfaceColor(alpha: Float = 0.7f): Color =
    // COUI 的内部面板（搜索框、胶囊、内层卡片）应取 COUI 卡片色：
    // surfaceContainerHigh 在 Monet 下带壁纸色相，会把面板染上一层取色。
    if (isSrxThemeCoui()) {
      // COUI 的面板一律是**不透明**的卡片色：`couiPanelSurface()` 本身是半透明叠色
      // （深色下就是「白色 10%」），必须合成到中性底上才不透明，否则深色下面板发脏。
      couiCardFill()
    } else if (isSrxLiquidGlassEnabled()) {
      LocalSrxColorScheme.current.surfaceContainerHigh.copy(alpha = alpha.coerceIn(0.3f, 0.9f))
    } else {
      themedSurfaceColor()
    }

@Composable
internal fun themedSurfaceColor(): Color =
    // 用 Miuix 官方卡片底色，不再把强调色按比例叠进表面色。参考 KernelSU 管理器的
    // 做法：卡片/弹窗就吃主题的 surface，强调色只出现在文字、图标与选中态上。
    // 之前这里 primary@12% 叠 surface，等于给每张卡片都染了一层主题色。
    LocalSrxColorScheme.current.surface

/**
 * 全项目统一的输入框（弹窗里的路径、模板名称、界面缩放等都用它）。
 *
 * 只靠底色区分，不加描边（轮廓留给官方「聚焦画主色边框」）。底色的画法有两层考虑：
 * 1) 不用官方默认的 `secondaryContainer`：浅色弹窗面板 #EFEFEF、默认底 #F0F0F0，只差 2–4 级灰度过；
 * 2) 也不能交给 `TextFieldDefaults.backgroundColor`：弹窗是玻璃面板，本身有一段亮度渐变 (#E1~#ED)，半透明底色会被库再压一档，实测 22%
 *    的墨色只画出了 7% 的效果（Δ14）， 正好落在面板的渐变区间里，看着还是"没有框"。 所以底色由外壳自己画（不透明感更强的墨色叠加），TextField 的背景与边框保持透明。
 *
 * 调用方传进来的 `modifier`（含 `weight` 等布局参数）落在**最外层 Box** 上；需要监听焦点的 调用方请用 `onFocusChanged` 参数，它会被直接挂到
 * TextField 上，不依赖「焦点事件冒泡到祖先」 这种隐式行为（路径映射弹窗靠它切换私有目录徽章与路径建议列表）。
 */
@Composable
private fun SrxFieldShell(
    modifier: Modifier,
    content: @Composable (TextFieldColors) -> Unit,
) {
  val scheme = LocalSrxColorScheme.current
  val dark = isSrxDarkTheme()
  val shape = RoundedCornerShape(TextFieldDefaults.CornerRadius)
  Box(
      modifier
          .clip(shape)
          .background(scheme.onSurface.copy(alpha = if (dark) 0.10f else 0.07f), shape)
  ) {
    content(
        TextFieldDefaults.textFieldColors(
            backgroundColor = Color.Transparent,
            labelColor = scheme.onSurfaceVariantSummary.copy(alpha = if (dark) 0.62f else 0.52f),
            borderColor = scheme.primary,
        )
    )
  }
}

@Composable
private fun SrxCouiTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    singleLine: Boolean = true,
    onFocusChanged: ((Boolean) -> Unit)? = null,
) {
  val dark = isSrxDarkTheme()
  val shape = CouiShape(SrxShapes.card, 3f)
  CouiTextField(
      modifier =
          modifier
              .fillMaxWidth()
              .clip(shape)
              .background(couiCardFill(), shape)
              .srxFieldFocus(onFocusChanged),
      value = value,
      onValueChange = onValueChange,
      minLines = 1,
      maxLines = if (singleLine) 1 else 4,
      dark = dark,
      colors = CouiTextFieldDefaults.colors(dark).copy(cursor = srxAccentColor()),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
      placeholder = label,
      leading = leadingIcon,
      trailing = trailingIcon,
  )
}

@Composable
internal fun SrxTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    insideMargin: DpSize = TextFieldDefaults.InsideMargin,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    singleLine: Boolean = true,
    onFocusChanged: ((Boolean) -> Unit)? = null,
) {
  if (isSrxThemeCoui()) {
    SrxCouiTextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        modifier = modifier,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        singleLine = singleLine,
        onFocusChanged = onFocusChanged,
    )
    return
  }
  val state = rememberSyncedTextFieldState(value, onValueChange)
  SrxFieldShell(modifier) { colors ->
    top.yukonga.miuix.kmp.basic.TextField(
        state = state,
        modifier = Modifier.fillMaxWidth().srxFieldFocus(onFocusChanged),
        insideMargin = insideMargin,
        colors = colors,
        label = label,
        useLabelAsPlaceholder = true,
        lineLimits =
            if (singleLine) TextFieldLineLimits.SingleLine else TextFieldLineLimits.Default,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
    )
  }
}

@Composable
internal fun SrxTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    insideMargin: DpSize = TextFieldDefaults.InsideMargin,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    singleLine: Boolean = true,
    onFocusChanged: ((Boolean) -> Unit)? = null,
) {
  if (isSrxThemeCoui()) {
    SrxCouiTextField(
        value = value.text,
        onValueChange = { onValueChange(TextFieldValue(it)) },
        label = label,
        modifier = modifier,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        singleLine = singleLine,
        onFocusChanged = onFocusChanged,
    )
    return
  }
  val state = rememberSyncedTextFieldState(value, onValueChange)
  SrxFieldShell(modifier) { colors ->
    top.yukonga.miuix.kmp.basic.TextField(
        state = state,
        modifier = Modifier.fillMaxWidth().srxFieldFocus(onFocusChanged),
        insideMargin = insideMargin,
        colors = colors,
        label = label,
        useLabelAsPlaceholder = true,
        lineLimits =
            if (singleLine) TextFieldLineLimits.SingleLine else TextFieldLineLimits.Default,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
    )
  }
}

/** 只在需要时才挂焦点监听，避免每个输入框都多一个 focus 节点。 */
private fun Modifier.srxFieldFocus(onFocusChanged: ((Boolean) -> Unit)?): Modifier =
    if (onFocusChanged == null) this
    else this.onFocusChanged { state -> onFocusChanged(state.isFocused) }

@Composable
internal fun capsuleContainerColor(): Color =
    if (isSrxDarkTheme()) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.07f)

@Composable
internal fun capsuleSelectedColor(): Color =
    if (isSrxDarkTheme()) Color.White.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.78f)

@Composable
internal fun Modifier.glassPanel(
    shape: Shape,
): Modifier {
  val dark = isSrxDarkTheme()
  val liquid = isSrxLiquidGlassEnabled()
  // COUI 有自己的材质语言（实色 + contour），叠一层 Miuix 液态玻璃会让同一个页面里
  // 「走 COUI Card 的卡片」和「走 glassPanel 的容器（应用列表、概览大卡）」出现两种底色：
  // 一个平涂 cardBackground，一个被模糊/折射染成渐变色，深色模式下对比尤其明显。
  // 所以 COUI 下这里直接平涂 COUI 卡片色，玻璃只留给 Miuix 主题。
  if (isSrxThemeCoui()) {
    return this.background(couiCardFill(), shape)
  }
  val backdrop = LocalSrxBackdrop.current
  val hasBackdrop = backdrop != null
  // 卡片底取官方 Card 的默认色 surfaceContainer：它带一档中性化后的取色相，与官方示例一致；
  // 直接用 surface（纯白）会把动态取色的那层染色丢掉，再用半透明叠 alpha 又会让卡片"被染色"。
  val surface = LocalSrxColorScheme.current.surfaceContainer
  // 卡片不画投影：官方示例的 Card 是纯平（squircle 底 + 玻璃材质），没有 elevation；
  // 之前用的 dropShadow(shape, Shadow) 在当前 Compose 版本会按矩形边界铺阴影，
  // 圆角卡片背后就多出一块直角灰色底——这正是反复出现的「灰色直角背景」。
  return this.then(
      if (hasBackdrop) {
        Modifier.clip(shape)
            .drawBackdrop(
                backdrop = requireNotNull(backdrop),
                shape = { shape },
                effects = {
                  if (liquid) vibrancy()
                  blur(32.dp.toPx(), 32.dp.toPx())
                  if (liquid) {
                    lens(
                        refractionHeight = 15.dp.toPx(),
                        refractionAmount = 16.dp.toPx(),
                        depthEffect = true,
                        chromaticAberration = 0.24f,
                    )
                  }
                },
                onDrawSurface = {
                  // 只画底色：官方玻璃面板默认不带顶部柔光/白色描边，之前叠的 sheen+rim
                  // 在深色下会把整块卡片提亮成灰白（用户反馈"卡片泛白"）。
                  drawGlassShape(shape, surface)
                },
                onDrawFront = {},
            )
      } else {
        Modifier.background(surface, shape)
      },
  )
}

/**
 * 按形状填充（而不是 drawRect）。
 *
 * 玻璃材质的 `onDrawSurface`/`onDrawFront` 跑在 drawBackdrop 自己的绘制层里，外层的 `clip(shape)` 不保证作用到这里；直接
 * `drawRect` 会在圆角卡片背后留下一块**直角矩形** （浅色下就是用户看到的那圈灰色直角底）。这里按 shape 的 outline 填充，圆角/圆形都裁得干净。
 */
internal fun DrawScope.drawGlassShape(shape: Shape, color: Color, alpha: Float = 1f) {
  drawGlassShape(shape, SolidColor(color), alpha)
}

internal fun DrawScope.drawGlassShape(shape: Shape, brush: Brush, alpha: Float = 1f) {
  when (val outline = shape.createOutline(size, layoutDirection, this)) {
    is Outline.Rectangle -> {
      val r = outline.rect
      drawRect(
          brush = brush,
          topLeft = Offset(r.left, r.top),
          size = Size(r.width, r.height),
          alpha = alpha,
      )
    }
    is Outline.Rounded -> {
      val r = outline.roundRect
      drawRoundRect(
          brush = brush,
          topLeft = Offset(r.left, r.top),
          size = Size(r.width, r.height),
          cornerRadius = CornerRadius(r.topLeftCornerRadius.x, r.topLeftCornerRadius.y),
          alpha = alpha,
      )
    }
    is Outline.Generic -> drawPath(outline.path, brush, alpha = alpha)
  }
}

/**
 * 设置分组：COUI 下用官方 Card + CardListGroup（分隔线、首尾圆角、按压高光都由分组负责）， Miuix 下仍是 GlassCard + 顺序排列。调用方用 `item {
 * }` 描述每一行。
 *
 * COUI 官方指南规则 3 明确要求走这套分组结构；直接往 Card 里塞 Column 会让分隔线与 圆角位置失效。
 */
internal interface SrxGroupScope {
  fun item(key: Any? = null, showDivider: Boolean = true, content: @Composable () -> Unit)
}

private class SrxGroupCollector : SrxGroupScope {
  // apply 在组合期同步执行，仅收集 lambda，不渲染。

  val rows = mutableListOf<Triple<Any?, Boolean, @Composable () -> Unit>>()

  override fun item(key: Any?, showDivider: Boolean, content: @Composable () -> Unit) {
    rows += Triple(key, showDivider, content)
  }
}

@Composable
internal fun SettingGroup(
    modifier: Modifier = Modifier,
    insideMargin: PaddingValues = PaddingValues(0.dp),
    content: @Composable SrxGroupScope.() -> Unit,
) {
  val collector = SrxGroupCollector().apply { content() }
  if (isSrxThemeCoui()) {
    // COUI 分组沿用项目页面已有的 16dp 外边距，不额外叠加官方 Group 的自带边距；
    // 卡片底色、平滑圆角与分隔线仍由 COUI 语义 token / Divider 提供。
    val shape = CouiShape(SrxShapes.card, 3f)
    androidx.compose.runtime.key(collector.rows.size) {
      Column(
          modifier =
              modifier
                  .fillMaxWidth()
                  .clip(shape)
                  .background(couiCardFill(), shape)
                  .couiPanelEdge(SrxShapes.card)
                  .padding(insideMargin)
      ) {
        collector.rows.forEachIndexed { index, row ->
          val (key, showDivider, content) = row
          androidx.compose.runtime.key(key ?: index) { content() }
          if (showDivider && index != collector.rows.lastIndex) {
            CouiDivider(startIndent = 16.dp, endIndent = 16.dp)
          }
        }
      }
    }
  } else {
    GlassCard(modifier = modifier, insideMargin = insideMargin) {
      Column(Modifier.fillMaxWidth()) { collector.rows.forEach { row -> row.third() } }
    }
  }
}

@Composable
internal fun GlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = SrxShapes.card,
    insideMargin: PaddingValues = PaddingValues(0.dp),
    shadowAlpha: Float = 0.1f,
    /**
     * 是否撑满可用宽度。COUI 分支是自绘 Column，默认铺满（页面级容器都靠它）； 内容本身很窄的控件（例如应用页的用户切换按钮）要传 false，否则右侧会留一大片空白。 Miuix
     * 分支用官方 `Card`，它自己按内容取宽，这里不需要额外干预。
     */
    fillWidth: Boolean = true,
    content: @Composable () -> Unit,
) {
  if (isSrxThemeCoui()) {
    // COUI 分支使用 COUI Shape / card 语义色，并以轮廓高光表达层次；不在共享卡片上叠
    // Miuix 的液态玻璃，避免与 COUI 自身的平涂材质和深色容器色不一致。
    // 弹窗面板本身就是卡片色，里面的分组卡片再压暗或提亮一档，保持弹窗内外的层次。
    val insideDialog = LocalSrxInsideDialog.current
    val couiFill =
        if (!insideDialog) couiCardFill()
        else if (isSrxDarkTheme()) lerp(couiCardFill(), Color.White, 0.07f)
        // 浅色下弹窗面板是纯白，卡片只压 2% 几乎看不见（用户反馈"卡片颜色不对"），
        // 5% 才和弹窗里其它灰卡（允许路径/路径映射）同一档。
        else lerp(couiCardFill(), Color.Black, 0.05f)
    Column(
        modifier =
            modifier
                .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                // 和 Miuix Card、官方 Group 一样裁剪内容：否则卡片内行的矩形按压蒙层
                // 会在圆角处露出直角灰块。
                .clip(RoundedCornerShape(cornerRadius))
                .background(couiFill, RoundedCornerShape(cornerRadius))
                .then(
                    if (shadowAlpha > 0f) Modifier.couiPanelEdge(cornerRadius = cornerRadius)
                    else Modifier
                )
                .padding(insideMargin)
    ) {
      content()
    }
    return
  }
  // 与官方示例一致：卡片就是官方 Card（squircle 底 + surfaceContainer），不采样背景、
  // 没有玻璃材质、没有 elevation。之前每张卡片都叠一层 blur/lens 的 RenderEffect，
  // 页面里十几张卡就是十几条采样链，滑动与转场都被拖慢。
  Card(
      // 行数/内容变化时卡片撑开或收起（现在是纯色卡片，尺寸动画没有额外渲染成本）。
      modifier =
          modifier.animateContentSize(
              animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing)
          ),
      cornerRadius = cornerRadius,
      insideMargin = insideMargin,
      colors = CardDefaults.defaultColors(color = LocalSrxColorScheme.current.surfaceContainer),
  ) {
    content()
  }
}

/** 标记当前内容位于弹窗面板内：面板与卡片的层次要按这个标记区分。 */
internal val LocalSrxInsideDialog = androidx.compose.runtime.compositionLocalOf { false }

/** 弹窗/菜单统一的高一档表面：深色取 surfaceContainerHigh，浅色保持 surface。 */
@Composable
internal fun srxElevatedSurfaceColor(): Color {
  val colors = LocalSrxColorScheme.current
  return if (isSrxDarkTheme()) colors.surfaceContainerHigh else colors.surface
}

/** 弹窗底部操作按钮的语义角色；由两套主题各自映射到官方按钮样式。 */
internal enum class SrxDialogButtonRole {
  Secondary,
  Primary,
  Danger,
}

internal data class SrxDialogButton(
    val text: String,
    val onClick: () -> Unit,
    val role: SrxDialogButtonRole = SrxDialogButtonRole.Secondary,
    val enabled: Boolean = true,
)

@Composable
private fun SrxDialogActionButtons(
    actions: List<SrxDialogButton>,
    modifier: Modifier = Modifier,
) {
  if (actions.isEmpty()) return
  if (actions.size == 1) {
    val action = actions.single()
    GlassTextButton(
        text = action.text,
        onClick = action.onClick,
        modifier = modifier.fillMaxWidth(),
        primary = action.role == SrxDialogButtonRole.Primary,
        danger = action.role == SrxDialogButtonRole.Danger,
        enabled = action.enabled,
    )
    return
  }
  if (actions.size == 2) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      actions.forEach { action ->
        GlassTextButton(
            text = action.text,
            onClick = action.onClick,
            modifier = Modifier.weight(1f),
            primary = action.role == SrxDialogButtonRole.Primary,
            danger = action.role == SrxDialogButtonRole.Danger,
            enabled = action.enabled,
        )
      }
    }
    return
  }
  Column(
      modifier = modifier.fillMaxWidth(),
      verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    actions.forEach { action ->
      GlassTextButton(
          text = action.text,
          onClick = action.onClick,
          modifier = Modifier.fillMaxWidth(),
          primary = action.role == SrxDialogButtonRole.Primary,
          danger = action.role == SrxDialogButtonRole.Danger,
          enabled = action.enabled,
      )
    }
  }
}

@Composable
internal fun CenteredDialog(
    show: Boolean,
    title: String? = null,
    summary: String? = null,
    modifier: Modifier = Modifier,
    maxWidth: Dp = 640.dp,
    outsideMargin: DpSize = DpSize(16.dp, 16.dp),
    insideMargin: DpSize = DpSize(24.dp, 20.dp),
    onDismiss: () -> Unit,
    actions: List<SrxDialogButton> = emptyList(),
    content: (@Composable () -> Unit)? = null,
) {
  val backdrop = LocalSrxOverlayBackdrop.current ?: LocalSrxBackdrop.current
  val dialogContent: @Composable () -> Unit = {
    CompositionLocalProvider(
        LocalSrxBackdrop provides backdrop,
        LocalSrxInsideDialog provides true,
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(16.dp)) { content?.invoke() }
    }
  }
  if (isSrxThemeCoui()) {
    val dark = isSrxDarkTheme()
    val windowBackdrop = if (LocalCouiBlurEnabled.current) rememberCouiWindowBackdrop() else null
    val destructive = CouiDialogDefaults.colors(dark).destructive
    val effectiveActions =
        if (actions.isEmpty()) listOf(SrxDialogButton("关闭", onDismiss, SrxDialogButtonRole.Primary))
        else actions
    val couiActions =
        effectiveActions.map { action ->
          val dangerColors =
              if (action.role == SrxDialogButtonRole.Danger) {
                CouiButtonDefaults.secondaryColors(dark)
                    .copy(
                        content = destructive,
                        disabledContent = destructive.copy(alpha = 0.38f),
                    )
              } else {
                null
              }
          CouiDialogAction(
              text = action.text,
              onClick = action.onClick,
              enabled = action.enabled,
              style =
                  if (action.role == SrxDialogButtonRole.Primary) CouiButtonStyle.Primary
                  else CouiButtonStyle.Secondary,
              colors = dangerColors,
          )
        }
    val actionRows =
        if (couiActions.size <= 2) listOf(couiActions) else couiActions.map { listOf(it) }
    val couiTitle = title?.takeIf { it.isNotBlank() }
    val couiMessage = summary?.takeIf { it.isNotBlank() }
    // COUI 的 Dialog 把 message 与 content 放进同一个滚动区，标题和操作栏保持固定；
    // content 不能再自带纵向滚动，只需要按官方留白补齐边距：
    // - 标题与正文已有各自的上下留白，内容区只补两者下方缺少的那一段；
    // - 无标题无正文时（纯内容弹窗）按标题位留 24dp，避免内容贴住弹窗上缘；
    // - 内容底部留 14dp，加上操作栏自带的 4dp 顶部间距即 InputDialog 同款 18dp。
    val contentTopPadding =
        when {
          couiTitle != null && couiMessage != null -> 0.dp
          couiTitle != null || couiMessage != null -> 10.dp
          else -> 24.dp
        }
    CouiDialog(
        modifier = modifier,
        visible = show,
        onDismissRequest = onDismiss,
        title = couiTitle,
        message = couiMessage,
        actionRows = actionRows,
        // COUI Dialog 官方默认 Bottom；Miuix GlassDialog 在手机端也自动贴底，两套主题保持一致。
        placement = CouiDialogPlacement.Bottom,
        backdrop = windowBackdrop,
        material = if (windowBackdrop != null) CouiDialogDefaults.material(dark) else null,
    ) {
      content?.let { body ->
        CompositionLocalProvider(
            LocalSrxBackdrop provides backdrop,
            LocalSrxInsideDialog provides true,
        ) {
          Column(
              modifier =
                  Modifier.fillMaxWidth()
                      .padding(
                          start = insideMargin.width.coerceAtLeast(0.dp),
                          end = insideMargin.width.coerceAtLeast(0.dp),
                          top = contentTopPadding,
                          bottom = 14.dp,
                      ),
              verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            body()
          }
        }
      }
    }
    return
  }
  // Miuix 主题：官方 GlassDialog（miuix-glass）。布局、进出场、遮罩、玻璃材质与
  // 尺寸档位全部由库提供；backdrop 为 null（关闭模糊 / 设备不支持 RuntimeShader）时
  // 库自动用 containerColor 画不透明表面。
  // 注意：不能用 if (show) 包住调用——离场动画期间组合必须保留，由库按 show 自行收尾。
  GlassDialog(
      show = show,
      onDismissRequest = onDismiss,
      backdrop = backdrop,
      modifier = modifier,
      title = title,
      titleColor = LocalSrxColorScheme.current.onSurface,
      summary = summary,
      summaryColor = LocalSrxColorScheme.current.onSurfaceVariantSummary,
      cornerRadius = SrxShapes.card,
      maxWidth = maxWidth,
      outsideMargin = outsideMargin,
      insideMargin = insideMargin,
      containerColor = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.background,
  ) {
    dialogContent()
    // GlassDialog 只在标题/说明与内容槽之间留 16dp；正文和操作按钮都在内容槽里时，
    // 两者之间不会再自动留白，内容会直接贴住按钮。这里按官方默认档在同一槽内补 16dp。
    if (content != null && actions.isNotEmpty()) Spacer(Modifier.height(16.dp))
    SrxDialogActionButtons(actions)
  }
}

/** 标记当前位于 GlassTopAppBar 内：顶栏按钮要继承玻璃材质（库里的 context 是 internal）。 */
internal val LocalSrxGlassTopBar = androidx.compose.runtime.compositionLocalOf { false }

@Composable
internal fun RoundIconAction(
    icon: SrxIcon,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    enabled: Boolean = true,
    /** 页内按钮的触控尺寸；玻璃顶栏内忽略（由 `GlassTopAppBar.buttonSize` 统一）。 */
    size: Dp = RoundActionSize,
    iconSize: Dp = RoundActionIconSize,
    /**
     * 只要图标、不要底色。
     *
     * 只在页内位置（关于页返回、弹窗标题栏关闭）保证成立；玻璃顶栏里的按钮底色由 `GlassTopAppBar` 按折叠进度统一控制（未滚动时无底色，折叠后出玻璃圆），
     * 这是官方行为，调用方无法也不应该逐页覆盖。
     */
    plain: Boolean = false,
) {
  val scheme = LocalSrxColorScheme.current
  val tint =
      if (enabled) {
        if (danger) scheme.error else scheme.primary
      } else {
        scheme.disabledOnSurface
      }
  // 官方写法分两种，二者都不自绘圆底：
  // 1) 玻璃顶栏内 —— GlassIconButton + inheritTopBarMaterial，尺寸/填充/描边/投影由
  //    GlassTopAppBar 的 buttonSize / buttonFill / buttonStroke / buttonShadow 统一下发；
  //    之前在外面再铺一层实心圆，等于把官方材质盖掉一层，浅色页面上还会出现"双圈"。
  // 2) 页内位置（行内删除 X、弹窗标题栏关闭、关于页返回）—— 官方 IconButton。
  if (isSrxThemeCoui()) {
    CouiRoundIconAction(
        icon = icon,
        contentDescription = contentDescription,
        onClick = onClick,
        modifier = modifier,
        danger = danger,
        enabled = enabled,
        plain = plain,
        // COUI 顶栏官方为 40dp 圆钮 + 24dp 图标；行内显式传入的紧凑档位保留，
        // 只把低于 18dp 的行内图标抬到 18dp，避免同一页里大小混杂。
        buttonSize = if (size == RoundActionSize) 40.dp else size,
        glyphSize = if (iconSize == RoundActionIconSize) 24.dp else iconSize.coerceAtLeast(18.dp),
    )
    return
  }
  if (LocalSrxGlassTopBar.current) {
    // 官方 GlassIconButton 没有 enabled 参数：禁用态用无障碍 semantics + 半透明表面表达，
    // 并在回调里拦住点击——否则"删除配置"这类按钮在禁用时仍会打开确认弹窗。
    top.yukonga.miuix.kmp.glass.GlassIconButton(
        onClick = { if (enabled) onClick() },
        modifier = modifier.semantics { if (!enabled) disabled() },
        inheritTopBarMaterial = true,
        surfaceAlpha = if (enabled) 1f else 0.45f,
    ) {
      SrxThemeIcon(
          icon = icon,
          contentDescription = contentDescription,
          tint = tint,
          modifier = Modifier.size(iconSize),
      )
    }
    return
  }
  // 页内动作（行内删除 X、弹窗标题栏关闭、关于页返回）：官方 IconButton，底色、圆角、
  // 按压缩放交给库；plain 只保留图标本身。
  top.yukonga.miuix.kmp.basic.IconButton(
      onClick = onClick,
      modifier = modifier.semantics { if (!enabled) disabled() },
      enabled = enabled,
      backgroundColor = if (plain) Color.Transparent else tint.copy(alpha = 0.10f),
      cornerRadius = size / 2,
      minWidth = size,
      minHeight = size,
  ) {
    SrxThemeIcon(
        icon = icon,
        contentDescription = contentDescription,
        tint = tint,
        modifier = Modifier.size(iconSize),
    )
  }
}

/**
 * 输入框/搜索框内的小尺寸强调色开关（32dp）。
 *
 * 这些位置不该用顶栏的玻璃材质：它们贴在输入框里、背景是输入框自己的底色，套玻璃会显得 比输入框还"重"。统一成「强调色淡底 + 强调色图标」的轻量形态。
 */
@Composable
internal fun SrxInlineToggleIcon(
    icon: SrxIcon,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
  val accent = srxAccentColor()
  if (isSrxThemeCoui()) {
    val dark = isSrxDarkTheme()
    CouiButton(
        modifier = modifier.size(32.dp),
        onClick = onClick,
        style = CouiButtonStyle.Secondary,
        colors =
            CouiButtonDefaults.secondaryColors(dark)
                .copy(
                    surface = accent.copy(alpha = if (active) 0.2f else 0.1f),
                    content = accent,
                    disabledSurface = accent.copy(alpha = 0.08f),
                    disabledContent = accent.copy(alpha = 0.38f),
                ),
        contentPadding = PaddingValues(0.dp),
    ) {
      SrxThemeIcon(
          icon = icon,
          contentDescription = contentDescription,
          tint = accent,
          modifier = Modifier.size(18.dp),
      )
    }
    return
  }
  top.yukonga.miuix.kmp.basic.IconButton(
      onClick = onClick,
      modifier = modifier,
      minWidth = 32.dp,
      minHeight = 32.dp,
      cornerRadius = 16.dp,
      backgroundColor = accent.copy(alpha = if (active) 0.2f else 0.1f),
  ) {
    SrxThemeIcon(
        icon = icon,
        contentDescription = contentDescription,
        tint = accent,
        modifier = Modifier.size(18.dp),
    )
  }
}

/** 便捷取当前色板，避免每处都写 LocalSrxColorScheme.current。 */
private val srxColorScheme: top.yukonga.miuix.kmp.theme.Colors
  @Composable get() = LocalSrxColorScheme.current

@Composable
internal fun GlassTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
  if (!isSrxThemeCoui()) {
    // Miuix：官方弹窗动作按钮，普通/主操作/危险三种角色、填充色、按压缩放与 16dp 圆角都由库给定。
    // 高度仍按 48dp（库默认 50dp），与页面里其它 48dp 控件对齐；宽度由外层 weight/fillMaxWidth 决定。
    GlassDialogButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        role =
            when {
              danger -> GlassDialogButtonRole.Destructive
              primary -> GlassDialogButtonRole.Primary
              else -> GlassDialogButtonRole.Normal
            },
        minHeight = 48.dp,
    ) {
      Text(
          text = text,
          style = top.yukonga.miuix.kmp.theme.MiuixTheme.textStyles.button,
          maxLines = 1,
      )
    }
    return
  }
  val buttonColors =
      if (danger) {
        val error = srxColorScheme.error
        CouiButtonDefaults.secondaryColors()
            .copy(
                content = error,
                disabledContent = error.copy(alpha = 0.38f),
            )
      } else {
        null
      }
  CouiButton(
      modifier = modifier.height(48.dp),
      onClick = onClick,
      enabled = enabled,
      style =
          when {
            danger -> CouiButtonStyle.Secondary
            primary -> CouiButtonStyle.Primary
            else -> CouiButtonStyle.Secondary
          },
      colors =
          buttonColors
              ?: if (primary) CouiButtonDefaults.primaryColors()
              else CouiButtonDefaults.secondaryColors(),
  ) {
    com.itos.coui.text.Text(text = text, kind = CouiTextKind.Button)
  }
}

/** 每页单独创建的 backdrop：先铺页面底色再录内容，模糊层只采到"页面底色 + 内容"， 不会把渐变/网格重复叠进去。关闭模糊时返回 null，各栏走不透明回落。 */
@Composable
internal fun rememberBlurBackdrop(): LayerBackdrop? =
    rememberBlurBackdrop(LocalSrxBlurEnabled.current)

@Composable
internal fun rememberBlurBackdrop(enableBlur: Boolean): LayerBackdrop? {
  if (!enableBlur || !isRuntimeShaderSupported()) return null
  // 背景已改为纯色，backdrop 录制同样只铺纯色：否则模糊层会采到渐变，出现色带。
  val background = srxPageBackgroundColor()
  return rememberLayerBackdrop(backgroundColor = background)
}

/**
 * OS4 顶栏：直接复用 Miuix `GlassTopAppBar`（含官方渐进模糊）。
 *
 * 关闭「模糊效果」时**不换组件、不换布局**，只把 `backdrop` 置空：官方的语义就是 「没有可采样的背景 → 不画模糊，只保留 bandBrush 的栏底色」，所以栏的高度、标题折叠、
 * 按钮材质都不变（此前这里是退回普通 `TopAppBar` + 透明底，观感与官方相反）。
 */
@Composable
private fun SrxGlassTopBar(
    title: String,
    subtitle: String,
    scrollBehavior: ScrollBehavior,
    backdrop: LayerBackdrop?,
    onBack: (() -> Unit)?,
    actions: @Composable RowScope.() -> Unit,
    bottomContent: @Composable () -> Unit,
) {
  // 动作按钮之间留 8dp：两个玻璃圆贴在一起时，圆角会互相顶住、看着像一整块。
  val spacedActions: @Composable RowScope.() -> Unit = {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
  }
  val navigationIcon: @Composable () -> Unit = {
    if (onBack != null) {
      RoundIconAction(SrxIcon.BackChevron, "返回", onBack, plain = true)
    }
  }
  val progressive = isSrxTopBarProgressiveBlur()
  androidx.compose.runtime.CompositionLocalProvider(LocalSrxGlassTopBar provides true) {
    // 用 backdrop 实例做 key：页面每次重新进入都会创建一个新的 LayerBackdrop，
    // 顶栏内部的渐进模糊层如果沿用旧引用，收缩态下就会采样到空纹理（表现为"模糊没了"）。
    // key 变化会重建整条顶栏及其内部图层，保证采样源和当前页面一致。
    androidx.compose.runtime.key(backdrop) {
      GlassTopAppBar(
          title = title,
          subtitle = subtitle,
          // null 表示关闭了模糊（或设备不支持）：库会跳过模糊层，只画 band 底色。
          backdrop = backdrop,
          // 顶栏样式（设置里可切「模糊 / 渐进模糊」）直接对应官方的同名校验开关。
          progressiveBlur = progressive,
          // band 与官方示例一致：始终用 GlassTopAppBarDefaults.bandBrush(surface)。
          // 无 backdrop 时它就是顶栏唯一的背景，不能再传全透明。
          bandBrush =
              top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults.bandBrush(
                  top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.surface
              ),
          scrollBehavior = scrollBehavior,
          navigationIcon = navigationIcon,
          actions = spacedActions,
          bottomContent = bottomContent,
      )
    }
  }
}

/**
 * 每页单独创建 backdrop，Scaffold 顶栏采样全屏内容层；progressiveTextureBlur 随滚动进度渐入， TopAppBar 通过 scrollBehavior
 * 折叠标题。内容层与顶栏处于同一坐标系，不会把顶栏自身纳入采样。
 */
@Composable
internal fun SrxProgressivePage(
    title: String,
    subtitle: String = "",
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    bottomContent: @Composable () -> Unit = {},
    scrollBehavior: ScrollBehavior = MiuixScrollBehavior(),
    content: @Composable (Modifier, PaddingValues, Modifier) -> Unit,
) {
  val coui = isSrxThemeCoui()
  val miuixBackdrop = if (coui) null else rememberBlurBackdrop()
  val couiBackdrop = if (coui) rememberCouiPageBackdrop() else null
  val state = scrollBehavior.state
  val onOffsetChanged: (Float) -> Unit = remember(state) { { state.overscrollOffset = it } }

  Scaffold(
      modifier = Modifier.fillMaxSize(),
      containerColor = Color.Transparent,
      // 顶部 inset 由 TopAppBar 处理；底部由外层底栏或调用方传入的 bottomPadding 处理，
      // 这里只保留水平 inset，避免嵌套 Scaffold 重复加顶部/底部留白。
      contentWindowInsets =
          WindowInsets.systemBars
              .add(WindowInsets.displayCutout)
              .only(WindowInsetsSides.Horizontal),
      topBar = {
        if (coui) {
          CouiPageTopBar(
              title = title,
              subtitle = subtitle,
              onBack = onBack,
              actions = actions,
              bottomContent = bottomContent,
              backdrop = couiBackdrop,
          )
        } else {
          SrxGlassTopBar(
              title = title,
              subtitle = subtitle,
              scrollBehavior = scrollBehavior,
              backdrop = miuixBackdrop,
              onBack = onBack,
              actions = actions,
              bottomContent = bottomContent,
          )
        }
      },
  ) { innerPadding ->
    val pageModifier =
        Modifier.fillMaxSize()
            .then(
                when {
                  couiBackdrop != null -> Modifier.couiBackdrop(couiBackdrop)
                  miuixBackdrop != null -> Modifier.layerBackdrop(miuixBackdrop)
                  else -> Modifier
                }
            )
            .appMeshBackground()
    // Miuix 把这两个 modifier 挂在真正产生滚动的节点上，且顺序不能颠倒。
    // COUI 顶栏是固定高度，不参与 Miuix 的折叠滚动；若仍挂 MiuixScrollBehavior，
    // 缺少顶栏设置 heightOffsetLimit 时会无限吞掉向上滚动，列表无法下滑。
    val scrollModifiers =
        if (coui) {
          Modifier
        } else {
          Modifier.overScrollVertical(onOffsetChanged = onOffsetChanged)
              .nestedScroll(scrollBehavior.nestedScrollConnection)
        }
    content(pageModifier, innerPadding, scrollModifiers)
  }
}

/**
 * LazyColumn 的纵向回弹由当前主题各自接管，每个列表独立创建，不能跨节点共享。 Miuix 走 overScrollVertical（列表传 null 关闭 Compose
 * 回弹），COUI 走官方回弹效果。
 */
@Composable
internal fun rememberSrxLazyListOverscrollEffect(): OverscrollEffect? =
    if (isSrxThemeCoui()) rememberCouiOverscrollEffect() else null

@Composable
internal fun SrxProgressiveListPage(
    title: String,
    subtitle: String = "",
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    bottomContent: @Composable () -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    bottomPadding: Dp = 0.dp,
    // Eta：Miuix 页面左右留白 12dp、COUI 16dp，这也是两套风格一眼可辨的地方。
    horizontalPadding: Dp = if (isSrxThemeCoui()) 16.dp else 12.dp,
    topSpacing: Dp = 12.dp,
    bottomSpacing: Dp = 28.dp,
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(SrxRowMetrics.groupSpacing()),
    content: LazyListScope.() -> Unit,
) {
  val scrollBehavior: ScrollBehavior = MiuixScrollBehavior()
  // 列表带着旧位置回来时（跨主题切换、重新进入二级页），把顶栏直接放到收缩态：
  // 否则标题会展开盖在内容上，渐进模糊带也停在 0 透明度。
  LaunchedEffect(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) {
    if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
      scrollBehavior.state.heightOffset = -10_000f
    }
  }
  SrxProgressivePage(
      title = title,
      subtitle = subtitle,
      onBack = onBack,
      actions = actions,
      bottomContent = bottomContent,
      scrollBehavior = scrollBehavior,
  ) { pageModifier, innerPadding, scrollModifiers ->
    val layoutDirection = LocalLayoutDirection.current
    val overscrollEffect = rememberSrxLazyListOverscrollEffect()
    LazyColumn(
        state = listState,
        modifier = pageModifier.then(scrollModifiers),
        contentPadding =
            PaddingValues(
                top = innerPadding.calculateTopPadding() + topSpacing,
                bottom = bottomPadding + bottomSpacing,
                start = horizontalPadding + innerPadding.calculateLeftPadding(layoutDirection),
                end = horizontalPadding + innerPadding.calculateRightPadding(layoutDirection),
            ),
        verticalArrangement = verticalArrangement,
        overscrollEffect = overscrollEffect,
        content = content,
    )
  }
}

@Composable
internal fun SectionTitle(text: String) {
  if (isSrxThemeCoui()) {
    com.itos.coui.text.Text(
        modifier = Modifier.padding(start = 6.dp, bottom = 8.dp),
        text = text,
        kind = CouiTextKind.GroupTitle,
        color = LocalSrxColorScheme.current.onSurfaceVariantSummary,
    )
    return
  }
  SmallTitle(
      text = text,
      modifier = Modifier.padding(start = 6.dp, bottom = 8.dp),
      insideMargin = PaddingValues(0.dp),
  )
}

@Composable
internal fun EmptyText(text: String) {
  if (isSrxThemeCoui()) {
    // 空态属于正文/摘要层级，不应落到无字号默认值的 16sp ItemTitle。
    com.itos.coui.text.Text(
        modifier = Modifier.fillMaxWidth().padding(28.dp),
        text = text,
        kind = CouiTextKind.ItemSummary,
        color = LocalSrxColorScheme.current.onSurfaceVariantSummary,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
    return
  }
  Box(
      modifier = Modifier.fillMaxWidth().padding(28.dp),
      contentAlignment = Alignment.Center,
  ) {
    Text(text, color = LocalSrxColorScheme.current.onSurfaceVariantSummary)
  }
}

@Composable
internal fun busyScrimColor(): Color =
    // 与 CenteredDialog 的遮罩保持一致：浅色 0.3、深色 0.5 的黑色。
    // 之前浅色用 0xFFEAF0FA 的 66%，盖在页面上是一层"朦胧白"，与其它弹窗完全不同。
    Color.Black.copy(alpha = if (isSrxDarkTheme()) 0.5f else 0.3f)

/**
 * 进度条上的"波浪带"：与进度值无关地持续横向流动，因此即使进度停住也能看出"还在跑"。 单独叠在 LinearProgressIndicator 之上，不改动它本身的 determinate
 * 表现。
 */
@Composable
internal fun WaveSheen(modifier: Modifier, color: Color) {
  val transition = rememberInfiniteTransition(label = "waveSheen")
  val phase by
      transition.animateFloat(
          initialValue = 0f,
          targetValue = 1f,
          animationSpec = infiniteRepeatable(tween(1300, easing = LinearEasing)),
          label = "wavePhase",
      )
  Canvas(modifier) {
    // 正弦波：一条沿 x 轴前进的波峰波谷曲线，覆盖在进度条上（并非竖直渐变条）。
    val waveLength = size.width / 2.2f
    val amplitude = size.height * 0.42f
    val centerY = size.height / 2f
    val steps = 72
    val path = Path()
    for (i in 0..steps) {
      val x = size.width * i / steps
      val y = centerY + amplitude * sin((x / waveLength + phase) * 2f * PI.toFloat())
      if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(
        path = path,
        color = color.copy(alpha = 0.85f),
        style = Stroke(width = size.height * 0.9f, cap = StrokeCap.Round),
    )
  }
}

/** 环上叠一段持续旋转的弧，用于表达"仍在进行"，与 determinate 圆环共存。 */
@Composable
internal fun RingSweep(modifier: Modifier, color: Color, strokeWidth: Dp = 4.dp) {
  val transition = rememberInfiniteTransition(label = "ringSweep")
  val angle by
      transition.animateFloat(
          initialValue = 0f,
          targetValue = 360f,
          animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
          label = "ringAngle",
      )
  Canvas(modifier) {
    // 弧要完全落在圆环上：按 1/2 线宽内缩，避免出现"另一圈大小不一致的弧贴在旁边"。
    val inset = strokeWidth.toPx() / 2f
    rotate(angle) {
      drawArc(
          color = color.copy(alpha = 0.9f),
          startAngle = 0f,
          sweepAngle = 70f,
          useCenter = false,
          topLeft = Offset(inset, inset),
          size = Size(size.width - inset * 2f, size.height - inset * 2f),
          style = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round),
      )
    }
  }
}

@Composable
internal fun BusyOverlay(message: String, progress: Float? = null) {
  val shape = RoundedCornerShape(SrxShapes.card)
  val rawProgress = progress?.coerceIn(0f, 1f)
  // 进度值做补间：底层上报是跳跃的，直接画会"一格一格"跳；这里平滑过渡，环与条一起动。
  val animatedProgress by
      animateFloatAsState(
          targetValue = rawProgress ?: 0f,
          animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
          label = "busyProgress",
      )
  val safeProgress = rawProgress?.let { animatedProgress }
  Column(
      modifier =
          Modifier.widthIn(min = 220.dp, max = 320.dp)
              // 不用 dropShadow：当前 Compose 版本会按矩形边界铺阴影，圆角面板后面会露出直角。
              .clip(shape)
              .background(LocalSrxColorScheme.current.surface, shape)
              .padding(horizontal = 24.dp, vertical = 22.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(SrxRowMetrics.groupSpacing()),
  ) {
    if (safeProgress == null) {
      InfiniteProgressIndicator(modifier = Modifier.size(34.dp), size = 34.dp)
    } else {
      // 自绘：轨道、进度弧、旋转高光片段画在同一个 Canvas、同一半径与线宽上，
      // 不会出现"另一圈大小不一致的弧贴着转"。
      SrxProgressRing(progress = safeProgress, size = 44.dp, strokeWidth = 4.dp)
    }
    Text(
        text = message,
        color = LocalSrxColorScheme.current.onSurface,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
    )
    if (safeProgress != null) {
      // 水波：填充区内部是一条持续流动的正弦水面，进度停住时波浪仍在走。
      // 高度给到 20dp：振幅 = (高 - 线宽)/2，8dp 时只有 2.5dp，波峰几乎看不见。
      SrxWaveProgressBar(
          progress = safeProgress,
          modifier = Modifier.fillMaxWidth().height(20.dp),
      )
    }
  }
}

/** 自绘圆形进度：轨道、进度弧与旋转高光片在**同一个 Canvas、同一半径、同一线宽**上绘制， 因此不会出现旧实现里"另一圈大小不一致的弧贴着圆环转"的错位。 */
@Composable
internal fun SrxProgressRing(progress: Float, size: Dp, strokeWidth: Dp) {
  val accent = srxAccentColor()
  val track = LocalSrxColorScheme.current.onSurface.copy(alpha = 0.12f)
  val shown by
      animateFloatAsState(
          targetValue = progress.coerceIn(0f, 1f),
          animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
          label = "ringProgress",
      )
  Box(Modifier.size(size), contentAlignment = Alignment.Center) {
    Canvas(Modifier.fillMaxSize()) {
      val stroke = strokeWidth.toPx()
      val inset = stroke / 2f
      val ringSize = Size(this.size.width - stroke, this.size.height - stroke)
      drawArc(
          color = track,
          startAngle = 0f,
          sweepAngle = 360f,
          useCenter = false,
          topLeft = Offset(inset, inset),
          size = ringSize,
          style = Stroke(width = stroke),
      )
      // 只有进度弧，不再叠旋转高光。
      drawArc(
          color = accent,
          startAngle = -90f,
          sweepAngle = 360f * shown,
          useCenter = false,
          topLeft = Offset(inset, inset),
          size = ringSize,
          style = Stroke(width = stroke, cap = StrokeCap.Round),
      )
    }
    // 中心百分比：直接显示当前值，不做滚动切换（用户反馈数字滚动反而像卡顿）。
    val percent = (shown * 100f).roundToInt().coerceIn(0, 100)
    Text(
        text = "$percent%",
        color = LocalSrxColorScheme.current.onSurface,
        fontSize = 11.sp,
        fontWeight = FontWeight.Black,
    )
  }
}

/** 水波进度条：填充区域内部是一条持续右移的正弦水面（波峰波谷）， 即使进度值不变，波浪也一直在流——这就是"进度停住时仍能看出在跑"的效果。 */
@Composable
internal fun SrxWaveProgressBar(progress: Float, modifier: Modifier = Modifier) {
  val accent = srxAccentColor()
  val trackColor = LocalSrxColorScheme.current.onSurface.copy(alpha = 0.10f)
  val phase by
      rememberInfiniteTransition(label = "waveFlow")
          .animateFloat(
              initialValue = 0f,
              targetValue = 1f,
              animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
              label = "wavePhase",
          )
  Canvas(modifier) {
    val strokeWidth = 3.dp.toPx()
    // 振幅在地板高度的一半基础上再收三分之一：20dp 高的条约 5.7dp 起伏，看着不夸张。
    val amplitude = (size.height - strokeWidth) / 2f * 0.45f
    val centerY = size.height / 2f
    val waveLength = size.width / 7f
    val steps = 96

    fun wavePath(width: Float): Path {
      val path = Path()
      for (i in 0..steps) {
        val x = width * i / steps
        // 单一正弦：叠加次波会让波峰互相干扰、看起来发乱，这里只用一组波。
        val y = centerY + amplitude * sin((x / waveLength - phase) * 2f * PI.toFloat())
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
      }
      return path
    }

    // 进度：圆角正弦线，波峰波谷上下起伏并整体右移；按进度裁剪长度。
    val filled = size.width * progress.coerceIn(0f, 1f)
    if (filled > 0f) {
      clipPath(
          Path().apply { addRect(androidx.compose.ui.geometry.Rect(0f, 0f, filled, size.height)) }
      ) {
        drawPath(
            path = wavePath(size.width),
            color = accent,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
      }
    }
  }
}

@Composable
internal fun ToastPill(text: String, modifier: Modifier = Modifier) {
  val shape = CircleShape
  // 长文本（如导出完成提示里带完整文件名的日志包）会把胶囊撑到整屏宽。限到
  // 屏宽 86% 内换行：留出边距、不截断信息，且对全部 toast 生效，不用在消息
  // 生成侧逐个截短文件名。
  val maxPillWidth = LocalConfiguration.current.screenWidthDp.dp * 0.86f
  Text(
      text = text,
      modifier =
          modifier
              .widthIn(max = maxPillWidth)
              .glassPanel(shape)
              .clip(shape)
              .padding(horizontal = 18.dp, vertical = 11.dp),
      color = LocalSrxColorScheme.current.onSurface,
      fontWeight = FontWeight.SemiBold,
      fontSize = 13.sp,
  )
}

@Composable
internal fun Modifier.appMeshBackground(): Modifier {
  // 改为纯色背景：网格渐变会让浅色卡片看起来像被染色，也让两个主题的观感互相比出冷暖差。
  // 名字是历史遗留（3 处调用点），改名的收益不如留住调用点稳定。
  // 页面底色比卡片暗一档，卡片（surface）才能"浮"起来。
  val background = srxPageBackgroundColor()
  return background(background)
}

/** 两主题共用的确认弹窗：与页面里手写的 CenteredDialog + 两个 GlassTextButton 完全同构。 */
@Composable
internal fun SrxConfirmDialog(
    show: Boolean,
    summary: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    title: String? = null,
    cancelText: String = "取消",
    confirmText: String = "确认",
    danger: Boolean = false,
) {
  if (isSrxThemeCoui()) {
    val dark = isSrxDarkTheme()
    val windowBackdrop = if (LocalCouiBlurEnabled.current) rememberCouiWindowBackdrop() else null
    val confirmColors =
        if (danger) {
          val error = srxColorScheme.error
          CouiButtonDefaults.secondaryColors(dark)
              .copy(
                  content = error,
                  disabledContent = error.copy(alpha = 0.38f),
              )
        } else {
          null
        }
    CouiDialog(
        visible = show,
        onDismissRequest = onDismiss,
        title = title,
        message = summary,
        confirmAction =
            CouiDialogAction(
                text = confirmText,
                onClick = onConfirm,
                style = if (danger) CouiButtonStyle.Secondary else CouiButtonStyle.Primary,
                colors = confirmColors,
            ),
        dismissAction = CouiDialogAction(text = cancelText, onClick = onDismiss),
        placement = CouiDialogPlacement.Bottom,
        backdrop = windowBackdrop,
        material = if (windowBackdrop != null) CouiDialogDefaults.material(dark) else null,
    )
    return
  }
  CenteredDialog(title = title, summary = summary, show = show, onDismiss = onDismiss) {
    // Miuix：与 GlassDialog 配套的 48dp 操作按钮。
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      GlassTextButton(cancelText, onDismiss, modifier = Modifier.weight(1f))
      GlassTextButton(
          confirmText,
          onConfirm,
          modifier = Modifier.weight(1f),
          primary = !danger,
          danger = danger,
      )
    }
  }
}

/**
 * 跨主题切换保留滚动位置：切换 COUI/Miuix 会 dispose 整个内容子树， `rememberLazyListState()` 随之归零、页面回到顶部。把状态存在主题之外的
 * 缓存里，重建后按 key 取回同一个实例即可原位恢复。
 */
internal class SrxScrollCache {
  private val states = mutableMapOf<String, LazyListState>()

  /**
   * 取缓存实例；没有时用 [fallback] 播种。 [fallback] 来自 rememberSaveable，因此 Activity 重建后能带回上次位置，
   * 而主题切换时缓存里已有同一个实例，位置天然保留。
   */
  fun get(key: String, fallback: () -> LazyListState): LazyListState =
      states.getOrPut(key, fallback)
}

internal val LocalSrxScrollCache = staticCompositionLocalOf<SrxScrollCache?> { null }

/**
 * 页面级列表状态：用 rememberSaveable 保存首项与偏移。
 *
 * 之前用"主题之外的缓存对象"只能挺过组合销毁，挺不过 Activity 重建 （例如切换预测性返回开关会重建 Activity），所以仍会回到顶部。 rememberSaveable 会在
 * Activity 重建后按 key 恢复；配合外层的 SaveableStateHolder，主题切换导致的子树销毁也能还原。
 */
@Composable
internal fun srxRememberListState(key: String): LazyListState {
  // 先用 rememberSaveable 建一份（Activity 重建可恢复），
  // 再让主题之外的缓存持有同一个实例（主题切换不会丢位置）。
  // 跨主题/深色切换仍用 SrxScrollCache 保住位置（切换会 dispose 整棵子树）；
  // 重新进入二级页时列表会带着旧位置回来，顶栏由 SrxProgressiveListPage 主动同步成收缩态，
  // 两者一致，不会再出现"标题不收缩 + 模糊带透明"。
  val saveable = rememberSaveable(key, saver = LazyListState.Saver) { LazyListState() }
  val cache = LocalSrxScrollCache.current ?: return saveable
  return cache.get(key) { saveable }
}

/**
 * 「标题 + 当前值 + 下拉」设置行，按主题分派：
 * - COUI：统一设置行 + 官方 `Menu`，弹层由窗口源驱动；
 * - Miuix：官方 `GlassDropdownPreference`（玻璃弹层）。
 */
@Composable
internal fun SrxDropdownRow(
    title: String,
    items: List<String>,
    selectedIndex: Int,
    onSelectedIndexChange: (Int) -> Unit,
    startAction: (@Composable () -> Unit)? = null,
) {
  if (isSrxThemeCoui()) {
    var expanded by remember { mutableStateOf(false) }
    // 设置行是触点锚定：不传边距的 rememberCouiMenuAnchor() 才会按真实触点定位；
    // 传边距会切到「编辑按钮居中」模式，弹层会固定居中在整行/屏幕中间，不跟手。
    val menuAnchor = rememberCouiMenuAnchor()
    Column(Modifier.fillMaxWidth()) {
      CouiSettingRow(
          title = title,
          leading = startAction,
          value = items.getOrNull(selectedIndex).orEmpty(),
          showChevron = true,
          // 必须走 anchor.open 记录本次按下的触点；直接 expanded = true 拿不到触点坐标。
          onClick = { menuAnchor.open { expanded = true } },
          modifier = Modifier.couiMenuAnchor(menuAnchor),
      )
      CouiMenu(
          expanded = expanded,
          onDismissRequest = { expanded = false },
          items =
              items.mapIndexed { index, text ->
                CouiMenuItem(value = index, text = text, selected = index == selectedIndex)
              },
          onItemClick = { item ->
            expanded = false
            if (item.value != selectedIndex) onSelectedIndexChange(item.value)
          },
          showSelectionCheckmark = true,
          anchor = menuAnchor,
      )
    }
    return
  }
  val backdrop = LocalSrxOverlayBackdrop.current ?: LocalSrxBackdrop.current
  top.yukonga.miuix.kmp.glass.GlassDropdownPreference(
      onSelectedIndexChange = onSelectedIndexChange,
      items = items,
      selectedIndex = selectedIndex,
      title = title,
      backdrop = backdrop,
      startAction = startAction,
  )
}
