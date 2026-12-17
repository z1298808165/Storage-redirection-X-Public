package org.srx.manager.ui.screen

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.menu.couiMenuAnchor
import com.itos.coui.menu.rememberCouiMenuAnchor
import kotlin.math.roundToInt
import org.srx.manager.CenteredDialog
import org.srx.manager.EmptyText
import org.srx.manager.GlassCard
import org.srx.manager.RoundIconAction
import org.srx.manager.SrxDialogButton
import org.srx.manager.SrxDialogButtonRole
import org.srx.manager.SrxInlineToggleIcon
import org.srx.manager.SrxProgressivePage
import org.srx.manager.data.FileMonitorFilters
import org.srx.manager.data.InstalledApp
import org.srx.manager.data.LogEntry
import org.srx.manager.data.buildMonitorLogSessions
import org.srx.manager.data.packageUser
import org.srx.manager.glassSurfaceColor
import org.srx.manager.rememberSrxLazyListOverscrollEffect
import org.srx.manager.root.isSafePackageName
import org.srx.manager.ui.AppUiState
import org.srx.manager.ui.component.AppIconImage
import org.srx.manager.ui.component.SrxSearchField
import org.srx.manager.ui.coui.CouiInlineLoadingRow
import org.srx.manager.ui.theme.SrxIcon
import org.srx.manager.ui.theme.SrxText as Text
import org.srx.manager.ui.theme.SrxThemeIcon
import org.srx.manager.ui.theme.isSrxDarkTheme
import org.srx.manager.ui.theme.isSrxLiquidGlassEnabled
import org.srx.manager.ui.theme.isSrxThemeCoui
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
internal fun LogsScreen(
    state: AppUiState,
    logs: List<LogEntry>,
    apps: List<InstalledApp>,
    listState: LazyListState,
    bottomPadding: Dp,
    groupedByApp: Boolean,
    onSetGrouped: (Boolean) -> Unit,
    showRawEntries: Boolean,
    onSetShowRawEntries: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onOpenApp: (InstalledApp) -> Unit,
    onSaveFilters: (FileMonitorFilters, Boolean) -> Unit,
) {
  var query by remember { mutableStateOf("") }
  var confirmClear by remember { mutableStateOf(false) }
  var showFilters by remember { mutableStateOf(false) }
  var showFullTime by rememberSaveable { mutableStateOf(false) }
  val appsByPackage = remember(apps) { apps.associateBy { it.userId to it.packageName } }
  val filtered =
      remember(logs, query, appsByPackage, state.selectedUser) {
        val q = query.trim().lowercase()
        if (q.isBlank()) logs
        else
            logs.filter {
              val resolvedLabel =
                  appsByPackage[
                          it.packageUser(it.packageName, state.selectedUser) to it.packageName]
                      ?.label
                      .orEmpty()
              listOf(
                      it.label,
                      resolvedLabel,
                      it.packageName,
                      it.processPackage,
                      it.callerPackage,
                      it.watchPackage,
                      it.eventRole,
                      it.correlationId,
                      it.observerPackage,
                      it.observationCount.toString(),
                      it.operation,
                      it.operationIntent,
                      it.action,
                      it.errorText,
                      it.path,
                      it.landingPath,
                      it.fromPath,
                      it.backendPath,
                  )
                  .any { value -> value.lowercase().contains(q) }
            }
      }
  val appLogGroups =
      remember(logs, appsByPackage, state.selectedUser) {
        groupAppLogs(logs, state.selectedUser, appsByPackage)
      }
  val visibleGroups =
      remember(appLogGroups, appsByPackage, query) {
        val q = query.trim()
        appLogGroups.filter { group ->
          group.packageName.contains(q, ignoreCase = true) ||
              appsByPackage[group.userId to group.packageName]
                  ?.label
                  ?.contains(q, ignoreCase = true) == true
        }
      }
  var detailKey by remember { mutableStateOf<Pair<String, String>?>(null) }
  val detailGroup = appLogGroups.firstOrNull { (it.userId to it.packageName) == detailKey }
  var detailQuery by remember { mutableStateOf("") }
  // 视图模式三态整体持久化在 DataStore（随 prefs 流下发，切换写回）：
  // showRawEntries 曾是 rememberSaveable，挺不过切页，每次进监视页都回到合并视图
  // （2026-12-06 用户要求持久保存、默认逐条）。合并视图为默认的时代注释：同应用
  // 同路径同操作的相邻活动折成一行（×N 徽章，展开看成员）。
  // 合并视图隐藏「未证实落地」的 eBPF 观察行（attemptOnly）：既无内核真实
  // 返回也无磁盘实据的宿主直写记录只添乱（2026-12-06 用户拍板），完整逐条模式
  // 保留全量可查。
  val mergedVisible = remember(filtered) { filtered.filterNot { it.attemptOnly } }
  val hiddenAttemptOnly = filtered.size - mergedVisible.size
  // 明细视图的会话归并在搜索过滤之后做：搜索命中若干条时，会话只覆盖命中的部分。
  val flatSessions =
      remember(mergedVisible, appsByPackage, state.selectedUser) {
        buildMonitorLogSessions(
            mergedVisible,
            appKeyResolver = { it.aggregateGroupKey(appsByPackage, state.selectedUser) },
        )
      }
  // 只在页面首次出现时回到顶部。停留期间的自动刷新绝不能滚回去——用户可能正
  // 在看下面的记录，滚回顶部等于把阅读位置抢走。下拉刷新本身就发生在顶部，无需处理。
  LaunchedEffect(Unit) { listState.scrollToItem(0) }
  // 同一批日志里可能存在内容完全相同的条目，按出现次数补一个序号使 key 唯一。
  // 该序号只取决于条目自身内容，插入新日志不会改变已有条目的 key。
  val logEntryKeys = remember(filtered) { buildLogEntryKeys(filtered) }
  val pullToRefreshState = rememberPullToRefreshState()
  val refreshTexts = listOf("下拉刷新", "释放刷新", "正在刷新", "刷新完成")
  val overscrollEffect = rememberSrxLazyListOverscrollEffect()
  SrxProgressivePage(
      title = "文件监视",
      actions = {
        if (isSrxThemeCoui()) {
          RoundIconAction(
              SrxIcon.Refresh,
              "刷新文件监视记录",
              onRefresh,
              enabled = !state.logsRefreshing,
          )
        }
        RoundIconAction(
            SrxIcon.Tune,
            "文件监视过滤",
            { showFilters = true },
        )
        RoundIconAction(
            SrxIcon.Delete,
            "清空文件监视记录",
            { confirmClear = true },
            danger = true,
        )
      },
  ) { pageModifier, innerPadding, scrollModifiers ->
    Column(modifier = pageModifier.padding(horizontal = 16.dp)) {
      Spacer(Modifier.height(innerPadding.calculateTopPadding() + 14.dp))
      // 视图是三态（按应用 / 会话合并 / 完整逐条）：入口收进搜索框右侧的下拉箭头，
      // 点开走项目统一的锚定选项菜单（SrxAnchoredOptionMenu，与应用列表「U0」切换器、
      // 主题风格下拉同源的弹层材质）。先前两个独立图标并排在 trailing 的单个 Box 槽里
      // 会完全重叠（后画的盖住先画的，按应用视图入口不可达，2026-12-06 实测）；改成
      // Row 后聚合模式下 Notes 图标又不起作用（groupedByApp 优先），分段控件占一整行
      // 也被否了——单图标 + 三选项下拉是唯一同时满足「三态显式、不占额外行、语义干净」的形态。
      var viewMenuExpanded by remember { mutableStateOf(false) }
      var viewMenuBounds by remember { mutableStateOf<androidx.compose.ui.unit.IntRect?>(null) }
      val couiMenuAnchor = rememberCouiMenuAnchor(16.dp)
      val viewOptions = listOf(0 to "按应用", 1 to "合并", 2 to "逐条")
      val currentViewIndex =
          when {
            groupedByApp -> 0
            showRawEntries -> 2
            else -> 1
          }
      SrxSearchField(
          query,
          { query = it },
          if (groupedByApp) "搜索应用名或包名" else "搜索应用名、包名或路径",
          trailing = {
            Box(
                modifier =
                    Modifier.onGloballyPositioned { coordinates ->
                          val bounds = coordinates.boundsInWindow()
                          viewMenuBounds =
                              androidx.compose.ui.unit.IntRect(
                                  bounds.left.roundToInt(),
                                  bounds.top.roundToInt(),
                                  bounds.right.roundToInt(),
                                  bounds.bottom.roundToInt(),
                              )
                        }
                        .then(
                            if (isSrxThemeCoui()) Modifier.couiMenuAnchor(couiMenuAnchor)
                            else Modifier
                        ),
            ) {
              SrxInlineToggleIcon(
                  icon = SrxIcon.Popup,
                  contentDescription = "切换视图",
                  active = groupedByApp,
                  onClick = { viewMenuExpanded = true },
              )
              SrxAnchoredOptionMenu(
                  expanded = viewMenuExpanded,
                  onDismiss = { viewMenuExpanded = false },
                  options = viewOptions,
                  selected = currentViewIndex,
                  onSelect = { index ->
                    when (index) {
                      0 -> onSetGrouped(true)
                      2 -> {
                        onSetGrouped(false)
                        onSetShowRawEntries(true)
                      }
                      else -> {
                        onSetGrouped(false)
                        onSetShowRawEntries(false)
                      }
                    }
                  },
                  bounds = viewMenuBounds,
                  couiAnchor = couiMenuAnchor,
              )
            }
          },
      )
      Spacer(Modifier.height(10.dp))
      Text(
          text =
              when {
                query.isNotBlank() && !groupedByApp && !showRawEntries ->
                    "匹配 ${mergedVisible.size} / ${logs.size} 条 · 合并为 ${flatSessions.size} 条"
                query.isNotBlank() -> "匹配 ${filtered.size} / ${logs.size} 条"
                !groupedByApp && !showRawEntries -> "共 ${logs.size} 条 · 合并为 ${flatSessions.size} 条"
                else -> "共 ${logs.size} 条"
              } +
                  if (hiddenAttemptOnly > 0 && !showRawEntries && !groupedByApp) {
                    " · 隐藏 ${hiddenAttemptOnly} 条未证实落地记录"
                  } else {
                    ""
                  },
          modifier = Modifier.fillMaxWidth(),
          color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
          fontSize = 11.sp,
          textAlign = TextAlign.End,
      )
      Spacer(Modifier.height(12.dp))
      if (isSrxThemeCoui() && state.logsRefreshing) {
        CouiInlineLoadingRow(
            text = "正在刷新文件监视记录",
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        )
        Spacer(Modifier.height(8.dp))
      }
      val logsList: @Composable (Modifier) -> Unit = { listModifier ->
        LazyColumn(
            state = listState,
            // 快速滑到首/尾时给一次触感确认（官方 scrollEndHaptic），不再自己监听边界。
            modifier = listModifier.then(scrollModifiers).scrollEndHaptic(),
            contentPadding = PaddingValues(bottom = bottomPadding + 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            overscrollEffect = overscrollEffect,
        ) {
          if (
              if (groupedByApp) {
                visibleGroups.isEmpty()
              } else if (showRawEntries) {
                filtered.isEmpty()
              } else {
                flatSessions.isEmpty()
              }
          ) {
            item { EmptyText(if (query.isBlank()) "暂无文件操作记录" else "没有匹配的日志") }
          } else if (groupedByApp) {
            items(visibleGroups, key = { "${it.userId}:${it.packageName}" }) { group ->
              GroupedAppCard(
                  group = group,
                  appsByPackage = appsByPackage,
                  onOpen = {
                    detailQuery = ""
                    detailKey = group.userId to group.packageName
                  },
              )
            }
          } else if (showRawEntries) {
            itemsIndexed(
                filtered,
                // key 不能包含列表下标：日志是最新在前，新增一条会让其后所有条目的下标
                // 位移，等价于全部 key 变化，导致整列表重建、item 内的展开状态丢失、
                // 复用失效。这里按位置取「内容指纹 + 同内容第几次出现」的序号，既保证唯一，
                // 又不受插入位置影响。
                key = { index, _ -> logEntryKeys[index] },
                contentType = { _, entry -> if (entry.ok) "success" else "error" },
            ) { _, entry ->
              val app =
                  if (entry.isModuleExportRecord) null
                  else
                      appsByPackage[
                          entry.packageUser(entry.packageName, state.selectedUser) to
                              entry.packageName]
                          ?: appsByPackage[
                              entry.packageUser(entry.callerPackage, state.selectedUser) to
                                  entry.callerPackage]
                          ?: appsByPackage[
                              entry.packageUser(entry.watchPackage, state.selectedUser) to
                                  entry.watchPackage]
              LogCard(
                  entry = entry,
                  userId = entry.packageUser(entry.packageName, state.selectedUser),
                  app = app,
                  showFullTime = showFullTime,
                  onToggleTime = { showFullTime = !showFullTime },
                  onOpenApp = onOpenApp,
              )
            }
          } else {
            items(flatSessions, key = { it.contentKey() }) { session ->
              // 会话的 appKey 由 aggregateGroupKey 解析而来，本身就是 appsByPackage 的键形状，
              // 直接用会话键查表；不要拿 appKey.first（userId）去调 packageUser——
              // 那个参数是包名，传错会让多用户记录查不到应用、图标缺失。
              val app =
                  if (session.latestEntry.isModuleExportRecord) null
                  else appsByPackage[session.appKey]
              // 内联合并：普通行 + ×N 徽章，展开看成员明细；单条记录就是普通 LogCard。
              LogCard(
                  entry = session.latestEntry,
                  userId = session.appKey.first,
                  app = app,
                  showFullTime = showFullTime,
                  onToggleTime = { showFullTime = !showFullTime },
                  onOpenApp = onOpenApp,
                  mergeCount = session.count,
                  members = session.entries,
              )
            }
          }
        }
      }
      if (isSrxThemeCoui()) {
        logsList(Modifier.fillMaxWidth().weight(1f))
      } else {
        PullToRefresh(
            isRefreshing = state.logsRefreshing,
            pullToRefreshState = pullToRefreshState,
            onRefresh = onRefresh,
            refreshTexts = refreshTexts,
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
          logsList(Modifier.fillMaxSize())
        }
      }
    }
    CenteredDialog(
        title = "清空文件监视记录",
        summary = "确认清空当前文件监视记录？此操作会清空模块日志文件。",
        show = confirmClear,
        onDismiss = { confirmClear = false },
        actions =
            listOf(
                SrxDialogButton("取消", { confirmClear = false }),
                SrxDialogButton(
                    "清空",
                    {
                      confirmClear = false
                      onClear()
                    },
                    SrxDialogButtonRole.Danger,
                ),
            ),
    )
    AppLogsDialog(
        group = detailGroup,
        appsByPackage = appsByPackage,
        query = detailQuery,
        onQueryChange = { detailQuery = it },
        showFullTime = showFullTime,
        onToggleTime = { showFullTime = !showFullTime },
        onOpenApp = onOpenApp,
        onDismiss = { detailKey = null },
    )
    FileMonitorFilterDialog(
        show = showFilters,
        filters = state.fileMonitorFilters,
        autoSave = state.dashboard.globalConfig.appConfigAutoSave,
        onDismiss = { showFilters = false },
        onSave = { filters, silent ->
          if (!silent) showFilters = false
          onSaveFilters(filters, silent)
        },
    )
  }
}

@Composable
private fun LogCard(
    userId: String,
    entry: LogEntry,
    app: InstalledApp?,
    showFullTime: Boolean,
    onToggleTime: () -> Unit,
    onOpenApp: (InstalledApp) -> Unit,
    /** 内联合并：>1 时行尾显示 ×N 徽章，展开后渲染 [members] 里的其余成员。 */
    mergeCount: Int = 1,
    /** 与 [entry] 同键的成员列表（最新在前，首个即 [entry] 自身）。 */
    members: List<LogEntry> = emptyList(),
) {
  val context = LocalContext.current
  var expanded by
      remember(entry.timestamp, entry.packageName, entry.path, entry.landingPath) {
        mutableStateOf(false)
      }
  val isFilesystemObservation = entry.eventRole == "observation"
  val isMediaProviderFallback = entry.identifyMethod == "media_provider_fallback"
  val hasAttributedCaller = isAttributedFilesystemObservation(entry)
  val unverifiedResult = entry.resultGroup == "unverified:observation"
  val hasMoreMembers = mergeCount > 1 && members.size > 1
  val displayName =
      when {
        entry.isModuleExportRecord -> entry.label.ifBlank { "存储重定向X" }
        hasAttributedCaller -> app?.label ?: entry.packageName
        isFilesystemObservation -> "文件系统观察"
        else ->
            app?.label
                ?: entry.label.takeIf { it.isNotBlank() && it != entry.packageName }
                ?: entry.packageName.ifBlank { "未知应用" }
      }
  val openTarget =
      if (
          entry.isModuleExportRecord ||
              (isFilesystemObservation && !hasAttributedCaller) ||
              isMediaProviderFallback
      ) {
        null
      } else {
        app ?: entry.toInstalledAppOrNull(displayName, userId)
      }
  val summary = logEntrySummary(entry)
  val primaryPath = logEntryPrimaryPath(entry)
  val requestPath = logEntryRequestPath(entry)
  val actualPath = entry.backendPath
  val canExpand =
      summary.isNotBlank() ||
          primaryPath.length > 48 ||
          requestPath.isNotBlank() ||
          actualPath.isNotBlank() ||
          (!entry.ok && entry.errorText.isNotBlank()) ||
          unverifiedResult ||
          hasMoreMembers
  GlassCard(
      modifier = Modifier,
      // 横向 16dp 与其他卡片一致；纵向 8dp。首行只有 34dp 图标 + 单行标题，
      // 卡片自身的上下留白 + 图标比文字高出的部分会叠成一条空白带，
      // 所以这里比常规卡片再紧一档。
      insideMargin = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
      shadowAlpha = 0f,
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          // 右侧三件套（操作类型 / 时间 / 展开）统一 10dp 间距：之前用 8dp，
          // 但展开按钮外层是 48dp 触控框、视觉圆只有 24dp，左右各 12dp 的空白
          // 全算进了间距，于是"时间↔展开"看起来比"类型↔时间"宽一倍多。
          horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        LogAppIdentityAction(
            app = openTarget,
            displayName = displayName,
            modifier = Modifier.weight(1f),
            onOpenApp = onOpenApp,
        )
        LogOperationBadge(
            operation = entry.operation,
            filterOperation = entry.filterOperation,
            ok = entry.ok,
            onCopy = { value ->
              val clipboard =
                  context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
              clipboard.setPrimaryClip(ClipData.newPlainText("操作规则", value))
              Toast.makeText(context, "已复制操作规则：$value", Toast.LENGTH_SHORT).show()
            },
            unverified = unverifiedResult,
        )
        if (mergeCount > 1) {
          Text(
              "×$mergeCount",
              color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
              fontSize = 11.sp,
              fontWeight = FontWeight.Bold,
          )
        }
        LogTimeText(
            text = formatLogEntryTime(entry, showFullTime),
            showFullTime = showFullTime,
            onClick = onToggleTime,
        )
        PathExpandButton(
            expanded = expanded,
            enabled = canExpand,
            onClick = { expanded = !expanded },
        )
      }
      if (summary.isNotBlank()) {
        Text(
            summary,
            maxLines = if (expanded) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
      }
      SelectionContainer {
        Text(
            primaryPath.ifBlank { "未解析到路径" },
            maxLines = if (expanded) Int.MAX_VALUE else 2,
            overflow = TextOverflow.Ellipsis,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
      }
      if (expanded && actualPath.isNotBlank() && actualPath != primaryPath) {
        SelectionContainer {
          Text(
              "实际路径：$actualPath",
              color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
              fontSize = 12.sp,
              lineHeight = 16.sp,
              maxLines = 3,
              overflow = TextOverflow.Ellipsis,
          )
        }
      }
      if (expanded && requestPath.isNotBlank() && requestPath != primaryPath) {
        SelectionContainer {
          Text(
              "请求路径：$requestPath",
              color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
              fontSize = 12.sp,
              lineHeight = 16.sp,
              maxLines = 3,
              overflow = TextOverflow.Ellipsis,
          )
        }
      }
      if (expanded && !entry.ok && entry.errorText.isNotBlank()) {
        Text(
            entry.errorText,
            color = MiuixTheme.colorScheme.error,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Bold,
        )
      }
      if (expanded && unverifiedResult) {
        Text(
            "eBPF 观察为调用入口记录：已发起该调用，落盘结果未确认，不代表执行成功。",
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
      }
      if (expanded && hasMoreMembers) {
        // 内联合并的成员明细：同键的其余记录逐条渲染，一条不少；
        // 首个成员就是代表行自身，跳过避免重复。
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          members.drop(1).forEach { member ->
            LogCard(
                entry = member,
                userId = userId,
                app = app,
                showFullTime = showFullTime,
                onToggleTime = onToggleTime,
                onOpenApp = onOpenApp,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun LogAppIdentityAction(
    app: InstalledApp?,
    displayName: String,
    modifier: Modifier = Modifier,
    onOpenApp: (InstalledApp) -> Unit,
) {
  Row(
      modifier =
          modifier.clip(RoundedCornerShape(12.dp)).clickable(enabled = app != null) {
            app?.let(onOpenApp)
          },
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    AppIconImage(
        appInfo = app?.appInfo,
        label = displayName,
        // 这里刻意比配置页的行（SrxRowMetrics.iconSize，Miuix 30dp）大一号：
        // 日志卡片首行是"图标 + 单行应用名"，图标稍大才能撑住这一行的视觉重量。
        modifier = Modifier.size(34.dp),
    )
    Text(
        text = displayName,
        modifier = Modifier.weight(1f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        fontWeight = FontWeight.Black,
        fontSize = 15.sp,
    )
  }
}

internal fun LogEntry.toInstalledAppOrNull(displayName: String, userId: String): InstalledApp? {
  val targetPackage = packageName.takeIf(::isSafePackageName) ?: return null
  return InstalledApp(
      packageName = targetPackage,
      userId = userId,
      label = displayName.ifBlank { targetPackage },
      isSystem = false,
      appInfo = null,
      isInstalled = false,
  )
}

internal fun formatLogEntryTime(entry: LogEntry, showFullTime: Boolean): String {
  if (!showFullTime) return entry.timeText.ifBlank { "--:--" }
  val timestamp = entry.timestamp.replace('T', ' ')
  return when {
    timestamp.length >= 16 -> timestamp.substring(0, 16)
    timestamp.isNotBlank() -> timestamp
    else -> entry.timeText.ifBlank { "--:--" }
  }
}

internal fun logEntryPrimaryPath(entry: LogEntry): String {
  val backend = entry.backendPath
  if (
      backend.isNotBlank() &&
          entry.source in setOf("sandbox_path", "redirect_root", "fuse_redirect")
  ) {
    return backend
  }
  return entry.path.ifBlank { entry.landingPath }
}

internal fun logEntryRequestPath(entry: LogEntry): String =
    entry.fromPath.ifBlank {
      if (entry.backendPath.isNotBlank()) entry.landingPath.ifBlank { entry.path } else ""
    }

@Composable
private fun LogTimeText(
    text: String,
    showFullTime: Boolean,
    onClick: () -> Unit,
) {
  Text(
      text = text,
      modifier =
          Modifier.clip(RoundedCornerShape(8.dp))
              .clickable(onClick = onClick)
              .padding(horizontal = 2.dp, vertical = 2.dp),
      color =
          if (showFullTime) {
            MiuixTheme.colorScheme.onSurface
          } else {
            MiuixTheme.colorScheme.onSurfaceVariantSummary
          },
      fontSize = 12.sp,
      lineHeight = 14.sp,
      maxLines = 1,
  )
}

internal fun isAttributedFilesystemObservation(entry: LogEntry): Boolean {
  val method = entry.identifyMethod
  val packageShape = entry.packageName.isSinglePackageName()
  // eBPF 后端：记录的包名是 uid→唯一包解析出的**真实写盘者**（reliability=high），
  // 即使落在中间层（媒体存储写 .thumbnails/.nomedia、外部存储器代写 SAF 导出），
  // 也应显示该应用名而不是「文件系统观察」——这是内核层实际执行者的直接证据。
  val ebpfAttributed =
      entry.eventRole == "observation" && method in setOf("ebpf_uid", "executor") && packageShape
  val legacyAttributed =
      entry.eventRole == "observation" &&
          (entry.source == "path_mapping" && method == "daemon_inotify" ||
              method in
                  setOf(
                      "provider_open",
                      "saf_provider",
                      "public_path_package",
                      "path_owner",
                      "owner_uid",
                  )) &&
          packageShape &&
          // 旧链路：中间层代写时显示中间层会误导真实来源（issue #2），维持拦截。
          !entry.packageName.isIntermediateLogPackage()
  return ebpfAttributed || legacyAttributed
}

internal fun logEntrySummary(entry: LogEntry): String {
  if (entry.isModuleExportRecord) return "存储重定向X · ${entry.action.ifBlank { "模块导出" }}"
  val parts = mutableListOf<String>()
  if (entry.operationIntent.isNotBlank()) parts += monitorIntentLabel(entry.operationIntent)
  // passthrough 是大多数，不显示以免淹没真正走了规则的记录。
  when (entry.decision) {
    "redirect" -> parts += "已重定向"
    "deny" -> parts += "已拦截"
    "rule_miss" -> parts += "规则未命中"
    else -> Unit
  }
  val process = entry.processPackage.takeIf { it.isNotBlank() && it != "-" }
  val caller = entry.callerPackage.takeIf { it.isNotBlank() && it != "-" }
  val watch = entry.watchPackage.takeIf { it.isNotBlank() && it != "-" }
  val method = logIdentifyMethodText(entry.identifyMethod)
  val hasAttributedCaller = isAttributedFilesystemObservation(entry)
  when {
    hasAttributedCaller -> {
      val subject =
          if (entry.identifyMethod in setOf("provider_open", "provider_mkdir", "saf_provider"))
              "调用方"
          else "源应用"
      val attribution =
          if (entry.identifyMethod in setOf("provider_open", "provider_mkdir", "saf_provider"))
              "路径提示关联"
          else method
      parts += "$subject ${entry.packageName}（$attribution）"
      if (watch != null && watch != process && !watch.isIntermediateLogPackage()) {
        parts += "监视上下文 $watch"
      }
    }
    entry.eventRole == "observation" -> {
      val observer = entry.observerPackage.takeIf { it.isNotBlank() && it != "-" }
      if (process != null) {
        parts += "文件系统观察 · 落盘进程 $process" + method.parenthesized()
      } else {
        parts += "文件系统观察" + method.parenthesized()
      }
      if (observer != null && observer != process) parts += "观察器 $observer"
      if (watch != null && watch != process && !watch.isIntermediateLogPackage()) {
        parts += "监视上下文 $watch"
      }
      if (entry.correlationId.isNotBlank()) parts += "关联 ${entry.correlationId}"
      if (entry.identifyMethod == "media_provider_fallback") {
        parts += "调用方未从文件系统事件中获得"
      }
    }
    caller != null &&
        caller != process &&
        caller.isSinglePackageName() &&
        !caller.isIntermediateLogPackage() -> parts += "调用方 $caller" + method.parenthesized()
    caller != null && caller != process -> parts += "候选应用 $caller" + method.parenthesized()
    entry.identifyMethod == "media_provider_fallback" -> {
      if (process != null) parts += "落盘进程 $process" + method.parenthesized()
      if (watch != null && watch != process && !watch.isIntermediateLogPackage()) {
        parts += "监视上下文 $watch"
      }
      parts += "调用方未从文件系统事件中获得"
    }
    entry.identifyMethod == "watch_package" &&
        watch != null &&
        watch != process &&
        !watch.isIntermediateLogPackage() -> parts += "监视应用 $watch" + method.parenthesized()
    process != null -> parts += "进程 $process" + method.parenthesized()
    method.isNotBlank() -> parts += method
  }
  val decision = logDecisionText(entry.decision)
  if (decision.isNotBlank()) parts += decision
  val reliability = logReliabilityText(entry.identifyReliability)
  if (reliability.isNotBlank()) parts += "可靠性 $reliability"
  if (entry.observationCount > 0) {
    val observer = entry.observerPackage.takeIf { it.isNotBlank() }
    parts +=
        if (observer == null) {
          "已关联文件系统观察 ${entry.observationCount} 条"
        } else {
          "已关联文件系统观察 ${entry.observationCount} 条（$observer）"
        }
  }
  return parts.joinToString(" · ")
}

internal fun logDecisionText(decision: String): String =
    when (decision) {
      "redirect" -> "已按规则重定向"
      "allow" -> "命中放行规则"
      "deny" -> "被规则拦截（只读）"
      "rule_miss" -> "路径在规则范围内但未重定向"
      "passthrough" -> "未配置规则"
      else -> ""
    }

internal fun String.parenthesized(): String = if (isBlank()) "" else "（$this）"

internal fun String.isSinglePackageName(): Boolean =
    all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '-' } && contains('.')

/** 日志条目的内容指纹，用于 LazyColumn 的稳定 key，不含列表位置信息。 */
internal fun LogEntry.contentKey(): String =
    "$timestamp|$processPackage|$callerPackage|$packageName|$eventRole|$correlationId|$observationCount|$operation|$path|$ok"

/**
 * 按位置为一批条目生成 LazyColumn 的 key：内容指纹 + 「同内容第几次出现」的序号。
 * - 指纹不含 callerPid：同一秒内同一应用对同一路径开两个 fd，两条记录的指纹完全相同。
 * - 只靠指纹会让两个 item 撞 key，LazyColumn 抛 IllegalArgumentException 把应用带崩。
 * - 序号取自同一批列表内的相对顺序，因此插入新日志不会改动已有条目的 key。
 */
internal fun buildLogEntryKeys(entries: List<LogEntry>): List<String> {
  val seen = HashMap<String, Int>(entries.size)
  return entries.map { entry ->
    val base = entry.contentKey()
    val ordinal = seen.getOrDefault(base, 0)
    seen[base] = ordinal + 1
    if (ordinal == 0) base else "$base#$ordinal"
  }
}

/**
 * 聚合视图的分组键：必须是应用包名，不能是落盘进程名。
 * - 落盘进程常是 `包名:子进程`（如 IDM 的 `…:DownloadService`），进程名不是包名。
 * - 拿进程名当键会让 `appsByPackage` 查不到应用：卡片只能显示进程名、没有图标。
 * - 同一应用的主进程与子进程记录也会裂成两组。
 * - 这里与明细卡片的身份解析同序（显示包名 → 调用方 → 监视包名），再补「落盘进程去 `:子进程`」。
 * - 都查不到时先按 [ProcessPackageNameAliases] 把已知进程名归一到承载包再试， 仍查不到才退回记录自己的显示包名；「未知来源」这类非应用身份仍能成组、不与他组合并。
 */
internal fun LogEntry.aggregateGroupKey(
    appsByPackage: Map<Pair<String, String>, InstalledApp>,
    selectedUser: String,
): Pair<String, String> {
  val writer = processPackage.substringBefore(':')
  val rawIdentities = listOf(packageName, callerPackage, watchPackage, writer)
  for (pkg in rawIdentities) {
    if (pkg.isBlank() || pkg == "-") continue
    val key = packageUser(pkg, selectedUser) to pkg
    if (key in appsByPackage) return key
  }
  for (pkg in rawIdentities.flatMap { ProcessPackageNameAliases[it].orEmpty() }) {
    val key = packageUser(pkg, selectedUser) to pkg
    if (key in appsByPackage) return key
  }
  val pkg = packageName.ifBlank { writer }
  return packageUser(pkg, selectedUser) to pkg
}

/**
 * 系统进程名 → 实际承载包：部分系统服务的落盘身份是进程名而非包名，聚合键拿 进程名查已装清单永远不命中，同一应用会裂成两张卡（2026-12-06 ishtar 日志实证：
 * MediaProvider 的 `com.android.providers.media.module` 请求行与 `android.process.media` executor
 * 观察行各成一组）。 映射只在承载包确实已装时替换，未装退回原兜底键。 候选顺序：AOSP module → GMS module → 旧形态单包。
 */
private val ProcessPackageNameAliases =
    mapOf(
        "android.process.media" to
            listOf(
                "com.android.providers.media.module",
                "com.google.android.providers.media.module",
                "com.android.providers.media",
            ),
    )

private fun String.isIntermediateLogPackage(): Boolean =
    this == "com.google.android.providers.media.module" ||
        this == "com.android.providers.media.module" ||
        this == "com.android.providers.media" ||
        this == "com.android.providers.downloads" ||
        this == "com.android.providers.downloads.ui" ||
        this == "com.android.externalstorage" ||
        this == "com.android.mtp" ||
        contains(".documentsui") ||
        contains("photopicker") ||
        contains("mediapicker")

internal fun logIdentifyMethodText(method: String): String =
    when (method) {
      "caller" -> "直接调用方"
      "recent_caller" -> "近期调用方"
      "recent_private_caller" -> "近期私有路径调用方"
      "recent_private_owner" -> "近期私有路径归属"
      "path_owner" -> "路径归属"
      "path_config" -> "路径配置"
      "daemon_inotify" -> "外部 inotify"
      "path_hint" -> "路径推断"
      "stack" -> "堆栈推断"
      "owner_uid" -> "文件属主"
      "download_owner" -> "下载记录"
      "query_access" -> "媒体查询记录"
      "public_path_package" -> "隐藏路径中的应用包名"
      "ebpf_uid" -> "eBPF 归属"
      "executor" -> "执行者"
      "module_export" -> "模块导出记录"
      "provider_mkdir" -> "Provider 目录创建请求"
      "provider_open" -> "Provider 打开请求"
      "mount_prep" -> "挂载准备"
      "media_provider_fallback" -> "MediaProvider 回退"
      "thread_name" -> "线程名"
      "java_stack" -> "Java 栈推断"
      "shared_uid" -> "共享 UID 回退"
      "unknown" -> "来源未知"
      else -> method
    }

internal fun logReliabilityText(reliability: String): String =
    when (reliability) {
      "high" -> "高"
      "medium" -> "中"
      "fallback" -> "回退"
      "none" -> "未知"
      else -> reliability
    }

@Composable
private fun PathExpandButton(expanded: Boolean, enabled: Boolean, onClick: () -> Unit) {
  Box(
      modifier =
          // 触控区不再用 48dp 外框：那会让这枚按钮比视觉圆宽一倍，右侧三件套的间距
          // 全被撑歪，而且圆点离卡片右边缘还有 12dp 空白，和下方路径文本对不齐。
          // 这里宽度收到与视觉圆一致的 24dp，高度留 32dp 兼顾纵向命中。
          Modifier.size(width = 24.dp, height = 32.dp)
              .clickable(
                  enabled = enabled,
                  interactionSource = null,
                  indication = null,
                  onClick = onClick,
              ),
      contentAlignment = Alignment.Center,
  ) {
    PathExpandButtonSurface(expanded = expanded, enabled = enabled)
  }
}

@Composable
private fun PathExpandButtonSurface(expanded: Boolean, enabled: Boolean) {
  Box(
      modifier =
          Modifier.size(24.dp)
              .clip(CircleShape)
              .background(
                  if (enabled && isSrxLiquidGlassEnabled()) glassSurfaceColor(0.5f)
                  else Color.Transparent,
                  CircleShape,
              ),
      contentAlignment = Alignment.Center,
  ) {
    SrxThemeIcon(
        // 展开/收起是纵向动作，必须用上下箭头：之前用 ChevronForward 再旋转 180°，
        // 视觉上就是"右箭头 / 左箭头"，与展开语义不符。
        icon = SrxIcon.ExpandMore,
        contentDescription = if (expanded) "收起详情" else "展开详情",
        tint =
            if (enabled) MiuixTheme.colorScheme.onSurface
            else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f),
        modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = if (expanded) 180f else 0f },
    )
  }
}

@Composable
private fun LogOperationBadge(
    operation: String,
    filterOperation: String,
    ok: Boolean,
    onCopy: (String) -> Unit,
    unverified: Boolean = false,
) {
  // 成功态跟强调色走：日志卡片上每行都有一枚绿徽章，和整体色调不搭。
  // 结果未确认的观察行（eBPF 入口探针）用中性灰——既不是成功也不是失败。
  val color =
      when {
        unverified -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        ok -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.error
      }
  val copyValue = filterOperation.ifBlank { operation }.ifBlank { "unknown" }
  Text(
      text = operation.ifBlank { "unknown" },
      modifier =
          Modifier.clip(RoundedCornerShape(7.dp))
              .background(color.copy(alpha = if (isSrxDarkTheme()) 0.14f else 0.2f))
              .clickable { onCopy(copyValue) }
              .padding(horizontal = 7.dp, vertical = 3.dp),
      color = color,
      fontSize = 10.sp,
      fontWeight = FontWeight.Black,
      lineHeight = 10.sp,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
  )
}

/** 聚合视图里的一个应用分组。 */
internal data class AppLogGroup(
    val userId: String,
    val packageName: String,
    val entries: List<LogEntry>,
) {
  val latestTimestamp: String
    get() = entries.firstOrNull()?.timestamp.orEmpty()
}

internal fun groupAppLogs(
    entries: List<LogEntry>,
    selectedUser: String,
    appsByPackage: Map<Pair<String, String>, InstalledApp>,
): List<AppLogGroup> =
    entries
        .groupBy { it.aggregateGroupKey(appsByPackage, selectedUser) }
        .map { (key, logs) -> AppLogGroup(key.first, key.second, logs) }
        .sortedByDescending { it.latestTimestamp }

/** 聚合视图里的应用卡片：图标 + 应用名 + 包名 + 记录数与最近时间，点击打开详情弹窗。 */
@Composable
private fun GroupedAppCard(
    group: AppLogGroup,
    appsByPackage: Map<Pair<String, String>, InstalledApp>,
    onOpen: () -> Unit,
) {
  val app = appsByPackage[group.userId to group.packageName]
  val label = app?.label ?: group.packageName.ifBlank { "未知应用" }
  val latest = group.latestTimestamp
  GlassCard(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onOpen() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      AppIconImage(appInfo = app?.appInfo, label = label, modifier = Modifier.size(40.dp))
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = label,
            color = MiuixTheme.colorScheme.onSurface,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "${group.packageName} · 用户 ${group.userId}",
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text =
                "${group.entries.size} 条记录" +
                    (if (latest.isNotBlank()) " · 最近 ${latest.takeLast(8)}" else ""),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 11.sp,
        )
      }
      SrxThemeIcon(
          icon = SrxIcon.ChevronForward,
          contentDescription = null,
          modifier =
              if (isSrxThemeCoui()) Modifier.size(width = 12.dp, height = 24.dp)
              else Modifier.size(16.dp),
          tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
      )
    }
  }
}

/** 某个应用的记录详情：固定高度，避免记录条数不同导致弹窗高度跳变。 */
@Composable
private fun AppLogsDialog(
    group: AppLogGroup?,
    appsByPackage: Map<Pair<String, String>, InstalledApp>,
    query: String,
    onQueryChange: (String) -> Unit,
    showFullTime: Boolean,
    onToggleTime: () -> Unit,
    onOpenApp: (InstalledApp) -> Unit,
    onDismiss: () -> Unit,
) {
  if (group == null) return
  val app = appsByPackage[group.userId to group.packageName]
  val label = app?.label ?: group.packageName.ifBlank { "未知应用" }
  val q = query.trim().lowercase()
  val entries =
      remember(group, q) {
        if (q.isBlank()) group.entries
        else
            group.entries.filter { entry ->
              listOf(entry.path, entry.landingPath, entry.fromPath, entry.backendPath).any {
                it.lowercase().contains(q)
              }
            }
      }
  val rowKeys = remember(entries) { buildLogEntryKeys(entries) }
  // 详情弹窗与明细视图同规：合并为默认，「完整逐条」走开关。
  var showRawEntries by remember { mutableStateOf(false) }
  // 与明细视图一致：合并视图隐藏无配对的 eBPF 观察行（attemptOnly）。
  val mergedEntries = remember(entries) { entries.filterNot { it.attemptOnly } }
  val sessions =
      remember(mergedEntries, group.userId, group.packageName) {
        buildMonitorLogSessions(
            mergedEntries,
            appKeyResolver = { group.userId to group.packageName },
        )
      }
  val coui = isSrxThemeCoui()
  // COUI 的 Dialog 标题和操作栏固定在滚动区外：改用原生标题承载应用名与记录数，
  // 避免自定义标题行随内容上滑；记录列表按卡片上限限高，保证不把整个内容挤成嵌套滚动。
  // Miuix 保持原设计：自定义标题栏（应用图标 + 关闭键）加固定 560dp 内容高度。
  val couiListHeight =
      (LocalConfiguration.current.screenHeightDp.dp * 0.45f).coerceIn(200.dp, 360.dp)
  CenteredDialog(
      show = true,
      title = if (coui) label else null,
      summary = if (coui) "${group.entries.size} 条记录" else null,
      onDismiss = onDismiss,
  ) {
    Column(
        modifier = Modifier.fillMaxWidth().then(if (coui) Modifier else Modifier.height(560.dp)),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      if (!coui) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          AppIconImage(appInfo = app?.appInfo, label = label, modifier = Modifier.size(32.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                color = MiuixTheme.colorScheme.onSurface,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Text(
                text = "${group.entries.size} 条记录",
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                fontSize = 11.sp,
            )
          }
          RoundIconAction(
              icon = SrxIcon.Close,
              contentDescription = "关闭",
              onClick = onDismiss,
              size = 32.dp,
              iconSize = 15.dp,
          )
        }
      }
      SrxSearchField(
          query,
          onQueryChange,
          "搜索路径",
          trailing = {
            SrxInlineToggleIcon(
                icon = SrxIcon.Notes,
                contentDescription = if (showRawEntries) "切换到合并视图" else "切换到完整逐条",
                active = showRawEntries,
                onClick = { showRawEntries = !showRawEntries },
            )
          },
      )
      LazyColumn(
          modifier =
              if (coui) Modifier.fillMaxWidth().height(couiListHeight) else Modifier.fillMaxSize(),
          verticalArrangement = Arrangement.spacedBy(10.dp),
          contentPadding = PaddingValues(bottom = 8.dp),
      ) {
        val empty = if (showRawEntries) entries.isEmpty() else sessions.isEmpty()
        if (empty) {
          item { EmptyText("没有匹配的记录") }
        } else if (showRawEntries) {
          itemsIndexed(entries, key = { index, _ -> rowKeys[index] }) { _, entry ->
            LogCard(
                userId = group.userId,
                entry = entry,
                app = app,
                showFullTime = showFullTime,
                onToggleTime = onToggleTime,
                onOpenApp = onOpenApp,
            )
          }
        } else {
          items(sessions, key = { it.contentKey() }) { session ->
            LogCard(
                entry = session.latestEntry,
                userId = group.userId,
                app = app,
                showFullTime = showFullTime,
                onToggleTime = onToggleTime,
                onOpenApp = onOpenApp,
                mergeCount = session.count,
                members = session.entries,
            )
          }
        }
      }
    }
  }
}
