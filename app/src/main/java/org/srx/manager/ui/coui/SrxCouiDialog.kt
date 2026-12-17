package org.srx.manager.ui.coui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.itos.coui.dialog.CouiDialogAction
import com.itos.coui.dialog.CouiDialogDefaults
import com.itos.coui.dialog.CouiDialogPlacement
import com.itos.coui.dialog.Dialog as CouiDialog
import com.itos.coui.menu.rememberCouiWindowBackdrop
import org.srx.manager.ui.theme.isSrxDarkTheme

/**
 * COUI 通用内容弹窗。
 *
 * 使用官方 `Dialog` 的常驻 `visible` 参数保留进退场动画；调用方应始终保留本组合， 只更新 `show`，不要在外部再包一层 `if
 * (show)`。弹窗内的列表由官方窗口源驱动材质， 关闭操作固定在标准操作栏中。
 */
@Composable
fun SrxCouiDialog(
    show: Boolean,
    title: String? = null,
    summary: String? = null,
    onDismissRequest: () -> Unit,
    contentHorizontalPadding: Dp = 24.dp,
    content: (@Composable () -> Unit)? = null,
) {
  val dark = isSrxDarkTheme()
  val windowBackdrop = if (LocalCouiBlurEnabled.current) rememberCouiWindowBackdrop() else null
  val hasTitle = !title.isNullOrBlank()
  val hasSummary = !summary.isNullOrBlank()
  // 与 CenteredDialog 的 COUI 分支一致：标题/正文已带留白，只在两者下方补缺；
  // 纯内容弹窗顶部留 24dp，底部留 14dp（叠加操作栏 4dp 即 18dp）。
  val contentTopPadding =
      when {
        hasTitle && hasSummary -> 0.dp
        hasTitle || hasSummary -> 10.dp
        else -> 24.dp
      }
  CouiDialog(
      visible = show,
      onDismissRequest = onDismissRequest,
      title = title,
      message = summary,
      confirmAction = CouiDialogAction(text = "关闭", onClick = onDismissRequest),
      placement = CouiDialogPlacement.Bottom,
      backdrop = windowBackdrop,
      material = if (windowBackdrop != null) CouiDialogDefaults.material(dark) else null,
  ) {
    content?.let { body ->
      Box(
          modifier =
              Modifier.fillMaxWidth()
                  .padding(
                      start = contentHorizontalPadding,
                      end = contentHorizontalPadding,
                      top = contentTopPadding,
                      bottom = 14.dp,
                  )
      ) {
        body()
      }
    }
  }
}
