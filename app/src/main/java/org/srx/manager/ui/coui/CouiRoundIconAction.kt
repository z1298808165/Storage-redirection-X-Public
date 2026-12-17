package org.srx.manager.ui.coui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.itos.coui.button.Button
import com.itos.coui.button.CouiButtonStyle
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.srxAccentColor
import org.srx.manager.ui.theme.srxErrorColor
import org.srx.manager.ui.theme.srxTertiaryTextColor

/**
 * COUI 顶栏与页内圆形动作按钮。
 *
 * 外层保留 48dp 无障碍触摸区，内部使用 COUI 官方 `Button` 的透明/次操作胶囊样式， 由库负责按压形变、轮廓光与跟手反馈。`plain` 对应透明样式。
 */
@Composable
fun CouiRoundIconAction(
    icon: SrxIcon,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    enabled: Boolean = true,
    plain: Boolean = false,
    buttonSize: Dp = 40.dp,
    glyphSize: Dp = 24.dp,
) {
  val tint =
      when {
        !enabled -> srxTertiaryTextColor()
        danger -> srxErrorColor()
        else -> srxAccentColor()
      }
  Box(
      modifier = modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
      contentAlignment = Alignment.Center,
  ) {
    Button(
        modifier = Modifier.size(buttonSize),
        onClick = { if (enabled) onClick() },
        enabled = enabled,
        style = if (plain) CouiButtonStyle.Transparent else CouiButtonStyle.Secondary,
        contentPadding = PaddingValues(0.dp),
    ) {
      SrxThemeIcon(
          modifier = Modifier.size(glyphSize),
          icon = icon,
          contentDescription = contentDescription,
          tint = tint,
      )
    }
  }
}
