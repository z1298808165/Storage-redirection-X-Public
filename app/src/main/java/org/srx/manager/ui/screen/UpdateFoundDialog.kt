package org.srx.manager.ui.screen

import android.text.method.LinkMovementMethod
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.itos.coui.text.CouiTextKind
import io.noties.markwon.Markwon
import org.srx.manager.CenteredDialog
import org.srx.manager.SrxDialogButton
import org.srx.manager.SrxDialogButtonRole
import org.srx.manager.data.ComponentUpdate
import org.srx.manager.data.ReleaseNoteComponent
import org.srx.manager.data.ReleaseNoteSection
import org.srx.manager.data.UpdateAvailability
import org.srx.manager.data.UpdateChannel
import org.srx.manager.data.UpdateComponent
import org.srx.manager.data.parseReleaseNoteSections
import org.srx.manager.ui.theme.SrxText as Text
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 更新弹窗：一次检查只产出一个 [UpdateAvailability]，所以这里天然只有一个弹窗。
 *
 * 只列出「确实有新版本」的组件（另一组件直接不显示）；每个组件带自己的下载按钮， 地址为空时不渲染按钮（清单里可能是上一版沿用的地址或空缺）。
 */
@Composable
internal fun UpdateFoundDialog(
    update: UpdateAvailability,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit,
) {
  val noteSections =
      remember(update) {
        visibleNoteSections(update, parseReleaseNoteSections(update.release.releaseNotes))
      }
  val notesMaxHeight =
      (LocalConfiguration.current.screenHeightDp.dp * 0.42f).coerceIn(180.dp, 360.dp)
  // COUI 的 Dialog 已经把正文与 content 放进同一个滚动区；Miuix 的 GlassDialog 正文不滚动，
  // 才需要给更新说明单独限高并加一层滚动。COUI 内再套 verticalScroll 会形成嵌套滚动，
  // 说明区域吃掉手势后整张弹窗的正文会像卡住一样。
  val notesModifier =
      if (isSrxThemeCoui()) {
        Modifier.fillMaxWidth()
      } else {
        Modifier.fillMaxWidth().heightIn(max = notesMaxHeight).verticalScroll(rememberScrollState())
      }
  CenteredDialog(
      show = true,
      // 标题必须交给 Dialog 自身的 title 槽：COUI 会把标题固定在滚动区上方，
      // 手动写进 content 会跟随正文上滑并被弹窗上缘裁掉。
      title = "发现新版本",
      onDismiss = onDismiss,
      actions =
          listOf(
              SrxDialogButton("稍后", onDismiss),
              SrxDialogButton(
                  "查看发布页",
                  { onOpen(update.release.htmlUrl) },
                  SrxDialogButtonRole.Primary,
              ),
          ),
  ) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        update.appUpdate?.let { UpdateComponentRow("App", it) }
        update.moduleUpdate?.let { UpdateComponentRow("模块", it) }
      }
      FlowRow(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        UpdateMetaBadge(
            if (update.release.channel == UpdateChannel.Beta || update.release.prerelease) "测试版"
            else "正式版"
        )
      }
      if (noteSections.isNotEmpty()) {
        Box(modifier = notesModifier) {
          Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            noteSections.forEach { section ->
              Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    section.component.title,
                    color = MiuixTheme.colorScheme.primary,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.Black,
                    kind = CouiTextKind.GroupTitle,
                )
                ReleaseMarkdown(section.markdown)
              }
            }
          }
        }
      }
    }
  }
}

/** 只保留本次有变化的组件的段落：「其它更新」不属于任何组件，始终显示。 */
internal fun visibleNoteSections(
    update: UpdateAvailability,
    sections: List<ReleaseNoteSection>,
): List<ReleaseNoteSection> =
    sections.filter { section ->
      when (section.component) {
        ReleaseNoteComponent.App -> update.appUpdate != null
        ReleaseNoteComponent.Module -> update.moduleUpdate != null
        ReleaseNoteComponent.Other -> true
      }
    }

@Composable
private fun UpdateComponentRow(name: String, update: ComponentUpdate) {
  Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    // COUI：组件名称为 ItemTitle（16sp Medium），版本号为 ItemValue（14sp），
    // 与弹窗摘要 13sp / 徽标 12sp 拉开三级层次；Miuix 继续使用调用方字号与字重。
    Text(
        text = name,
        modifier = Modifier.width(40.dp),
        color = MiuixTheme.colorScheme.onSurface,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Black,
        kind = CouiTextKind.ItemTitle,
    )
    Text(
        text = update.fromVersion.displayVersion(update.component),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        kind = CouiTextKind.ItemValue,
    )
    Text(
        text = "→",
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        kind = CouiTextKind.ItemValue,
    )
    Text(
        text = update.toVersion.displayVersion(update.component),
        color = MiuixTheme.colorScheme.primary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        kind = CouiTextKind.ItemValue,
    )
    Spacer(Modifier.weight(1f))
  }
}

@Composable
private fun ReleaseMarkdown(markdown: String) {
  val context = LocalContext.current
  val markwon = remember(context) { Markwon.create(context) }
  val textColor = MiuixTheme.colorScheme.onSurface.toArgb()
  val coui = isSrxThemeCoui()
  // Markwon 默认按正文字号放大标题（h2 约 1.5×，13sp 会到 ~19.5sp），在 COUI 弹窗里会比
  // 18sp 的弹窗标题更抢眼。COUI 下统一压到 h4 档（约 1.15×），只比正文粗一号。
  val displayMarkdown =
      remember(markdown, coui) { if (coui) clampMarkdownHeadings(markdown) else markdown }
  AndroidView(
      factory = {
        TextView(it).apply {
          setTextColor(textColor)
          textSize = 13f
          setLineSpacing(0f, 1.18f)
          movementMethod = LinkMovementMethod.getInstance()
        }
      },
      update = {
        it.setTextColor(textColor)
        markwon.setMarkdown(it, displayMarkdown)
      },
      modifier = Modifier.fillMaxWidth(),
  )
}

private fun clampMarkdownHeadings(markdown: String): String =
    markdown.replace(Regex("(?m)^(#{1,6})\\s+"), "#### ")

@Composable
private fun UpdateMetaBadge(text: String, modifier: Modifier = Modifier) {
  Text(
      text,
      modifier =
          modifier
              .clip(CircleShape)
              .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape)
              .padding(horizontal = 10.dp, vertical = 6.dp),
      color = MiuixTheme.colorScheme.primary,
      fontSize = 11.sp,
      lineHeight = 13.sp,
      fontWeight = FontWeight.Black,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
  )
}

/** 模块版本统一带 v 前缀展示，与「模块版本 v2.3.2-ci.8」保持一致；App 版本是纯日期时间。 */
private fun String.displayVersion(component: UpdateComponent): String =
    if (component == UpdateComponent.Module) "v$this" else this
