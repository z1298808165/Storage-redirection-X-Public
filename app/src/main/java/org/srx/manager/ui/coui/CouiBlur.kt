package org.srx.manager.ui.coui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import com.itos.coui.backdrop.CouiBackdrop
import com.itos.coui.backdrop.rememberCouiBackdrop

/** 是否启用 COUI 背板采样（由用户外观设置和主题分支共同驱动）。 */
val LocalCouiBlurEnabled = staticCompositionLocalOf { true }

/**
 * 为当前页面录制正文源。
 *
 * 调用方必须把返回的 backdrop 通过 `Modifier.couiBackdrop` 挂在纯正文节点上， 并只把消费它的顶栏/浮动组件放在源节点之外，避免 COUI 背景自采样。
 */
@Composable
fun rememberCouiPageBackdrop(): CouiBackdrop? =
    if (!LocalCouiBlurEnabled.current) null else rememberCouiBackdrop()
