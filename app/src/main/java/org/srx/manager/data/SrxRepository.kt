package org.srx.manager.data

import android.content.Context
import android.net.Uri
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.srx.manager.PerfLog
import org.srx.manager.root.RootShell
import org.srx.manager.root.isSafePackageName
import org.srx.manager.root.isSafeUserId

data class MonitorLogSnapshot(
    val entries: List<LogEntry>,
    val filters: FileMonitorFilters,
)

internal class SrxRepository(
    private val context: Context,
    private val shell: RootShell,
    private val appQuery: PackageInventory = RootInventoryClient(context),
) {
  private companion object {
    // 配置文件通过写入路径主动使缓存失效（invalidateConfiguredAppsCache），
    // TTL 仅作兜底；30 秒足够覆盖从 Dashboard 页导航到应用列表页的典型路径，
    // 避免连续两次 su 进程调用。
    const val AppDataCacheTtlNanos = 30_000_000_000L
    /** 文件监视页首屏只读取最近记录，完整日志仍保留在诊断导出中。 */
    const val LogInitialLoadLines = 1000
  }

  private data class TimedCache<T>(val value: T, val loadedAtNanos: Long)

  private val json = Json {
    ignoreUnknownKeys = true
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
  }
  private val fileStore = RootFileStore(shell)
  /** 应用列表首屏快照：仅在本地缓存目录，冷启动/切用户时先出内容，真实加载完成后覆盖。 */
  private val appListSnapshots = AppListSnapshotStore(context)
  /** 配置文件边界：Repository 只负责业务组合，未知字段保留和缓存失效由此委托处理。 */
  private val configFiles = ConfigFileRepository(fileStore) { invalidateConfiguredAppsCache() }
  /** 诊断日志包导出边界：Repository 只保留业务入口。 */
  private val diagnosticExporter = DiagnosticArchiveExporter(context, shell, fileStore)
  private val moduleController = RootModuleController(shell)
  /** 配置快照恢复边界：临时目录编排与原子替换集中在这里。 */
  private val snapshotRestorer =
      ConfigSnapshotRestorer(context, fileStore, moduleController, json) {
        invalidateConfiguredAppsCache()
      }
  private val storageBrowser = RootStorageBrowser(shell)
  private val configuredAppsCacheMutex = Mutex()
  private var configuredAppsCache: TimedCache<Map<String, AppConfig>>? = null

  fun close() = appQuery.close()

  suspend fun checkRoot(): Boolean = shell.checkRoot()

  suspend fun readDashboardSummary(): DashboardState = coroutineScope {
    val global = async { readGlobalConfig() }
    // 状态与版本都来自模块目录，合并为一次 root 调用；每次 exec 都要新建 su 进程，
    // 是概览加载最贵的单项开销。
    val statusAndVersion = async { moduleController.statusAndVersion() }
    val (status, version) = statusAndVersion.await()
    DashboardState(
        status = status,
        version = version,
        globalConfig = global.await(),
    )
  }

  suspend fun readDashboardCounts(): Pair<Int, String> = coroutineScope {
    // 走缓存而非强制重读：所有写配置路径都会调用 invalidateConfiguredAppsCache，
    // 因此写入后必然重新加载；其余情况由缓存 TTL 兜住陈旧度。原先恒定 force 会让
    // 每次触发都重新 dump 并解析全部 apps/*.json。
    val configs = async { readConfiguredAppConfigs(force = false) }
    val runtimeActivations = async { readRuntimeActivations() }
    val enabledApps = countEnabledAppConfigs(configs.await())
    enabledApps to runtimeActivations.await()
  }

  /** 读取共享宿主会话状态指示；失败或输出不可识别时返回 null，界面按未知展示。 */
  suspend fun readStorageBackendStatus(): StorageBackendStatus? =
      moduleController.storageBackendStatus()

  /** 读取 eBPF 监视后端状态指示；daemon 从未启动过 eBPF 时状态文件不存在，返回 null。 */
  suspend fun readMonitorBackendState(): EbpfMonitorState? = moduleController.monitorBackendState()

  suspend fun readGlobalConfig(): GlobalConfig {
    return when (
        val result = SrxConfigDecoder.decode<GlobalConfig>(json, readFile(GlobalConfigPath))
    ) {
      ConfigDecodeResult.Empty -> GlobalConfig()
      is ConfigDecodeResult.Success -> SrxConfigNormalizer.normalizeGlobalConfig(result.value)
      is ConfigDecodeResult.Invalid -> {
        logConfigDecodeFailure(GlobalConfigPath, result.reason)
        GlobalConfig()
      }
    }
  }

  suspend fun readFileMonitorFilters(): FileMonitorFilters {
    return when (
        val result =
            SrxConfigDecoder.decode<FileMonitorFilters>(
                json,
                readFile(FileMonitorFiltersConfigPath),
            )
    ) {
      ConfigDecodeResult.Empty -> FileMonitorFilters()
      is ConfigDecodeResult.Success -> SrxConfigNormalizer.normalizeFileMonitorFilters(result.value)
      is ConfigDecodeResult.Invalid -> {
        logConfigDecodeFailure(FileMonitorFiltersConfigPath, result.reason)
        FileMonitorFilters()
      }
    }
  }

  private fun logConfigDecodeFailure(path: String, reason: String) {
    android.util.Log.w("SrxRepository", "config_decode_failed path=$path reason=$reason")
  }

  suspend fun writeFileMonitorFilters(filters: FileMonitorFilters): Boolean {
    val normalized = SrxConfigNormalizer.normalizeFileMonitorFilters(filters)
    val ok =
        writeMergedConfigFile(
            FileMonitorFiltersConfigPath,
            json.encodeToString(normalized) + "\n",
        )
    if (ok) touchConfig()
    return ok
  }

  suspend fun writeGlobalConfig(config: GlobalConfig): Boolean {
    val ok =
        writeMergedConfigFile(
            GlobalConfigPath,
            json.encodeToString(SrxConfigNormalizer.normalizeGlobalConfig(config)) + "\n",
        )
    return ok
  }

  suspend fun readAppConfig(packageName: String): AppConfig? {
    if (!isSafePackageName(packageName)) return null
    val text = fileStore.readOptionalConfig("$AppsDir/$packageName.json") ?: return null
    return SrxConfigNormalizer.normalizeAppConfig(json.decodeFromString<AppConfig>(text))
  }

  suspend fun readEditorConfig(app: InstalledApp): AppConfig =
      readAppConfig(app.packageName)
          ?: AppConfig(users = mapOf(app.userId to UserProfile(enabled = false)))

  suspend fun saveEditorProfile(pkg: String, user: String, profile: UserProfile): AppConfig {
    require(isSafePackageName(pkg) && isSafeUserId(user))
    val path = "$AppsDir/$pkg.json"
    val old =
        fileStore.readOptionalConfig(path, encoded = true)?.let {
          java.util.Base64.getMimeDecoder().decode(it)
        }
    val previous =
        old?.let { json.parseToJsonElement(it.decodeToString()).jsonObject }
            ?: JsonObject(emptyMap())
    val users = previous["users"]?.jsonObject.orEmpty()
    val normalized =
        SrxConfigNormalizer.normalizeAppConfig(AppConfig(mapOf(user to profile)))
            .users
            .getValue(user)
    val entry =
        JsonObject(
            users[user]?.jsonObject.orEmpty() - "_srx_uninstall_disabled_serial" +
                json.encodeToJsonElement(normalized).jsonObject
        )
    val merged = JsonObject(previous + ("users" to JsonObject(users + (user to entry))))
    val result = json.decodeFromString<AppConfig>(merged.toString())
    val digest =
        old?.let { bytes ->
          java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it)
          }
        } ?: "absent"
    check(fileStore.write(path, json.encodeToString(merged) + "\n", true, digest)) { "应用配置写入失败" }
    invalidateConfiguredAppsCache()
    return result
  }

  suspend fun writeAppConfigs(configs: Map<String, AppConfig>): Boolean {
    val safeConfigs =
        configs
            .filterKeys(::isSafePackageName)
            .mapValues { (_, config) -> SrxConfigNormalizer.normalizeAppConfig(config) }
            .toSortedMap()
    if (safeConfigs.isEmpty()) return false
    val token = UUID.randomUUID()
    val stage = "/data/local/tmp/srx_bulk_apps_$token"
    try {
      if (!fileStore.prepareCleanDir(stage)) return false
      val stagedFiles =
          safeConfigs
              .mapKeys { (packageName, _) -> "$packageName.json" }
              .mapValues { (_, config) -> json.encodeToString(config) + "\n" }
      if (!fileStore.writeStagedFiles(stage, stagedFiles)) return false
      val published = fileStore.publishStagedAppConfigs(stage)
      if (published) invalidateConfiguredAppsCache()
      return published
    } finally {
      fileStore.removeTree(stage)
    }
  }

  suspend fun deleteAppConfig(packageName: String): Boolean {
    if (!isSafePackageName(packageName)) return false
    val deleted = fileStore.deleteConfig("$AppsDir/$packageName.json")
    if (deleted) invalidateConfiguredAppsCache()
    return deleted
  }

  suspend fun reconcileRunningApps(packageNames: Collection<String>): Boolean =
      moduleController.reconcileRunningApps(packageNames)

  suspend fun readTemplates(): List<ConfigTemplate> {
    val text = readFile(TemplatesConfigPath)
    if (text.isBlank()) return emptyList()
    return runCatching {
          SrxConfigNormalizer.normalizeTemplateStore(
                  json.decodeFromString<ConfigTemplateStore>(text)
              )
              .templates
        }
        .getOrDefault(emptyList())
  }

  suspend fun writeTemplates(templates: List<ConfigTemplate>): Boolean {
    val store = SrxConfigNormalizer.normalizeTemplateStore(ConfigTemplateStore(templates))
    return writeFile(TemplatesConfigPath, json.encodeToString(store) + "\n", touchAfter = false)
  }

  suspend fun upsertTemplate(name: String, config: AppConfig, id: String? = null): Boolean {
    val cleanName = name.trim().take(48)
    if (cleanName.isBlank()) return false
    val templates = readTemplates().toMutableList()
    val templateId =
        id?.takeIf(SrxConfigNormalizer::isSafeTemplateId) ?: UUID.randomUUID().toString()
    val template =
        ConfigTemplate(
            id = templateId,
            name = cleanName,
            config = SrxConfigNormalizer.normalizeAppConfig(config),
        )
    val index = templates.indexOfFirst { it.id == templateId }
    if (index >= 0) templates[index] = template else templates += template
    return writeTemplates(templates)
  }

  suspend fun deleteTemplate(templateId: String): Boolean {
    if (!SrxConfigNormalizer.isSafeTemplateId(templateId)) return false
    if (readGlobalConfig().autoEnableNewAppsTemplateId == templateId) return false
    val templates = readTemplates().filterNot { it.id == templateId }
    return writeTemplates(templates)
  }

  suspend fun applyTemplateToApps(templateId: String, packageNames: Collection<String>): Boolean {
    if (!SrxConfigNormalizer.isSafeTemplateId(templateId)) return false
    val template = readTemplates().firstOrNull { it.id == templateId } ?: return false
    val targets = packageNames.filter(::isSafePackageName).distinct()
    if (targets.isEmpty()) return false
    return writeAppConfigs(targets.associateWith { template.config })
  }

  /** 按用户配置合并完整安装清单；完整查询成功后才保存新快照。 */
  suspend fun loadInstalledApps(
      userId: String,
      force: Boolean = false,
      identity: UserIdentity? = null,
  ): List<InstalledApp> {
    val requestedUserId = requireUserId(userId)
    val user = identity ?: findUser(requestedUserId)
    if (user.id != requestedUserId || user.serial < 0) throw IOException("用户身份已变化")
    val configs = readConfiguredAppConfigs(force)
    val configured = configs.filterValues { userId in it.users }.keys
    val snapshot = appListSnapshots.read(userId, user.serial).orEmpty()
    val previouslyInstalled = snapshot.filter { it.isInstalled }.map { it.packageName }
    val inventory = appQuery.query(user, configured + previouslyInstalled, all = true)
    requireInventoryUser(inventory, user)
    // 标签在主进程解析（root 子进程只回传包名，见 AppInventoryService.queryRows）：
    // 快照里已有的标签直接复用，仅对新增/未见过的包调用 loadLabel，稳态开销接近零。
    // APK 资源对所有应用可读，跨用户安装的包在主进程同样能解析。
    // force 刷新（手动）不复用快照标签：应用更新改名的场景靠它重新解析。
    val labels =
        withContext(Dispatchers.IO) {
          val snapshotLabels =
              if (force) emptyMap() else snapshot.associate { it.packageName to it.label }
          snapshotLabels +
              inventory.packages.entries
                  .filter { it.key !in snapshotLabels }
                  .associate { it.key to resolveAppLabel(it.value) }
        }
    val apps =
        (inventory.packages.keys + configured)
            .filter { it != context.packageName }
            .map { pkg -> appRow(pkg, userId, inventory.packages[pkg], configs[pkg], labels) }
            .sortedWith(
                compareBy<InstalledApp> { statusRank(it) }
                    .thenBy { it.searchLabel }
                    .thenBy { it.packageName }
            )
    appListSnapshots.write(userId, user.serial, apps)
    return apps
  }

  suspend fun readCachedAppList(userId: String, serial: Long): List<InstalledApp>? =
      appListSnapshots.read(userId, serial)

  /** 仅查询指定包名，不触发全量安装清单读取。 */
  suspend fun loadInstalledAppsForPackages(
      packageNames: Set<String>,
      userId: String,
      force: Boolean = false,
  ): List<InstalledApp> {
    val names = packageNames.filterTo(linkedSetOf(), ::isSafePackageName)
    if (names.isEmpty()) return emptyList()
    val user = findUser(requireUserId(userId))
    val inventory = appQuery.query(user, names, all = false)
    requireInventoryUser(inventory, user)
    val packages = inventory.packages
    val configs = readConfiguredAppConfigs(force)
    return names.map { pkg ->
      val entry = packages[pkg]
      appRow(pkg, userId, entry, configs[pkg], mapOf(pkg to resolveAppLabel(entry)))
    }
  }

  private fun requireUserId(userId: String): Int =
      userId.toIntOrNull()?.takeIf { it >= 0 && it.toString() == userId }
          ?: throw IOException("无效的用户 ID")

  private suspend fun findUser(userId: Int): UserIdentity =
      appQuery.listUsers().firstOrNull { it.id == userId } ?: throw IOException("用户 $userId 不存在")

  private fun requireInventoryUser(inventory: InventoryResult, expected: UserIdentity) {
    if (inventory.user != expected) throw IOException("应用清单用户身份已变化")
  }

  /** 主进程解析应用显示名：APK 资源对所有应用可读，跨用户安装的包同样能解析；失败回退空串由调用方兜底。 */
  private fun resolveAppLabel(entry: PackageEntry?): String =
      entry?.info?.let { info ->
        runCatching {
              info.loadLabel(context.packageManager).toString().ifBlank { info.packageName }
            }
            .getOrDefault(info.packageName)
      } ?: ""

  private fun appRow(
      pkg: String,
      userId: String,
      entry: PackageEntry?,
      config: AppConfig?,
      labels: Map<String, String>,
  ) =
      InstalledApp(
          packageName = pkg,
          label =
              labels[pkg]?.takeIf { it.isNotEmpty() } ?: entry?.label?.takeIf { it != pkg } ?: pkg,
          isSystem = entry?.system == true,
          appInfo = entry?.info,
          profileEnabled = config?.users?.get(userId)?.enabled,
          isInstalled = entry != null,
          userId = userId,
      )

  suspend fun listAndroidUsers(): List<UserIdentity> = appQuery.listUsers()

  suspend fun setModuleEnabled(enabled: Boolean): Boolean = moduleController.setEnabled(enabled)

  suspend fun restartMediaProvider(): MediaProviderRestartResult =
      moduleController.restartMediaProvider()

  suspend fun readLogSnapshot(): MonitorLogSnapshot {
    val raw = fileStore.readTailWithBackups(FileMonitorLogPath, LogInitialLoadLines)
    val filters = readFileMonitorFilters()
    val entries =
        withContext(Dispatchers.IO) {
          parseMonitorLogEntries(raw, filters, callerUidResolver = ::resolveMonitorCallerUidPackage)
        }
    return MonitorLogSnapshot(entries, filters)
  }

  /** 监视记录的无点原生身份按 uid 反查兜底：仅单包 uid 可区分成员，共享组返回 null。 */
  private fun resolveMonitorCallerUidPackage(uid: Int): String? =
      context.packageManager.getPackagesForUid(uid)?.singleOrNull()

  suspend fun clearLogs(): Boolean {
    return fileStore.clearFileMonitorLog()
  }

  suspend fun resetRuntimeStats(): Boolean = fileStore.resetRuntimeStats()

  suspend fun exportDiagnosticArchiveToDirectory(
      directoryUri: Uri,
      fileName: String,
      onProgress: ((DiagnosticArchiveProgress) -> Unit)? = null,
  ): DiagnosticExportResult =
      diagnosticExporter.exportToDirectory(directoryUri, fileName, onProgress)

  suspend fun createDiagnosticArchive(
      onProgress: ((DiagnosticArchiveProgress) -> Unit)? = null
  ): String? {
    return fileStore.createDiagnosticArchive(onProgress)
  }

  suspend fun buildBackupFileText(): String = coroutineScope {
    val versionDeferred = async { moduleVersion() }
    val uiPreferencesDeferred = async { PreferencesRepository(context).readBackupUiPreferences() }
    val files = fileStore.backupConfigFiles()
    withContext(Dispatchers.Default) {
      val data = BackupPayloadCodec.fromSnapshot(json, files, uiPreferencesDeferred.await())
      BackupPayloadCodec.encode(json, data, versionDeferred.await())
    }
  }

  suspend fun buildBackupZipBytes(): ByteArray =
      withContext(Dispatchers.IO) { BackupArchiveCodec.encodeZip(buildBackupFileText()) }

  suspend fun restoreBackupFileText(text: String): Boolean {
    val data = withContext(Dispatchers.Default) { BackupPayloadCodec.decode(json, text) }
    return snapshotRestorer.restore(data)
  }

  suspend fun restoreBackupFileBytes(bytes: ByteArray): Boolean {
    val data =
        withContext(Dispatchers.Default) {
          BackupPayloadCodec.decode(json, BackupArchiveCodec.decode(bytes))
        }
    return snapshotRestorer.restore(data)
  }

  suspend fun listStorageDirectories(userId: String, dirRel: String): List<String> =
      storageBrowser.listDirectories(userId, dirRel)

  private suspend fun readFile(path: String): String = configFiles.read(path)

  private suspend fun writeFile(
      path: String,
      content: String,
      touchAfter: Boolean = false,
  ): Boolean = fileStore.write(path, content, touchAfter)

  /**
   * 把序列化结果与磁盘上的原始 JSON 浅合并后再写回。
   *
   * 读取时 `ignoreUnknownKeys` 会丢弃 App 不认识的键，写入时又整文件重建， 因此模块新增的配置字段会在用户改任意一个开关后被静默清空并回落默认值。 这里保留原文件中
   * App 未覆盖的顶层键，只覆盖本次实际序列化出的键。
   *
   * 只做顶层浅合并：嵌套对象（如 `users`）由 App 完整建模并整体负责， 深合并反而会让用户删除的条目无法真正删除。
   */
  private suspend fun writeMergedConfigFile(path: String, content: String): Boolean =
      configFiles.write(path, content, touchAfter = true)

  private suspend fun touchConfig() {
    fileStore.touchConfig()
  }

  private suspend fun readConfiguredAppConfigs(force: Boolean): Map<String, AppConfig> {
    return configuredAppsCacheMutex.withLock {
      configuredAppsCache
          ?.takeUnless { force || it.isExpired() }
          ?.value
          ?.let {
            return@withLock it
          }
      val t0 = PerfLog.mark()
      val out = fileStore.readConfiguredAppConfigDump()
      val tShell = PerfLog.sinceMs(t0)
      val parsed =
          withContext(Dispatchers.Default) {
            parseConfiguredAppConfigDump(out, ConfiguredAppConfigMarker, json)
          }
      PerfLog.log {
        "config shell=${tShell}ms parse=${PerfLog.sinceMs(t0) - tShell}ms " +
            "bytes=${out.length} apps=${parsed.size}"
      }
      configuredAppsCache = TimedCache(parsed, System.nanoTime())
      parsed
    }
  }

  private suspend fun invalidateConfiguredAppsCache() {
    configuredAppsCacheMutex.withLock { configuredAppsCache = null }
  }

  private suspend fun countEnabledAppConfigs(configs: Map<String, AppConfig>): Int =
      withContext(Dispatchers.Default) {
        configs.count { (_, cfg) -> cfg.users.values.any { it.enabled } }
      }

  private fun TimedCache<*>.isExpired(): Boolean =
      System.nanoTime() - loadedAtNanos >= AppDataCacheTtlNanos

  private suspend fun moduleVersion(): String = moduleController.version()

  private suspend fun readRuntimeActivations(): String =
      parseRuntimeActivationCount(readFile(StatsPath))

  private fun statusRank(app: InstalledApp): Int =
      when {
        app.isEnabled -> 0
        app.isMissing -> 1
        app.isConfigured -> 2
        else -> 3
      }
}
