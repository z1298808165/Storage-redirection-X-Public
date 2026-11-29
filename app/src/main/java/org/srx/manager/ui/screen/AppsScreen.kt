package org.srx.manager.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.srx.manager.EmptyText
import org.srx.manager.RoundIconAction
import org.srx.manager.SrxProgressivePage
import org.srx.manager.data.AppFilter
import org.srx.manager.data.InstalledApp
import org.srx.manager.glassPanel
import org.srx.manager.ui.AppUiState
import org.srx.manager.ui.component.SrxSearchField
import org.srx.manager.ui.theme.SrxShapes
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.Refresh

@Composable
internal fun AppsScreen(
    state: AppUiState,
    listState: LazyListState,
    bottomPadding: Dp,
    selectedPackages: Set<String>,
    onRefresh: () -> Unit,
    onSearch: (String) -> Unit,
    onFilter: (AppFilter) -> Unit,
    onUser: (String) -> Unit,
    onOpenApp: (InstalledApp) -> Unit,
    onLongPressApp: (InstalledApp) -> Unit,
) {
  val filtered by
      remember(state.apps, state.filter, state.search) {
        computedStateOf {
          val query = state.search.trim().lowercase()
          state.apps.filter { app ->
            val filterOk =
                when (state.filter) {
                  AppFilter.User -> !app.isSystem
                  AppFilter.System -> app.isSystem
                  AppFilter.Configured -> app.isConfigured
                }
            filterOk &&
                (query.isBlank() ||
                    app.searchLabel.contains(query) ||
                    app.searchPackageName.contains(query))
          }
        }
      }
  val pullToRefreshState = rememberPullToRefreshState()
  val refreshTexts = listOf("下拉刷新", "释放刷新", "正在刷新", "刷新完成")
  val listShape = RoundedCornerShape(SrxShapes.card)
  val scrollScope = rememberCoroutineScope()
  SrxProgressivePage(
      title = "应用管理",
      actions = {
        RoundIconAction(
            MiuixIcons.Glass.Refresh,
            "刷新应用列表",
            {
              scrollScope.launch { listState.animateScrollToItem(0) }
              onRefresh()
            },
            enabled = !state.appsRefreshing,
        )
      },
  ) { pageModifier, innerPadding, scrollModifiers ->
    Column(modifier = pageModifier.padding(horizontal = 16.dp)) {
      Spacer(Modifier.height(innerPadding.calculateTopPadding() + 14.dp))
      SrxSearchField(
          query = state.search,
          onQueryChange = onSearch,
          label = "搜索应用名称或包名...",
      )
      Spacer(Modifier.height(12.dp))
      AppListControls(
          filter = state.filter,
          users = state.users,
          selectedUser = state.selectedUser,
          onFilter = onFilter,
          onUser = onUser,
      )
      Spacer(Modifier.height(12.dp))
      if (!state.appsLoaded && state.appsLoadError == null) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .weight(1f)
                    .glassPanel(listShape, shadowAlpha = 0.05f)
                    .clip(listShape),
        ) {
          AppListSkeleton(bottomPadding = bottomPadding)
        }
      } else {
        PullToRefresh(
            isRefreshing = state.appsRefreshing,
            pullToRefreshState = pullToRefreshState,
            onRefresh = onRefresh,
            refreshTexts = refreshTexts,
            modifier =
                Modifier.fillMaxWidth()
                    .weight(1f)
                    .glassPanel(listShape, shadowAlpha = 0.05f)
                    .clip(listShape),
        ) {
          LazyColumn(
              state = listState,
              modifier = Modifier.fillMaxSize().then(scrollModifiers),
              contentPadding = PaddingValues(bottom = bottomPadding + 28.dp),
              verticalArrangement = Arrangement.spacedBy(0.dp),
              overscrollEffect = null,
          ) {
            if (filtered.isEmpty()) {
              item { EmptyText(state.appsLoadError ?: "没有找到应用") }
            } else {
              itemsIndexed(
                  filtered,
                  key = { _, app -> app.packageName },
                  contentType = { _, app ->
                    when {
                      app.isMissing -> "missing"
                      app.isEnabled -> "enabled"
                      app.isConfigured -> "configured"
                      else -> "unconfigured"
                    }
                  },
              ) { index, app ->
                AppListItem(
                    app = app,
                    selected = app.packageName in selectedPackages,
                    selectionMode = selectedPackages.isNotEmpty(),
                    showDivider = index != filtered.lastIndex,
                    onClick = { onOpenApp(app) },
                    onLongPress = { onLongPressApp(app) },
                )
              }
            }
          }
        }
      }
    }
  }
}
