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
import io.noties.markwon.Markwon
import org.srx.manager.CenteredDialog
import org.srx.manager.GlassTextButton
import org.srx.manager.data.ComponentUpdate
import org.srx.manager.data.ReleaseNoteComponent
import org.srx.manager.data.ReleaseNoteSection
import org.srx.manager.data.UpdateAvailability
import org.srx.manager.data.UpdateChannel
import org.srx.manager.data.parseReleaseNoteSections
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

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
  CenteredDialog(show = true, onDismiss = onDismiss) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
          "发现新版本",
          modifier = Modifier.fillMaxWidth(),
          fontWeight = FontWeight.Black,
          fontSize = 17.sp,
          lineHeight = 21.sp,
      )
      Text(
          updateScopeSummary(update),
          modifier = Modifier.fillMaxWidth(),
          color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
          fontSize = 14.sp,
          lineHeight = 21.sp,
      )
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
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(max = notesMaxHeight)
                    .verticalScroll(rememberScrollState()),
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            noteSections.forEach { section ->
              Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    section.component.title,
                    color = MiuixTheme.colorScheme.primary,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.Black,
                )
                ReleaseMarkdown(section.markdown)
              }
            }
          }
        }
      }
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        update.appUpdate
            ?.downloadUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { url -> GlassTextButton("下载 App", { onOpen(url) }) }
        update.moduleUpdate
            ?.downloadUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { url -> GlassTextButton("下载模块", { onOpen(url) }) }
      }
      Row(
          modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
          horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        GlassTextButton("稍后", onDismiss, modifier = Modifier.weight(1f))
        GlassTextButton(
            "查看发布页",
            { onOpen(update.release.htmlUrl) },
            modifier = Modifier.weight(1f),
            primary = true,
        )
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

internal fun updateScopeSummary(update: UpdateAvailability): String =
    when {
      update.appUpdate != null && update.moduleUpdate != null -> "App 与模块都有新版本。"
      update.appUpdate != null -> "本次仅 App 更新。"
      update.moduleUpdate != null -> "本次仅模块更新。"
      else -> "已是最新版本。"
    }

@Composable
private fun UpdateComponentRow(name: String, update: ComponentUpdate) {
  Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Text(
        text = name,
        modifier = Modifier.width(40.dp),
        color = MiuixTheme.colorScheme.onSurface,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Black,
    )
    Text(
        text = update.fromVersion,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    Text(
        text = "→",
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    )
    Text(
        text = update.toVersion,
        color = MiuixTheme.colorScheme.primary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    Spacer(Modifier.weight(1f))
  }
}

@Composable
private fun ReleaseMarkdown(markdown: String) {
  val context = LocalContext.current
  val markwon = remember(context) { Markwon.create(context) }
  val textColor = MiuixTheme.colorScheme.onSurface.toArgb()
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
        markwon.setMarkdown(it, markdown)
      },
      modifier = Modifier.fillMaxWidth(),
  )
}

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
