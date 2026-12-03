package org.srx.manager.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text

/**
 * 悬浮动作条（[top.yukonga.miuix.kmp.glass.GlassFloatingToolbar] 等）里的单个动作：图标 + 文字竖排。
 *
 * 点击与按压反馈走官方 `IconButton`（透明底），玻璃材质、拖拽与弹簧动画由官方容器负责。 Miuix 与 COUI 两套主题共用这个布局，差别只在传入的 [icon]（Symbol /
 * COUI 图标）与 [tint]。
 */
@Composable
fun BarActionButton(
    onClick: () -> Unit,
    icon: ImageVector,
    label: String,
    tint: Color,
    modifier: Modifier = Modifier,
    bold: Boolean = false,
) {
  top.yukonga.miuix.kmp.basic.IconButton(
      onClick = onClick,
      modifier = modifier,
      backgroundColor = Color.Transparent,
      cornerRadius = 12.dp,
      minWidth = 64.dp,
      minHeight = 52.dp,
  ) {
    Column(
        verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Icon(
          imageVector = icon,
          contentDescription = label,
          tint = tint,
          modifier = Modifier.size(24.dp),
      )
      Text(
          text = label,
          fontSize = 11.sp,
          lineHeight = 14.sp,
          color = tint,
          fontWeight = if (bold) FontWeight.Bold else FontWeight.SemiBold,
          maxLines = 1,
          overflow = TextOverflow.Visible,
      )
    }
  }
}
