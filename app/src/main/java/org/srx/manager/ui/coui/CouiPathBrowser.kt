package org.srx.manager.ui.coui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.itos.coui.scroll.rememberCouiOverscrollEffect
import com.itos.coui.shape.CouiShape
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import org.srx.manager.ui.screen.applyPathPrefix
import org.srx.manager.ui.screen.rememberStorageBrowserState
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.srxPrimaryTextColor
import org.srx.manager.ui.theme.srxSecondaryTextColor

/** COUI 主题的目录补全浏览器：复用与 Miuix 版相同的目录读取与补全逻辑， 只把渲染换成 COUI 面板、图标与文字语义。 */
@Composable
internal fun CouiPathSuggestionBrowser(
    value: String,
    userId: String,
    onListDirectories: (String, String, (List<String>) -> Unit) -> Unit,
    showParentEntry: Boolean = true,
    onPick: (String) -> Unit,
) {
  val absolutePath = value.trim().startsWith('/')
  val publicStorageAlias =
      value.trim().matches(Regex("^/(storage/emulated|data/media|sdcard)(/|$).*"))
  val loading = absolutePath && !publicStorageAlias
  val storageState = rememberStorageBrowserState(userId, value, onListDirectories)
  val suggestions =
      if (showParentEntry) storageState.suggestions
      else storageState.suggestions.filterNot { it.isParent }
  val browserState =
      if (loading) CouiBrowserState(emptyList(), false)
      else CouiBrowserState(suggestions, storageState.loading)
  val overscrollEffect = rememberCouiOverscrollEffect()
  val shape = CouiShape(20.dp, 3f)
  Box(
      modifier =
          Modifier.fillMaxWidth()
              .height(188.dp)
              .clip(shape)
              .background(couiCardFill(), shape)
              .couiPanelEdge(20.dp)
  ) {
    when {
      browserState.loading -> CouiBrowserMessage("正在读取目录...")
      browserState.suggestions.isEmpty() && loading -> CouiBrowserMessage("绝对路径请直接填写，目录提示仅适用于公共存储")
      browserState.suggestions.isEmpty() -> CouiBrowserMessage("没有可补全的下一级路径")
      else ->
          LazyColumn(
              modifier = Modifier.fillMaxSize(),
              overscrollEffect = overscrollEffect,
          ) {
            itemsIndexed(browserState.suggestions) { _, suggestion ->
              Row(
                  modifier =
                      Modifier.fillMaxWidth()
                          .clickable { onPick(applyPathPrefix(value, suggestion.relativePath)) }
                          .padding(horizontal = 12.dp, vertical = 10.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                SrxThemeIcon(
                    modifier = Modifier.size(18.dp),
                    icon = SrxIcon.Folder,
                    contentDescription = null,
                    tint = srxSecondaryTextColor(),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                  Text(
                      modifier = Modifier.fillMaxWidth(),
                      text = suggestion.displayPath,
                      kind = CouiTextKind.ItemTitle,
                      color = srxPrimaryTextColor(),
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                  )
                  if (!suggestion.isParent && suggestion.relativePath != suggestion.displayPath) {
                    Text(
                        modifier = Modifier.fillMaxWidth(),
                        text = suggestion.relativePath,
                        kind = CouiTextKind.ItemSummary,
                        color = srxSecondaryTextColor(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                  }
                }
              }
            }
          }
    }
  }
}

private data class CouiBrowserState(
    val suggestions: List<org.srx.manager.ui.screen.PathSuggestion>,
    val loading: Boolean,
)

@Composable
private fun CouiBrowserMessage(text: String) {
  Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Text(
        modifier = Modifier.padding(horizontal = 16.dp),
        text = text,
        kind = CouiTextKind.ItemSummary,
        color = srxSecondaryTextColor(),
        textAlign = TextAlign.Center,
    )
  }
}
