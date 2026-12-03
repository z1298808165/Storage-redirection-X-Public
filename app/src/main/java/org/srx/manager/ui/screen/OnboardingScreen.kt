package org.srx.manager.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.srx.manager.GlassTextButton
import org.srx.manager.R
import org.srx.manager.srxPrimaryColor
import org.srx.manager.ui.component.SrxAppMark
import org.srx.manager.ui.effect.BgEffectBackground
import org.srx.manager.ui.theme.LocalSrxColorScheme
import org.srx.manager.ui.theme.SrxIcons
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported

/**
 * 首次启动的引导页：流彩背景（和「关于」同款 BgEffectBackground）+ 三页说明。
 *
 * 官方示例里没有现成的引导页模板，这里按本项目的观感自建：每页一个图标 + 一句话， 文字刻意压到最短——引导页没人会读完，只需要说明"这是什么/为什么要 root"。
 */
@Composable
internal fun OnboardingScreen(
    rootGranted: Boolean,
    rootChecked: Boolean,
    onRetryRoot: () -> Unit,
    onFinish: () -> Unit,
) {
  val effectBackground =
      isRuntimeShaderSupported() &&
          android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM
  val scheme = LocalSrxColorScheme.current
  val pagerState = rememberPagerState(pageCount = { 3 })
  val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
  val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  BgEffectBackground(
      dynamicBackground = effectBackground,
      modifier = Modifier.fillMaxSize(),
      isFullSize = true,
      effectBackground = effectBackground,
  ) {
    Column(modifier = Modifier.fillMaxSize().padding(top = topInset, bottom = bottomInset)) {
      HorizontalPager(state = pagerState, modifier = Modifier.weight(1f)) { page ->
        // 页面过渡：滑动的同时做轻微的缩放 + 淡出，翻页时不会显得"硬切"。
        val offset =
            ((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction).coerceIn(
                -1f,
                1f,
            )
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer {
                      val distance = kotlin.math.abs(offset)
                      alpha = 1f - distance * 0.55f
                      val scale = 1f - distance * 0.08f
                      scaleX = scale
                      scaleY = scale
                    }
                    .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
          when (page) {
            0 -> {
              // 运行时按主题色绘制，跟随用户选的强调色
              SrxAppMark(modifier = Modifier.size(96.dp))
              Spacer(Modifier.height(22.dp))
              Text(
                  text = stringResource(R.string.app_name),
                  color = scheme.onSurface,
                  fontSize = 26.sp,
                  fontWeight = FontWeight.Black,
              )
              Spacer(Modifier.height(10.dp))
              Text(
                  text = "Storage Redirect X",
                  color = scheme.onSurfaceVariantSummary,
                  fontSize = 15.sp,
                  textAlign = TextAlign.Center,
              )
            }
            1 -> {
              OnboardingGlyph(SrxIcons.Notes)
              Spacer(Modifier.height(26.dp))
              Text(
                  text = "它做什么",
                  color = scheme.onSurface,
                  fontSize = 20.sp,
                  fontWeight = FontWeight.Bold,
              )
              Spacer(Modifier.height(14.dp))
              Text(
                  text = "一套面向 Android 的存储重定向方案\n让应用的存储访问回到它该在的地方",
                  color = scheme.onSurfaceVariantSummary,
                  fontSize = 14.sp,
                  lineHeight = 23.sp,
                  textAlign = TextAlign.Center,
              )
            }
            else -> {
              OnboardingGlyph(SrxIcons.Security2)
              Spacer(Modifier.height(26.dp))
              Text(
                  text = "Root权限",
                  color = scheme.onSurface,
                  fontSize = 20.sp,
                  fontWeight = FontWeight.Bold,
              )
              Spacer(Modifier.height(14.dp))
              Text(
                  text = "读取应用配置、查看服务状态、挂载重定向规则都要在 root 权限下进行，" + "所以本应用需要获取 root 权限。",
                  color = scheme.onSurfaceVariantSummary,
                  fontSize = 14.sp,
                  lineHeight = 23.sp,
                  textAlign = TextAlign.Center,
              )
              Spacer(Modifier.height(26.dp))
              // 真实的 root 状态：未授权时不给"进入应用"，只能重新检测。
              val statusText =
                  when {
                    !rootChecked -> "正在检测 root 权限…"
                    rootGranted -> "已获得 root 权限"
                    else -> "未获得 root 权限"
                  }
              val statusColor =
                  when {
                    !rootChecked -> scheme.onSurfaceVariantSummary
                    rootGranted -> srxPrimaryColor()
                    else -> scheme.error
                  }
              Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                  modifier =
                      Modifier.clip(RoundedCornerShape(12.dp))
                          .background(scheme.surface.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                          .padding(horizontal = 14.dp, vertical = 9.dp),
              ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(statusColor, CircleShape))
                Text(text = statusText, color = statusColor, fontSize = 13.sp)
              }
              if (rootChecked && !rootGranted) {
                Spacer(Modifier.height(18.dp))
                Text(
                    text = "请授予本应用 root 权限后重新检测。",
                    color = scheme.onSurfaceVariantSummary,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(10.dp))
                GlassTextButton("重新检测", onRetryRoot, modifier = Modifier.widthIn(max = 200.dp))
              }
            }
          }
        }
      }
      // 底部：前三页是页码点；最后一页把这个位置换成「进入应用」按钮
      // （没有 root 权限时是禁用形态，点不动）。
      Box(
          modifier = Modifier.fillMaxWidth().height(96.dp).padding(bottom = 40.dp),
          contentAlignment = Alignment.Center,
      ) {
        if (pagerState.currentPage == 2) {
          GlassTextButton(
              "进入应用",
              { if (rootGranted) onFinish() },
              modifier = Modifier.widthIn(max = 220.dp),
              primary = true,
              enabled = rootGranted,
          )
        } else {
          Row(horizontalArrangement = Arrangement.Center) {
            repeat(3) { index ->
              val active = pagerState.currentPage == index
              Box(
                  Modifier.padding(horizontal = 3.dp)
                      .size(if (active) 8.dp else 6.dp)
                      .clip(CircleShape)
                      .background(
                          if (active) srxPrimaryColor() else scheme.onSurface.copy(alpha = 0.22f),
                          CircleShape,
                      )
              )
            }
          }
        }
      }
    }
  }
}

/** 引导页的大图标：圆角底座 + 强调色图标，和设置页的行图标同一套语言。 */
@Composable
private fun OnboardingGlyph(icon: androidx.compose.ui.graphics.vector.ImageVector) {
  val scheme = LocalSrxColorScheme.current
  Box(
      modifier =
          Modifier.size(96.dp)
              .clip(RoundedCornerShape(28.dp))
              .background(scheme.surface.copy(alpha = 0.55f), RoundedCornerShape(28.dp)),
      contentAlignment = Alignment.Center,
  ) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = srxPrimaryColor(),
        modifier = Modifier.size(44.dp),
    )
  }
}

/** 引导页是否已看过：独立 SharedPreferences，不进模块配置、也不参与备份导出。 */
internal object SrxOnboarding {
  private const val FileName = "srx-onboarding"
  private const val KeyDone = "done"

  fun isDone(context: android.content.Context): Boolean =
      context
          .getSharedPreferences(FileName, android.content.Context.MODE_PRIVATE)
          .getBoolean(KeyDone, false)

  fun markDone(context: android.content.Context) {
    context
        .getSharedPreferences(FileName, android.content.Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KeyDone, true)
        .apply()
  }
}
