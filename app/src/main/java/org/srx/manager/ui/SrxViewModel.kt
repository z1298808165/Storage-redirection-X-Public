package org.srx.manager.ui

import android.app.Application
import android.net.Uri
import android.os.RemoteException
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.srx.manager.BuildConfig
import org.srx.manager.data.AppConfig
import org.srx.manager.data.AppFilter
import org.srx.manager.data.BackupArchiveCodec
import org.srx.manager.data.BottomBarStyle
import org.srx.manager.data.ConfigTemplate
import org.srx.manager.data.DashboardState
import org.srx.manager.data.DiagnosticArchiveProgress
import org.srx.manager.data.DiagnosticExportResult
import org.srx.manager.data.FileMonitorFilters
import org.srx.manager.data.GlobalConfig
import org.srx.manager.data.InstalledApp
import org.srx.manager.data.InstalledVersions
import org.srx.manager.data.LogEntry
import org.srx.manager.data.PreferencesRepository
import org.srx.manager.data.SrxConfigNormalizer
import org.srx.manager.data.SrxRepository
import org.srx.manager.data.TopBarStyle
import org.srx.manager.data.UiColorSpec
import org.srx.manager.data.UiColorStyle
import org.srx.manager.data.UiPreferences
import org.srx.manager.data.UiThemeMode
import org.srx.manager.data.UiThemeStyle
import org.srx.manager.data.UpdateAvailability
import org.srx.manager.data.UpdateChannel
import org.srx.manager.data.UpdateChecker
import org.srx.manager.data.UserProfile
import org.srx.manager.data.packageUser
import org.srx.manager.root.RootShell
import org.srx.manager.root.isSafePackageName

private const val AppListLogTag = "SrxInventory"

/** 通用加载失败日志：`reportLoadFailure` 被多个操作共用，不挂具体功能 tag。 */
private const val LoadLogTag = "SrxViewModel"

/** 逐次退避间隔；长度即重试次数——加一次重试就在末尾补一个间隔，不用另设计数常量。 */
private val AppListRetryDelaysMs = longArrayOf(400, 1_200)

/** 单次尝试耗时超过该值就不再重试：慢失败（su 卡住、system_server 忙）退避后再来一遍也很难成功。 */
private const val AppListSkipRetryAfterMs = 5_000L

/** 沿 cause 链找真实异常类型时的最大深度，防止异常自引用死循环。 */
private const val MaxAppListCauseDepth = 8

/**
 * 只有「这一次没读到」类的失败值得重试：root 进程冷启动慢、连接超时、pipe 被打断、 Binder 进程被回收；服务端的 `check()` 校验（应用正在被安装卸载、用户清单刚好在变）
 * 抛的是 IllegalStateException，重读一次通常就正常。配置内容非法、用户身份不存在这类 错误重试也不会变好，但它们的代价只是多等 1.6 秒。
 *
 * 沿 cause 链判断：服务端异常经 Binder 回来时可能被包一层（`ParcelableException` 一类），真正的类型在 cause 里。 另外
 * `CancellationException` 本身就是 `IllegalStateException` 的子类，必须先排除，否则页面取消 会被当成瞬时失败反复重试。
 */
internal fun isTransientAppListError(error: Throwable): Boolean =
    generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }
        .take(MaxAppListCauseDepth)
        .any { cause ->
          cause !is CancellationException &&
              (cause is IOException || cause is RemoteException || cause is IllegalStateException)
        }

/**
 * 已经失败 [failures] 次（从 0 起）、本次失败耗时 [elapsedMs] 时，该等多久再重试；null 表示不再重试。
 *
 * 慢失败不重试：单次就可能耗掉 30 秒连接 + 30 秒读取，再叠两次会把"加载不出来"从 1 分钟拖到 3 分钟。
 */
internal fun appListRetryDelayMs(failures: Int, elapsedMs: Long): Long? =
    AppListRetryDelaysMs.getOrNull(failures)?.takeIf { elapsedMs <= AppListSkipRetryAfterMs }

data class AppUiState(
    val rootChecked: Boolean = false,
    val rootGranted: Boolean = false,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val busyMessage: String? = null,
    val busyProgress: Float? = null,
    val appsRefreshing: Boolean = false,
    val logsRefreshing: Boolean = false,
    val appsLoaded: Boolean = false,
    val appsLoadError: String? = null,
    val error: String? = null,
    val dashboard: DashboardState = DashboardState(),
    val apps: List<InstalledApp> = emptyList(),
    val users: List<String> = listOf("0"),
    val selectedUser: String = "0",
    val selectedUserSerial: Long? = null,
    val filter: AppFilter = AppFilter.User,
    val search: String = "",
    val currentApp: InstalledApp? = null,
    val currentConfig: AppConfig? = null,
    val templates: List<ConfigTemplate> = emptyList(),
    val autoTemplateFallbackNoticeId: String = "",
    val logs: List<LogEntry> = emptyList(),
    val logApps: List<InstalledApp> = emptyList(),
    val fileMonitorFilters: FileMonitorFilters = FileMonitorFilters(),
    val updateCheckRunning: Boolean = false,
    val pendingUpdate: UpdateAvailability? = null,
    val snackbar: String? = null,
)

private const val DashboardCountsThrottleMs = 1200L

/**
 * 进程级应用列表缓存。
 *
 * ViewModel 会随界面重建而重新初始化，若每次都要等 root 与 PackageManager 查询完成才出内容，
 * 返回应用页时会重复出现空列表。这里按用户缓存最近一次结果，重建后可以先渲染旧列表， 后台刷新完成再替换。 按用户分槽保存：切回上一次看过的用户时不必再等一次完整加载。
 */
private object AppListMemoryCache {
  private const val MaxCachedUsers = 4
  private val cached = LinkedHashMap<Pair<String, Long>, List<InstalledApp>>()

  @Synchronized
  fun get(userId: String, serial: Long): List<InstalledApp>? = cached[userId to serial]

