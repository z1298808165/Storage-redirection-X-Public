package org.srx.manager.ui.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.srx.manager.LocalSrxInsideDialog
import org.srx.manager.capsuleContainerColor
import org.srx.manager.ui.coui.couiCardFill
import org.srx.manager.ui.theme.LocalSrxColorScheme
import org.srx.manager.ui.theme.SrxIcons
import org.srx.manager.ui.theme.isSrxLiquidGlassEnabled
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.basic.Icon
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
  val colors = MiuixTheme.colorScheme
  // 胶囊底色分三种来源，实底的两档同时决定要不要走液态玻璃（见下方的 solidBackground）：
  // - COUI：跟着卡片色走。原来取 surface（页面底），浅色时是一块灰、深色时是一块更黑的灰，
  //   和它两侧的白色卡片不是同一个底色。
  // - 弹窗内：不能用液态玻璃——玻璃采样的是弹窗背后的页面，叠在弹窗面板上会糊成一块半透明
  //   磨砂（用户反馈"弹窗里的搜索框有模糊透明效果"）。实底也不能取页面表面色：Miuix 弹窗面板
  //   取的就是 surface，浅色下两者同色，胶囊会消失，所以改用中性胶囊色。
  // - 页面内：主题表面色 + 液态玻璃，保持原有观感。
  val insideDialog = LocalSrxInsideDialog.current
  val solidBackground = isSrxThemeCoui() || insideDialog
  val fillColor =
      when {
        isSrxThemeCoui() -> couiCardFill()
        insideDialog -> capsuleContainerColor()
        // 页面内之前取 surface，而页面底也是 surface（官方 Scaffold 默认），两者同色
        // → 搜索框几乎看不见（用户反馈"搜索框不明显"）。
        // 这里用 surfaceContainerHigh 而不是固定 alpha 的黑/白：它是由当前种子色算出来的
        // 容器档位，动态取色换成任意色相都会自动跟着变，不会出现"某些主题下灰底发脏/发白"。
        else -> LocalSrxColorScheme.current.surfaceContainerHigh
      }
  TextField(
      value = query,
      onValueChange = onQueryChange,
      // 官方 TextField 默认上下各 16dp（实测整体约 58dp），比原来的胶囊高一圈；
      // 收到 15dp，整体高度回到 50dp，放大镜与占位文字随内容垂直居中。
      insideMargin = androidx.compose.ui.unit.DpSize(16.dp, 15.dp),
      modifier =
          modifier
              .fillMaxWidth()
              .heightIn(min = 50.dp)
              // COUI 与弹窗内都走实色胶囊：液态玻璃那层是按 Miuix 的折射材质设计的，
              // 在 COUI 下给不透明 tint 会渲染成一块死白，给半透明又会透出页面底发灰。
              .then(
                  if (solidBackground) Modifier.background(fillColor, CircleShape)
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
      singleLine = true,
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
        Icon(
            imageVector = SrxIcons.Search,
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
