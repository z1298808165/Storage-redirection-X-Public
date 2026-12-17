package org.srx.manager.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text as CouiText
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 主题感知文本。
 *
 * Miuix 分支完整保留调用方的字号、行高与字重；COUI 分支按 COUI-Kit 的文字角色排版， 不再把 HyperOS 的字号和字重直接套到 ColorOS 风格页面上。
 */
@Composable
internal fun SrxText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    maxLines: Int = Int.MAX_VALUE,
    style: TextStyle? = null,
    kind: CouiTextKind? = null,
) {
  if (!isSrxThemeCoui()) {
    MiuixText(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        textAlign = textAlign,
        lineHeight = lineHeight,
        overflow = overflow,
        maxLines = maxLines,
        style = style ?: MiuixTheme.textStyles.main,
    )
    return
  }
  val effectiveSize =
      if (fontSize.isSpecified) fontSize else style?.fontSize ?: TextUnit.Unspecified
  val effectiveAlign = textAlign ?: style?.textAlign ?: TextAlign.Start
  val strong = fontWeight != null && fontWeight.weight >= FontWeight.Medium.weight
  CouiText(
      modifier = modifier,
      text = text,
      kind = kind ?: inferCouiTextKind(effectiveSize, textAlign ?: style?.textAlign, strong),
      color = color,
      textAlign = effectiveAlign,
      maxLines = maxLines,
      overflow = overflow,
  )
}

private fun inferCouiTextKind(
    fontSize: TextUnit,
    textAlign: TextAlign?,
    strong: Boolean,
): CouiTextKind {
  if (!fontSize.isSpecified) return CouiTextKind.ItemTitle
  val size = fontSize.value
  return when {
    size >= 26f -> CouiTextKind.HomeTitle
    size >= 19f -> CouiTextKind.TopBar
    size >= 17f ->
        if (textAlign == TextAlign.Center) CouiTextKind.SheetTitle else CouiTextKind.TopBar
    size >= 15f -> CouiTextKind.ItemTitle
    // 14sp 加粗在项目里都是行/卡标题（Miuix 档位）；到 COUI 必须归到 ItemTitle，
    // 否则会掉成 13sp 的 ItemSummary，和下一行 12sp 摘要几乎一样大，层级被抹平。
    size >= 14f && strong -> CouiTextKind.ItemTitle
    size >= 13f -> CouiTextKind.ItemSummary
    // 12sp 及以下的加粗是分组标题/徽标，按官方 GroupTitle 的 12sp Medium 呈现。
    strong -> CouiTextKind.GroupTitle
    else -> CouiTextKind.GroupFooter
  }
}
