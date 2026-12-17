package org.srx.manager.ui.coui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.itos.coui.backdrop.CouiBackdrop
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.topappbar.CouiTopAppBarDefaults
import com.itos.coui.topappbar.TopAppBar
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.srxPageBackgroundColor
import org.srx.manager.ui.theme.srxPrimaryTextColor
import org.srx.manager.ui.theme.srxSecondaryTextColor

/**
 * 二级页面的 COUI 顶栏。
 * - 有页面正文源时使用官方 `TopAppBar`，启用 COUI 渐进模糊；
 * - 用户关闭模糊时退回同高度的不透明 COUI 顶栏，组件结构保持一致。
 */
@Composable
internal fun CouiPageTopBar(
    title: String,
    subtitle: String,
    onBack: (() -> Unit)?,
    actions: @Composable RowScope.() -> Unit,
    bottomContent: @Composable () -> Unit,
    backdrop: CouiBackdrop?,
) {
  val navigationIcon: @Composable () -> Unit = {
    if (onBack != null) {
      CouiRoundIconAction(
          icon = SrxIcon.BackChevron,
          contentDescription = "返回",
          onClick = onBack,
          plain = true,
      )
    }
  }
  val actionRow: @Composable () -> Unit = {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      actions()
    }
  }
  val titleContent: @Composable () -> Unit = {
    Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
      Text(
          text = title,
          kind = CouiTextKind.TopBar,
          color = srxPrimaryTextColor(),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
      if (subtitle.isNotBlank()) {
        Text(
            text = subtitle,
            kind = CouiTextKind.ItemSummary,
            color = srxSecondaryTextColor(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
  if (backdrop != null) {
    Column(Modifier.fillMaxWidth()) {
      TopAppBar(
          modifier = Modifier.fillMaxWidth(),
          title = titleContent,
          navigationIcon = navigationIcon,
          actions = { actionRow() },
          backdrop = backdrop,
          useCouiBlur = true,
      )
      bottomContent()
    }
  } else {
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .background(srxPageBackgroundColor())
                .windowInsetsPadding(
                    WindowInsets.statusBars
                        .union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                ),
    ) {
      Row(
          modifier =
              Modifier.fillMaxWidth()
                  .height(CouiTopAppBarDefaults.height)
                  .padding(horizontal = 4.dp),
          verticalAlignment = Alignment.CenterVertically,
      ) {
        navigationIcon()
        Column(
            modifier = Modifier.weight(1f).padding(start = 4.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
          Text(
              text = title,
              kind = CouiTextKind.TopBar,
              color = srxPrimaryTextColor(),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
          )
          if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                kind = CouiTextKind.ItemSummary,
                color = srxSecondaryTextColor(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
          }
        }
        actionRow()
      }
      bottomContent()
    }
  }
}
