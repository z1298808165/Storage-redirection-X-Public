package org.srx.manager.ui.coui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import com.itos.coui.layout.Scaffold as CouiScaffold
import org.srx.manager.ui.theme.srxPageBackgroundColor
import top.yukonga.miuix.kmp.basic.Scaffold as MiuixScaffold

/**
 * 根 Scaffold 按当前主题分派。
 * - Miuix：保留 Miuix 官方 Scaffold 与其浮层宿主；
 * - COUI：使用 COUI `Scaffold`，正文会自动录制为底栏/浮动槽位的正文背景源。
 *
 * 页面内部仍由各自的 `SrxProgressivePage` 提供二级 Scaffold；根层不重复叠加顶部安全区。
 */
@Composable
internal fun SrxRootScaffold(
    useCoui: Boolean,
    bottomBar: @Composable () -> Unit,
    content: @Composable (PaddingValues) -> Unit,
) {
  if (useCoui) {
    CouiScaffold(
        containerColor = srxPageBackgroundColor(),
        bottomBar = bottomBar,
    ) { padding ->
      content(padding)
    }
  } else {
    MiuixScaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        bottomBar = bottomBar,
        content = content,
    )
  }
}