  @Synchronized
  fun put(userId: String, serial: Long, apps: List<InstalledApp>) {
    val key = userId to serial
    cached.remove(key)
    cached[key] = apps
    while (cached.size > MaxCachedUsers) {
      cached.remove(cached.keys.first())
    }
  }
}

class SrxViewModel(
    application: Application,
) : AndroidViewModel(application) {
  private val shell = RootShell()
  private val repository = SrxRepository(application, shell)
  private val prefs = PreferencesRepository(application)
  private val updateChecker = UpdateChecker("SRX-Manager/${BuildConfig.VERSION_NAME}")
  private val disabledDefaultProfile = UserProfile(enabled = false)

  val uiPreferences: StateFlow<UiPreferences> =
      prefs.uiPreferences.stateIn(
          viewModelScope,
          SharingStarted.Eagerly,
          UiPreferences(),
      )

  private val _state = MutableStateFlow(AppUiState())
  val state: StateFlow<AppUiState> = _state.asStateFlow()
  private var appsJob: Job? = null
  // 每次刷新递增；被新一轮取消的旧任务在收尾时据此判断"标志位还归不归自己管"。
  private var appsLoadGeneration = 0
  private var openAppJob: Job? = null
  private val configWrites = AppConfigWrites(viewModelScope)
  private var logAppsJob: Job? = null
  private var dashboardCountsJob: Job? = null
  private var dashboardCountsRefreshedAt = 0L
  private val monitorFiltersSaveMutex = Mutex()
  private val remountMutex = Mutex()
  private val globalConfigSaveRequests = Channel<GlobalConfig>(Channel.CONFLATED)

  /**
   * 全局配置读写互斥锁。
   *
   * 全局配置有两条写路径：用户改开关走 [globalConfigSaveRequests] 通道串行落盘， 而 [reconcileAutoTemplateFallback]
   * 会自行读取并可能写回。两者此前互不同步， 若用户的改动尚在通道中未落盘，reconcile 读到磁盘上的旧值后会覆盖内存状态， 界面上的开关就会自己弹回旧值，甚至把用户的修改写没。
   *
   * 因此两条路径的「读取、写入、据结果更新状态」整段都必须在本锁内完成。
   */
  private val globalConfigMutex = Mutex()

  init {
    viewModelScope.launch {
      for (config in globalConfigSaveRequests) {
        val ok = globalConfigMutex.withLock { repository.writeGlobalConfig(config) }
        if (ok) {
          if (_state.value.dashboard.globalConfig == config) {
            showMessage("设置已保存")
          }
          continue
        }

        val persisted =
            globalConfigMutex.withLock {
              runCatching { repository.readGlobalConfig() }.getOrDefault(config)
            }
        if (_state.value.dashboard.globalConfig == config) {
          _state.value =
              _state.value.copy(
                  dashboard = _state.value.dashboard.copy(globalConfig = persisted),
              )
        }
        showMessage("保存设置失败")
      }
    }
    refreshRootAndAll()
  }

  fun refreshRootAndAll() {
    viewModelScope.launch {
      _state.value = _state.value.copy(loading = true, error = null)
      val root = repository.checkRoot()
      _state.value = _state.value.copy(rootChecked = true, rootGranted = root)
      if (!root) {
        _state.value = _state.value.copy(loading = false, error = "未获得 root 权限")
        return@launch
      }
      loadOrReport("加载概览", "加载概览失败") { repository.readDashboardSummary() }
          ?.let { _state.value = _state.value.copy(dashboard = it, error = null) }
      _state.value = _state.value.copy(loading = false)
      refreshDashboardCounts(force = true)
      refreshTemplates()
      refreshFileMonitorFilters()
      // 初始化阶段提前加载应用列表：与 Dashboard 计数刷新并发，config TTL 缓存由互斥锁
      // 保证只有一次 root 调用，另一方命中缓存直接返回；用户导航到应用页时数据大概率已就绪。
      refreshApps()
    }
  }

  fun refreshDashboard() {
    if (!_state.value.rootGranted) return
    viewModelScope.launch {
      loadOrReport("加载概览", "加载概览失败") { repository.readDashboardSummary() }
          ?.let { _state.value = _state.value.copy(dashboard = it, error = null) }
      refreshDashboardCounts(force = true)
    }
  }

  /**
   * 刷新概览页的统计计数。
   *
   * 该刷新会 dump 全部应用配置并解析，[force] 为 false 时按最小间隔节流：切换页面与回到前台都会触发刷新，连续操作会反复发起 root 调用。
   */
  fun refreshDashboardCounts(force: Boolean = false) {
    if (!_state.value.rootGranted || dashboardCountsJob?.isActive == true) return
    val now = SystemClock.elapsedRealtime()
    if (!force && now - dashboardCountsRefreshedAt < DashboardCountsThrottleMs) return
    dashboardCountsRefreshedAt = now
    dashboardCountsJob =
        viewModelScope.launch {
          runCatching { repository.readDashboardCounts() }
              .onSuccess { (enabledApps, runtimeActivations) ->
                _state.value =
                    _state.value.copy(
                        dashboard =
                            _state.value.dashboard.copy(
                                enabledApps = enabledApps,
                                runtimeActivations = runtimeActivations,
                            ),
                    )
                refreshStorageBackendStatus()
                refreshMonitorBackendState()
              }
              .onFailure {
                // 计数刷新失败时数字会停留在旧值，与「确实没有已启用应用」无法区分，
                // 因此必须提示而不是静默。同时清掉节流时间戳以便下次立即重试。
                dashboardCountsRefreshedAt = 0L
                showMessage("加载概览计数失败：${it.message ?: "未知错误"}")
              }
        }
  }

  /**
   * 单独刷新概览页的共享宿主状态指示。
   *
   * 失败时保持旧值不清空：宿主状态读取走的是一次额外 root 调用， 偶发失败不应该把上一次的有效状态抹成未知。
   */
  private fun refreshStorageBackendStatus() {
    viewModelScope.launch {
      runCatching { repository.readStorageBackendStatus() }
          .onSuccess { status ->
            _state.value =
                _state.value.copy(
                    dashboard = _state.value.dashboard.copy(storageBackend = status),
                )
          }
    }
  }

  /**
   * 单独刷新设置页「监视采集方式」的实际生效状态（logs/.ebpf_state）。
   *
   * 失败时保持旧值不清空，理由同 [refreshStorageBackendStatus]；daemon 从未启动过 eBPF 时 状态文件不存在，读到 null
   * 属正常（界面按"未在运行"展示）。
   */
  private fun refreshMonitorBackendState() {
    viewModelScope.launch {
      runCatching { repository.readMonitorBackendState() }
          .onSuccess { state ->
            _state.value =
                _state.value.copy(
                    dashboard = _state.value.dashboard.copy(monitorBackendState = state),
                )
          }
    }
  }

  /** 先用匹配用户 ID 与 serial 的缓存预热，再加载清单；用户切换后丢弃过期结果。瞬时失败的重试策略见 docs/app-inventory.md。 */
  fun refreshApps(force: Boolean = false) {
    appsJob?.cancel()
    val generation = ++appsLoadGeneration
    appsJob =
        viewModelScope.launch {
          _state.value = _state.value.copy(appsRefreshing = true, appsLoadError = null)
          try {
            withInventoryRetry { loadAppsOnce(force) }
          } catch (canceled: CancellationException) {
            throw canceled
          } catch (error: Throwable) {
            android.util.Log.w(AppListLogTag, "app list load failed", error)
            val message = "加载应用列表失败：${error.message ?: "未知错误"}"
            _state.value =
                _state.value.copy(
                    appsRefreshing = false,
                    appsLoadError = message,
                    snackbar = message,
                )
          } finally {
            // 被新一轮刷新取消时不能清标志位：新一轮已经把它重新置为 true。留着 true 会让界面
            // 一直停在骨架屏（apply 里只按 appsRefreshing 判断），同样是"加载不出来"。
            // appsRefreshing 为 false 时省掉一次状态发布，避免多一轮整页重组。
            if (generation == appsLoadGeneration && _state.value.appsRefreshing) {
              _state.value = _state.value.copy(appsRefreshing = false)
            }
          }
        }
  }

  /**
   * 对清单链上的瞬时失败做有界重试；策略见 docs/app-inventory.md。
   *
   * 首屏列表与日志页的应用名补齐共用：两处走同一个 root 绑定、同一次 `su -c` 读配置，失败模式完全一样， 分开实现只会有一个被改到。
   */
  private suspend fun <T> withInventoryRetry(block: suspend () -> T): T {
    var failures = 0
    while (true) {
      val startedAt = SystemClock.elapsedRealtime()
      val failed: Throwable =
          try {
            return block()
          } catch (canceled: CancellationException) {
            // 上游 withTimeout 抛的也是 CancellationException，但语义是"这一次超时"，
            // 当成页面取消会把错误提示静默丢掉；转成 IOException 交给下面的重试判定。
            if (canceled !is TimeoutCancellationException) throw canceled
            IOException("读取应用清单超时", canceled)
          } catch (error: Throwable) {
            error
          }
      val delayMs = appListRetryDelayMs(failures, SystemClock.elapsedRealtime() - startedAt)
      if (delayMs == null || !isTransientAppListError(failed)) throw failed
      failures++
      // 带上原因：重试后成功的路径不会再打 load failed，日志包里只剩这条线索。
      android.util.Log.w(
          AppListLogTag,
          "retry #$failures in ${delayMs}ms after ${failed.javaClass.simpleName}: " +
              (failed.message ?: "-"),
      )
      delay(delayMs)
    }
  }

  private suspend fun loadAppsOnce(force: Boolean) {
    val identities = repository.listAndroidUsers()
    val users = identities.map { it.id.toString() }
    _state.value = _state.value.copy(users = users)
    if (_state.value.selectedUser !in users) switchUser(users.first(), cancelRefresh = false)
    val userId = _state.value.selectedUser
    val identity = identities.first { it.id.toString() == userId }
    _state.value = _state.value.copy(selectedUserSerial = identity.serial)
    if (!_state.value.appsLoaded) {
      val seed =
          AppListMemoryCache.get(userId, identity.serial)
              ?: repository.readCachedAppList(userId, identity.serial)
      if (seed != null && _state.value.selectedUser == userId) {
        publishApps(userId, identity.serial, seed, refreshing = true)
      }
    }
    val apps = repository.loadInstalledApps(userId, force, identity)
    if (_state.value.selectedUser != userId) return
    publishApps(userId, identity.serial, apps, refreshing = false)
  }

  private fun publishApps(
      userId: String,
      serial: Long,
      apps: List<InstalledApp>,
      refreshing: Boolean,
  ) {
    AppListMemoryCache.put(userId, serial, apps)
    _state.value =
        _state.value.copy(
            apps = apps,
            appsRefreshing = refreshing,
            appsLoaded = true,
            error = null,
        )
  }

  fun ensureAppsLoaded() {
    val state = _state.value
    if (state.appsLoaded || state.appsRefreshing) return
    // 首屏内容由 refreshApps 的预热阶段负责上屏（进程缓存 → 磁盘快照），这里只负责触发加载。
    // force=false：初始化时 refreshDashboardCounts 已预热了配置 TTL 缓存，
    // 无需再次拉起 su 进程；只有 TTL 超期或配置写入后 invalidateConfiguredAppsCache
    // 主动使缓存失效时，才会实际触发 root 读取。
    refreshApps(force = false)
  }

  fun selectUser(userId: String) {
    if (userId == _state.value.selectedUser) return
    switchUser(userId)
    refreshApps()
  }

  private fun switchUser(userId: String, cancelRefresh: Boolean = true) {
    if (cancelRefresh) appsJob?.cancel()
    closeAppConfig()
    logAppsJob?.cancel()
    _state.value =
        _state.value.copy(
            selectedUser = userId,
            selectedUserSerial = null,
            apps = emptyList(),
            appsLoaded = false,
            appsLoadError = null,
            logApps = emptyList(),
        )
  }

  fun setFilter(filter: AppFilter) {
    _state.value = _state.value.copy(filter = filter)
  }

  fun setSearch(query: String) {
    _state.value = _state.value.copy(search = query)
  }

  fun openApp(app: InstalledApp) {
    openAppJob?.cancel()
    _state.value = _state.value.copy(currentApp = app, currentConfig = null)
    refreshTemplates()
    openAppJob =
        viewModelScope.launch {
          val config =
              loadOrReport("读取应用配置", "读取应用配置失败") {
                configWrites.await("${app.packageName}:${app.userId}")
                repository.readEditorConfig(app)
              } ?: return@launch
          if (
              _state.value.currentApp?.let {
                it.userId == app.userId && it.packageName == app.packageName
              } == true
          ) {
            _state.value = _state.value.copy(currentConfig = config)
          }
        }
  }

  fun closeAppConfig() {
    openAppJob?.cancel()
    openAppJob = null
    _state.value = _state.value.copy(currentApp = null, currentConfig = null)
  }

  fun updateProfile(transform: (UserProfile) -> UserProfile) {
    val state = _state.value
    val app = state.currentApp ?: return
    val current = state.currentConfig ?: return
    val user = app.userId
    val profile = current.users[user] ?: disabledDefaultProfile
    val updated = current.copy(users = current.users + (user to transform(profile)))
    _state.value = state.copy(currentConfig = updated)
    if (state.dashboard.globalConfig.appConfigAutoSave)
        scheduleConfigSave(app.packageName, user, updated)
  }

  fun addAllowedPath(value: String) =
      updateListPath(value, allowRuleSyntax = true) { profile, path ->
        profile.copy(allowedRealPaths = (profile.allowedRealPaths + path).distinct().sorted())
      }

  fun addSandboxPath(value: String) =
      updateListPath(value, allowRuleSyntax = true, allowWildcards = true) { profile, path ->
        profile.copy(sandboxedPaths = (profile.sandboxedPaths + path).distinct().sorted())
      }

  fun updateAllowedPath(
      oldValue: String,
      newValue: String,
  ) =
      updateListPath(newValue, allowRuleSyntax = true) { profile, path ->
        profile.copy(
            allowedRealPaths = (profile.allowedRealPaths - oldValue + path).distinct().sorted()
        )
      }

  fun updateSandboxPath(
      oldValue: String,
      newValue: String,
  ) =
      updateListPath(newValue, allowRuleSyntax = true, allowWildcards = true) { profile, path ->
        profile.copy(
            sandboxedPaths = (profile.sandboxedPaths - oldValue + path).distinct().sorted()
        )
      }

  fun removeAllowedPath(value: String) = updateProfile {
    it.copy(allowedRealPaths = it.allowedRealPaths - value)
  }

  fun setReadOnlyEnabled(enabled: Boolean) = updateProfile {
    if (enabled) it else it.copy(readOnlyPaths = emptyList())
  }

  fun addReadOnlyPath(value: String) =
      updateListPath(
          value,
          allowRuleSyntax = true,
          allowWildcards = true,
      ) { profile, path ->
        profile.copy(readOnlyPaths = (profile.readOnlyPaths + path).distinct().sorted())
      }

  fun updateReadOnlyPath(
      oldValue: String,
      newValue: String,
  ) =
      updateListPath(
          newValue,
          allowRuleSyntax = true,
          allowWildcards = true,
      ) { profile, path ->
        profile.copy(readOnlyPaths = (profile.readOnlyPaths - oldValue + path).distinct().sorted())
      }

  fun removeReadOnlyPath(value: String) = updateProfile {
    it.copy(readOnlyPaths = it.readOnlyPaths - value)
  }

  fun removeSandboxPath(value: String) = updateProfile {
    it.copy(sandboxedPaths = it.sandboxedPaths - value)
  }

  fun addMapping(
      from: String,
      to: String,
  ) {
    val fromError = SrxConfigNormalizer.editableMappingPathError(from, true)
    val toError = SrxConfigNormalizer.editableMappingPathError(to, false)
    val cleanFrom = SrxConfigNormalizer.sanitizeEditableMappingPath(from, true)
    val cleanTo = SrxConfigNormalizer.sanitizeEditableMappingPath(to, false)
    if (cleanFrom.isBlank() || cleanTo.isBlank() || cleanFrom == cleanTo) {
      showMessage(fromError ?: toError ?: "映射路径无效")
      return
    }
    updateProfile {
      it.copy(pathMappings = (it.pathMappings + (cleanFrom to cleanTo)).toSortedMap())
    }
  }

  fun updateMapping(
      oldFrom: String,
      from: String,
      to: String,
  ) {
    val fromError = SrxConfigNormalizer.editableMappingPathError(from, true)
    val toError = SrxConfigNormalizer.editableMappingPathError(to, false)
    val cleanOldFrom = SrxConfigNormalizer.sanitizeEditableMappingPath(oldFrom, true)
    val cleanFrom = SrxConfigNormalizer.sanitizeEditableMappingPath(from, true)
    val cleanTo = SrxConfigNormalizer.sanitizeEditableMappingPath(to, false)
    if (cleanFrom.isBlank() || cleanTo.isBlank() || cleanFrom == cleanTo) {
      showMessage(fromError ?: toError ?: "映射路径无效")
      return
    }
    updateProfile { profile ->
      val mappings = profile.pathMappings.toMutableMap()
      mappings.remove(cleanOldFrom)
      mappings[cleanFrom] = cleanTo
      profile.copy(pathMappings = mappings.toSortedMap())
    }
  }

  fun removeMapping(from: String) = updateProfile { it.copy(pathMappings = it.pathMappings - from) }

  fun saveCurrentConfig(silent: Boolean = false) {
    val app = _state.value.currentApp ?: return
    val config = _state.value.currentConfig ?: return
    if (!isSafePackageName(app.packageName)) return
    viewModelScope.launch {
      if (!silent) updateBusy(BusyStateChange.Started())
      val result =
          loadOrReport("保存并应用应用配置", "配置保存或应用失败") {
            configWrites.replace("${app.packageName}:${app.userId}") {
              val saved =
                  repository.saveEditorProfile(
                      app.packageName,
                      app.userId,
                      config.users.getValue(app.userId),
                  )
              check(repository.reconcileRunningApps(setOf(app.packageName))) {
                "磁盘配置已保存，但运行中的应用尚未确认新配置"
              }
              saved
            }
          }
      if (!silent) updateBusy(BusyStateChange.Finished)
      applyConfigToState(app.packageName, result ?: return@launch)
      if (!silent) showMessage("配置已保存")
    }
  }

  fun deleteCurrentConfig() {
    val app = _state.value.currentApp ?: return
    if (!isSafePackageName(app.packageName)) return
    viewModelScope.launch {
      updateBusy(BusyStateChange.Started())
      val result =
          loadOrReport("删除应用配置", "删除失败") {
            configWrites.replacePackages(setOf(app.packageName)) {
              repository.deleteAppConfig(app.packageName)
            }
          }
      updateBusy(BusyStateChange.Finished)
      val ok = result ?: return@launch
      if (ok) {
        applyConfigToState(app.packageName, null)
        showMessage(
            if (repository.reconcileRunningApps(setOf(app.packageName))) "配置已删除"
            else "配置已删除，但运行中的应用尚未确认新配置",
        )
        closeAppConfig()
      } else {
        showMessage("删除失败")
      }
    }
  }

  fun updateGlobalConfig(config: GlobalConfig) {
    val normalized = SrxConfigNormalizer.normalizeGlobalConfig(config)
    val current = _state.value.dashboard.globalConfig
    if (normalized == current) return
    _state.value =
        _state.value.copy(
            dashboard = _state.value.dashboard.copy(globalConfig = normalized),
            autoTemplateFallbackNoticeId = "",
        )
    globalConfigSaveRequests.trySend(normalized)
    // 监视采集方式切换由 daemon 秒级过渡生效，落盘后延迟一次读取，让界面如实反映切换结果；
    // 只刷这一项，失败保持旧值（见 refreshMonitorBackendState）。
    if (normalized.monitorBackend != current.monitorBackend) {
      viewModelScope.launch {
        delay(4_000L)
        refreshMonitorBackendState()
      }
    }
  }

  fun refreshTemplates() {
    viewModelScope.launch {
      loadOrReport("加载配置模板", "加载配置模板失败") { repository.readTemplates() }
          ?.let { templates ->
            _state.value = _state.value.copy(templates = templates)
            reconcileAutoTemplateFallback(templates)
          }
    }
  }

  /**
   * 校正自动新应用模板：模板被删除后清空对应配置项。
   *
   * 整段在 [globalConfigMutex] 内执行，与用户改开关的保存通道互斥，避免读到 尚未落盘的旧值并把用户修改覆盖回去。
   */
  private suspend fun reconcileAutoTemplateFallback(templates: List<ConfigTemplate>) =
      globalConfigMutex.withLock { reconcileAutoTemplateFallbackLocked(templates) }

  private suspend fun reconcileAutoTemplateFallbackLocked(templates: List<ConfigTemplate>) {
    val global = repository.readGlobalConfig()
    val templateId = global.autoEnableNewAppsTemplateId
    if (
        !global.autoEnableRedirectForNewApps ||
            templateId.isBlank() ||
            templates.any { it.id == templateId }
    ) {
      _state.value =
          _state.value.copy(
              dashboard = _state.value.dashboard.copy(globalConfig = global),
              autoTemplateFallbackNoticeId =
                  when {
                    !global.autoEnableRedirectForNewApps -> ""
                    templateId.isNotBlank() -> ""
                    else -> _state.value.autoTemplateFallbackNoticeId
                  },
          )
      return
    }
    val fallbackGlobal = global.copy(autoEnableNewAppsTemplateId = "")
    if (repository.writeGlobalConfig(fallbackGlobal)) {
      _state.value =
          _state.value.copy(
              dashboard = _state.value.dashboard.copy(globalConfig = fallbackGlobal),
              autoTemplateFallbackNoticeId = templateId,
          )
      showMessage("自动配置模板已失效，已回退")
    }
  }

  fun saveCurrentConfigAsTemplate(name: String) {
    val config = _state.value.currentConfig ?: return
    viewModelScope.launch {
      val ok = repository.upsertTemplate(name, config)
      if (ok) {
        _state.value = _state.value.copy(templates = repository.readTemplates())
        showMessage("模板已保存")
      } else {
        showMessage("保存模板失败")
      }
    }
  }

  fun saveTemplate(template: ConfigTemplate) {
    viewModelScope.launch {
      val ok = repository.upsertTemplate(template.name, template.config, template.id)
      if (ok) {
        _state.value = _state.value.copy(templates = repository.readTemplates())
        showMessage("模板已保存")
      } else {
        showMessage("保存模板失败")
      }
    }
  }

  fun deleteTemplate(templateId: String) {
    viewModelScope.launch {
      if (repository.readGlobalConfig().autoEnableNewAppsTemplateId == templateId) {
        showMessage("该模板正用于新应用自动配置，不能删除")
        return@launch
      }
      val ok = repository.deleteTemplate(templateId)
      if (ok) {
        _state.value = _state.value.copy(templates = repository.readTemplates())
        showMessage("模板已删除")
      } else {
        showMessage("删除模板失败")
      }
    }
  }

  fun applyTemplateToCurrentApp(templateId: String) {
    val app = _state.value.currentApp ?: return
    applyTemplateToApps(templateId, listOf(app.packageName))
  }

  fun applyTemplateToApps(
      templateId: String,
      packageNames: Collection<String>,
  ) {
    val targets = packageNames.filter(::isSafePackageName).distinct()
    if (targets.isEmpty()) return
    viewModelScope.launch {
      updateBusy(BusyStateChange.Started("正在应用模板到 ${targets.size} 个应用"))
      val stored =
          configWrites.replacePackages(targets.toSet()) {
            repository.applyTemplateToApps(templateId, targets)
          }
      val reconciled = stored && repository.reconcileRunningApps(targets)
      val templates = repository.readTemplates()
      val appliedTemplate = templates.firstOrNull { it.id == templateId }
      val templateConfig = appliedTemplate?.config
      if (stored && templateConfig != null) {
        targets.forEach { packageName -> applyConfigToState(packageName, templateConfig) }
        if (_state.value.currentApp?.packageName in targets) {
          _state.value = _state.value.copy(currentConfig = templateConfig)
        }
        showMessage(
            if (reconciled) "模板已应用到 ${targets.size} 个应用" else "模板已保存，但运行中的应用尚未确认新配置",
        )
      } else {
        refreshApps(force = true)
        showMessage("应用模板失败")
      }
      updateBusy(BusyStateChange.Finished)
      _state.value = _state.value.copy(templates = templates)
    }
  }

  fun setBottomBarStyle(style: BottomBarStyle) {
    viewModelScope.launch { prefs.setBottomBarStyle(style) }
  }

  fun setTopBarStyle(style: TopBarStyle) {
    viewModelScope.launch { prefs.setTopBarStyle(style) }
  }

  fun setBlurEffect(enabled: Boolean) {
    viewModelScope.launch { prefs.setBlurEffect(enabled) }
  }

  fun setDynamicColor(enabled: Boolean) {
    viewModelScope.launch { prefs.setDynamicColor(enabled) }
  }

  fun setAccentColor(color: Int) {
    viewModelScope.launch { prefs.setAccentColor(color) }
  }

  fun setColorStyle(style: UiColorStyle) {
    viewModelScope.launch { prefs.setColorStyle(style) }
  }

  fun setColorSpec(spec: UiColorSpec) {
    viewModelScope.launch { prefs.setColorSpec(spec) }
  }

  fun setThemeMode(mode: UiThemeMode) {
    viewModelScope.launch { prefs.setThemeMode(mode) }
  }

  fun setThemeStyle(style: UiThemeStyle) {
    viewModelScope.launch { prefs.setThemeStyle(style) }
  }

  fun setPredictiveBack(enabled: Boolean) {
    prefs.setPredictiveBackCompatPref(enabled)
    viewModelScope.launch { prefs.setPredictiveBack(enabled, persistCompatPref = false) }
  }

  fun setSwipeBackGesture(enabled: Boolean) {
    viewModelScope.launch { prefs.setSwipeBackGesture(enabled) }
  }

  fun setPageSwipeGesture(enabled: Boolean) {
    viewModelScope.launch { prefs.setPageSwipeGesture(enabled) }
  }

  fun setPageScale(scale: Float) {
    viewModelScope.launch { prefs.setPageScale(scale) }
  }

  fun setLogsGroupedByApp(enabled: Boolean) {
    viewModelScope.launch { prefs.setLogsGroupedByApp(enabled) }
  }

  fun setLogsShowRawEntries(enabled: Boolean) {
    viewModelScope.launch { prefs.setLogsShowRawEntries(enabled) }
  }

  fun setAutoCheckUpdates(enabled: Boolean) {
    viewModelScope.launch { prefs.setAutoCheckUpdates(enabled) }
  }

  fun setUpdateChannel(channel: UpdateChannel) {
    viewModelScope.launch { prefs.setUpdateChannel(channel) }
  }

  fun checkForUpdates(manual: Boolean) {
    if (_state.value.updateCheckRunning) return
    viewModelScope.launch {
      // App 与模块各自判定：模块版本读不到（未安装、尚未读取）只影响模块那一半，
      // 不能让整次检查直接失败——App 侧的更新与模块是否就绪无关。
      val installed =
          InstalledVersions(
              app = BuildConfig.VERSION_NAME,
              module = _state.value.dashboard.version.trim(),
          )
      _state.value = _state.value.copy(updateCheckRunning = true)
      runCatching {
            updateChecker.check(
                manifestUrl = BuildConfig.UPDATE_MANIFEST_URL,
                repository = BuildConfig.RELEASE_REPOSITORY,
                installed = installed,
                channel = uiPreferences.value.updateChannel,
            )
          }
          .onSuccess { update ->
            if (update != null) {
              _state.value = _state.value.copy(pendingUpdate = update)
            } else if (manual) {
              showMessage("已是最新版本")
            }
          }
          .onFailure { error -> if (manual) showMessage("检查更新失败：${error.message ?: "未知错误"}") }
      _state.value = _state.value.copy(updateCheckRunning = false)
    }
  }

  fun clearPendingUpdate() {
    _state.value = _state.value.copy(pendingUpdate = null)
  }

  fun setModuleEnabled(enabled: Boolean) {
    viewModelScope.launch {
      updateBusy(
          BusyStateChange.Started(
              if (enabled) "正在启动模块并请求 MediaProvider 热重载" else "正在停止模块并请求 MediaProvider 热重载"
          )
      )
      val ok = repository.setModuleEnabled(enabled)
      updateBusy(BusyStateChange.Finished)
      showMessage(if (ok) "模块状态已更新" else "模块状态切换失败")
      refreshDashboard()
    }
  }

  fun restartMediaProvider() {
    viewModelScope.launch {
      if (_state.value.busy) return@launch
      remountMutex.withLock {
        if (_state.value.busy) return@withLock
        updateBusy(BusyStateChange.Started("正在重新挂载运行中应用（等待完成）"))
        try {
          runCatching { repository.restartMediaProvider() }
              .onSuccess { result ->
                showMessage(
                    if (result.success) {
                      "运行中应用已重新挂载，MediaProvider 已同步热重载"
                    } else {
                      remountFailureMessage(result.failureReason)
                    },
                )
              }
              .onFailure { showMessage("重新挂载运行中应用失败") }
        } finally {
          updateBusy(BusyStateChange.Finished)
        }
      }
    }
  }

  /**
   * 把 srxctl 的 remount_reason 令牌翻译成用户可读的失败提示。
   *
   * srxctl 在 daemon 未运行、MediaProvider 未运行、热重载超时等场景各有独立日志， 此前 UI 一律报「超时」，用户无法区分是环境没就绪还是真的超时。
   */
  private fun remountFailureMessage(reason: String?): String =
      when (reason) {
        "provider-not-running" -> "MediaProvider 未在运行，无法同步热重载"
        "daemon-not-running" -> "模块 daemon 未运行，无法重新挂载运行中应用"
        "hot-reload-timeout" -> "MediaProvider 热重载超时"
        "remount-timeout" -> "运行中应用重新挂载超时"
        "daemon-control-failed",
        "hot-reload-request-failed",
        "hot-reload-signal-failed" -> "热重载或重挂请求发送失败"
        else -> "重新挂载运行中应用失败"
      }

  fun refreshLogs() {
    viewModelScope.launch {
      updateLogs(LogStateChange.RefreshStarted)
      runCatching { repository.readLogSnapshot() }
          .onSuccess { snapshot ->
            updateLogs(LogStateChange.RefreshSucceeded(snapshot.entries, snapshot.filters))
            refreshLogAppInfo(snapshot.entries)
          }
          .onFailure {
            updateLogs(LogStateChange.RefreshFailed)
            showMessage("加载日志失败")
          }
    }
  }

  fun refreshFileMonitorFilters() {
    viewModelScope.launch {
      loadOrReport("加载文件监视过滤规则", "加载文件监视过滤规则失败") { repository.readFileMonitorFilters() }
          ?.let { filters -> _state.value = _state.value.copy(fileMonitorFilters = filters) }
    }
  }

  fun saveFileMonitorFilters(
      filters: FileMonitorFilters,
      silent: Boolean = false,
  ) {
    viewModelScope.launch {
      val ok = monitorFiltersSaveMutex.withLock { repository.writeFileMonitorFilters(filters) }
      if (ok) {
        _state.value = _state.value.copy(fileMonitorFilters = filters)
        if (!silent) showMessage("过滤配置已保存")
      } else {
        showMessage("保存过滤配置失败")
      }
    }
  }

  private fun refreshLogAppInfo(logs: List<LogEntry>) {
    val selectedUser = _state.value.selectedUser
    val requested =
        logs
            .flatMap { entry ->
              listOf(
                      entry.packageName,
                      entry.callerPackage,
                      entry.processPackage,
                      entry.watchPackage,
                  )
                  .filter(::isSafePackageName)
                  .map { entry.packageUser(it, selectedUser) to it }
            }
            .toSet()
    logAppsJob?.cancel()
    logAppsJob =
        viewModelScope.launch {
          val rows = _state.value.apps.associateBy { it.userId to it.packageName }.toMutableMap()
          for ((user, keys) in (requested - rows.keys).groupBy { it.first }) {
            val missing = keys.mapTo(linkedSetOf()) { it.second }
            val apps =
                loadOrReport("读取日志应用", "读取日志应用失败") {
                  withInventoryRetry { repository.loadInstalledAppsForPackages(missing, user) }
                } ?: return@launch
            for (app in apps) rows[user to app.packageName] = app
          }
          if (_state.value.selectedUser == selectedUser)
              updateLogs(LogStateChange.AppsResolved(requested.mapNotNull(rows::get)))
        }
  }

  fun clearLogs() {
    viewModelScope.launch {
      val ok = repository.clearLogs()
      if (ok) {
        logAppsJob?.cancel()
        updateLogs(LogStateChange.Cleared)
        showMessage("日志已清空")
      } else {
        showMessage("清空失败")
      }
    }
  }

  fun resetRuntimeStats() {
    if (!_state.value.rootGranted) return
    viewModelScope.launch {
      val ok = repository.resetRuntimeStats()
      if (ok) {
        runCatching { repository.readDashboardCounts() }
            .onSuccess { (enabledApps, runtimeActivations) ->
              _state.value =
                  _state.value.copy(
                      dashboard =
                          _state.value.dashboard.copy(
                              enabledApps = enabledApps,
                              runtimeActivations = runtimeActivations,
                          ),
                  )
              refreshStorageBackendStatus()
            }
        showMessage("生效次数已清零")
      } else {
        showMessage("生效次数清零失败")
      }
    }
  }

  fun backupFileName(): String {
    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    return "storage-redirect-x-backup-$stamp.srxbak.zip"
  }

  fun diagnosticArchiveFileName(): String {
    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    return "storage-redirect-x-logs-$stamp.tar.gz"
  }

  fun exportDiagnosticArchiveToDirectory(uri: Uri) {
    viewModelScope.launch {
      updateBusy(BusyStateChange.Started("正在启动日志导出", 0.01f))
      try {
        runCatching {
              repository.exportDiagnosticArchiveToDirectory(
                  uri,
                  diagnosticArchiveFileName(),
                  ::updateDiagnosticArchiveProgress,
              )
            }
            .onSuccess { result -> showMessage(describeDiagnosticExport(result)) }
            .onFailure {
              if (it is CancellationException) throw it
              showMessage(it.message ?: "日志导出失败")
            }
      } finally {
        updateBusy(BusyStateChange.Finished)
      }
    }
  }

  /** 目标存储不可写时降级到模块目录的导出结果，需提示用户手动拷贝。 */
  private fun describeDiagnosticExport(result: DiagnosticExportResult): String {
    val message =
        when {
          !result.saved -> "日志导出失败"
          result.fallbackPath != null ->
              "目标存储不可写，日志包已保存到模块目录（请用 root 文件管理器或 adb 手动拷贝）：${result.fallbackPath}"
          else -> result.savedName?.let { "日志包已保存：$it" } ?: "日志包已保存"
        }
    return result.remainingDocument?.let { "$message；目标文件状态未确认：$it" } ?: message
  }

  private fun updateDiagnosticArchiveProgress(progress: DiagnosticArchiveProgress) {
    updateBusy(BusyStateChange.Progress(progress))
  }

  fun exportBackupToUri(uri: Uri) {
    viewModelScope.launch {
      updateBusy(BusyStateChange.Started())
      try {
        runCatching { writeBytesToUri(uri, repository.buildBackupZipBytes()) }
            .onSuccess { showMessage("备份已保存") }
            .onFailure {
              if (it is CancellationException) throw it
              showMessage(it.message ?: "备份失败")
            }
      } finally {
        updateBusy(BusyStateChange.Finished)
      }
    }
  }

  fun restoreBackupFromUri(uri: Uri) {
    viewModelScope.launch {
      updateBusy(BusyStateChange.Started())
      try {
        runCatching {
              val bytes = readBytesFromUri(uri)
              configWrites.replacePackages(null) {
                closeAppConfig()
                repository.restoreBackupFileBytes(bytes)
              }
            }
            .onSuccess { ok ->
              if (ok) {
                showMessage("配置已还原")
                refreshDashboard()
                refreshTemplates()
                refreshApps(force = true)
                refreshFileMonitorFilters()
                refreshLogs()
              } else {
                showMessage("写入配置失败")
              }
            }
            .onFailure {
              if (it is CancellationException) throw it
              showMessage(it.message ?: "还原失败")
            }
      } finally {
        updateBusy(BusyStateChange.Finished)
      }
    }
  }

  fun listStorageDirectories(
      userId: String,
      dirRel: String,
      onResult: (List<String>) -> Unit,
  ) {
    viewModelScope.launch {
      // 失败时仍回调空列表让浏览器结束 loading，但要给出提示：否则「目录读取失败」
      // 与「该目录确实没有子目录」在界面上完全一样。
      val entries =
          runCatching { repository.listStorageDirectories(userId, dirRel) }
              .onFailure { showMessage("读取目录失败：${it.message ?: "未知错误"}") }
              .getOrDefault(emptyList())
      onResult(entries)
    }
  }

  fun clearSnackbar() {
    _state.value = _state.value.copy(snackbar = null)
  }

  private fun scheduleConfigSave(
      packageName: String,
      user: String,
      config: AppConfig,
  ) {
    if (!isSafePackageName(packageName)) return
    configWrites.schedule("$packageName:$user") {
      val result =
          loadOrReport("自动保存并应用应用配置", "配置保存或应用失败") {
            repository.saveEditorProfile(packageName, user, config.users.getValue(user)).also {
              check(repository.reconcileRunningApps(setOf(packageName))) {
                "磁盘配置已保存，但运行中的应用尚未确认新配置"
              }
            }
          }
      applyConfigToState(packageName, result ?: return@schedule)
    }
  }

  private fun applyConfigToState(
      packageName: String,
      config: AppConfig?,
  ) {
    val state = _state.value
    val apps =
        state.apps.mapNotNull { app ->
          if (app.packageName != packageName) {
            app
          } else if (config == null && app.isMissing) {
            null
          } else {
            app.copy(profileEnabled = config?.users?.get(app.userId)?.enabled)
          }
        }
    val currentApp =
        state.currentApp?.let { app ->
          if (app.packageName == packageName)
              app.copy(profileEnabled = config?.users?.get(app.userId)?.enabled)
          else app
        }
    _state.value =
        state.copy(
            apps = apps,
            currentApp = currentApp,
        )
    state.selectedUserSerial?.let { AppListMemoryCache.put(state.selectedUser, it, apps) }
    refreshDashboardCounts(force = true)
  }

  private fun updateListPath(
      value: String,
      allowRuleSyntax: Boolean = false,
      allowWildcards: Boolean = allowRuleSyntax,
      transform: (UserProfile, String) -> UserProfile,
  ) {
    val path = cleanPath(value, allowRuleSyntax, allowWildcards)
    if (path.isBlank()) {
      showMessage("路径无效：请使用相对路径，不能包含 ..、控制字符或存储根目录")
      return
    }
    updateProfile { transform(it, path) }
  }

  private fun cleanPath(
      value: String,
      allowRuleSyntax: Boolean,
      allowWildcards: Boolean = allowRuleSyntax,
  ): String {
    val raw = value.trim()
    if (!allowRuleSyntax && raw.startsWith("!")) return ""
    return SrxConfigNormalizer.sanitizeEditablePath(raw, allowRuleSyntax, allowWildcards)
  }

  /** 统一后台读取失败提示，避免各刷新入口重复拼接未知错误文本。 */
  private fun reportLoadFailure(operation: String, error: Throwable, fallback: String) {
    // 界面只有零食条，日志包要靠这一行才能看出"这次到底成没成、为什么不成"。
    android.util.Log.w(LoadLogTag, "load failed: $operation", error)
    val detail = error.message?.takeIf { it.isNotBlank() } ?: "未知错误"
    showMessage("${operation}失败：$detail")
  }

  private suspend fun <T> loadOrReport(
      operation: String,
      fallback: String,
      block: suspend () -> T,
  ): T? =
      try {
        block()
      } catch (canceled: CancellationException) {
        throw canceled
      } catch (error: Throwable) {
        reportLoadFailure(operation, error, fallback)
        null
      }

  private fun showMessage(message: String) {
    _state.value = _state.value.copy(snackbar = message)
  }

  private fun updateBusy(change: BusyStateChange) {
    _state.update { it.reduceBusy(change) }
  }

  private fun updateLogs(change: LogStateChange) {
    _state.value = _state.value.reduceLogs(change)
  }

  private suspend fun writeBytesToUri(
      uri: Uri,
      bytes: ByteArray,
  ) =
      withContext(Dispatchers.IO) {
        val resolver = getApplication<Application>().contentResolver
        BackupArchiveCodec.writeTo(resolver, uri, bytes)
      }

  private suspend fun readBytesFromUri(uri: Uri): ByteArray =
      withContext(Dispatchers.IO) {
        val resolver = getApplication<Application>().contentResolver
        resolver.openInputStream(uri)?.use { BackupArchiveCodec.readBytesBounded(it) }
            ?: error("无法读取所选文件")
      }

  override fun onCleared() {
    repository.close()
    shell.close()
  }
}
