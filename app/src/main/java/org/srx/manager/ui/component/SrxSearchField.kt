package org.srx.manager.ui.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.button.Button as CouiButton
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.shape.CouiShape
import com.itos.coui.textfield.CouiTextFieldDefaults
import com.itos.coui.textfield.TextField as CouiTextField
import org.srx.manager.LocalSrxInsideDialog
import org.srx.manager.capsuleContainerColor
import org.srx.manager.ui.coui.couiCardFill
import org.srx.manager.ui.theme.LocalSrxColorScheme
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.isSrxLiquidGlassEnabled
import org.srx.manager.ui.theme.isSrxThemeCoui
import org.srx.manager.ui.theme.srxAccentColor
import org.srx.manager.ui.theme.srxSecondaryTextColor
import top.yukonga.miuix.kmp.basic.SearchClearButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 常驻搜索输入框。
 *
 * 输入主体用官方 [TextField]（原先自绘 BasicTextField），保留项目自己的胶囊底：页面内是液态玻璃， COUI 与弹窗内是实色胶囊 —— 玻璃要在 `TextField`
 * 之外画，所以把它自己的背景置为透明。
 */
@Composable
fun SrxSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
  if (isSrxThemeCoui()) {
    val dark = isSrxDarkTheme()
    val shape = CouiShape(26.dp, 3f)
    val secondary = srxSecondaryTextColor()
    CouiTextField(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(shape)
                .background(couiCardFill(), shape),
        value = query,
        onValueChange = onQueryChange,
        minLines = 1,
        maxLines = 1,
        dark = dark,
        colors = CouiTextFieldDefaults.colors(dark).copy(cursor = srxAccentColor()),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        placeholder = label,
        leading = {
          SrxThemeIcon(
              icon = SrxIcon.Search,
              contentDescription = null,
              modifier = Modifier.size(20.dp),
              tint = secondary,
          )
        },
        trailing =
            if (trailing == null && query.isEmpty()) {
              null
            } else {
              {
                Row(
                    modifier = Modifier.padding(end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                  trailing?.invoke()
                  if (query.isNotEmpty()) {
                    CouiButton(
                        modifier = Modifier.size(28.dp),
                        onClick = { onQueryChange("") },
                        style = CouiButtonStyle.Transparent,
                        contentPadding = PaddingValues(0.dp),
                    ) {
                      SrxThemeIcon(
                          icon = SrxIcon.Close,
                          contentDescription = "清除搜索内容",
                          modifier = Modifier.size(16.dp),
                          tint = secondary,
                      )
                    }
                  }
                }
              }
            },
    )
    return
  }
  val colors = MiuixTheme.colorScheme
  // 弹窗内不能用液态玻璃：玻璃采样的是弹窗背后的页面，叠在弹窗面板上会糊成半透明磨砂。
  // 页面内使用主题容器色 + 液态玻璃；该分支只服务 Miuix 主题。
  val fieldState = rememberSyncedTextFieldState(query, onQueryChange)
  val insideDialog = LocalSrxInsideDialog.current
  val fillColor =
      if (insideDialog) capsuleContainerColor()
      else LocalSrxColorScheme.current.surfaceContainerHigh
  TextField(
      state = fieldState,
      // 官方 TextField 默认上下各 16dp（实测整体约 58dp），比原来的胶囊高一圈；
      // 收到 15dp，整体高度回到 50dp，放大镜与占位文字随内容垂直居中。
      insideMargin = androidx.compose.ui.unit.DpSize(16.dp, 15.dp),
      modifier =
          modifier
              .fillMaxWidth()
              .heightIn(min = 50.dp)
              .then(
                  if (insideDialog) Modifier.background(fillColor, CircleShape)
                  else
                      Modifier.liquidGlassControl(
                          shape = CircleShape,
                          tint =
                              fillColor.copy(alpha = if (isSrxLiquidGlassEnabled()) 0.6f else 1f),
                          refractionHeight = 11.dp,
                          refractionAmount = 12.dp,
                      )
              ),
      label = label,
      useLabelAsPlaceholder = true,
      lineLimits = TextFieldLineLimits.SingleLine,
      cornerRadius = 25.dp,
      // 背景已经画在外层 modifier 上，TextField 自己的底必须是透明的，否则会盖掉玻璃。
      colors =
          TextFieldDefaults.textFieldColors(
              backgroundColor = Color.Transparent,
              labelColor = colors.onSurfaceVariantSummary,
              borderColor = colors.primary,
          ),
      textStyle =
          TextStyle(
              fontWeight = FontWeight.Medium,
              fontSize = 14.sp,
              color = colors.onSurface,
          ),
      keyboardOptions =
          androidx.compose.foundation.text.KeyboardOptions(imeAction = ImeAction.Search),
      leadingIcon = {
        // TextField 在有 leadingIcon 时会跳过水平 insideMargin（假定图标自带留白），
        // 所以左/右间距必须由这里补齐，否则图标会贴到胶囊边缘、并和文字粘在一起。
        SrxThemeIcon(
            icon = SrxIcon.Search,
            contentDescription = null,
            tint = colors.onSurfaceVariantSummary,
            modifier = Modifier.padding(start = 15.dp, end = 8.dp).size(18.dp),
        )
      },
      trailingIcon =
          if (trailing == null && query.isEmpty()) {
            null
          } else {
            {
              Row(
                  modifier = Modifier.padding(end = 10.dp),
                  verticalAlignment = Alignment.CenterVertically,
              ) {
                if (trailing != null) {
                  Box(modifier = Modifier.padding(end = 6.dp)) { trailing() }
                }
                AnimatedVisibility(
                    visible = query.isNotEmpty(),
                    enter = fadeIn() + scaleIn(),
                    exit = fadeOut() + scaleOut(),
                ) {
                  // 官方 SearchClearButton：中性灰圆底 + 与 SearchBar 统一的按压反馈。
                  SearchClearButton(
                      onClick = { onQueryChange("") },
                      contentDescription = "清除搜索内容",
                  )
                }
              }
            }
          },
  )
}
