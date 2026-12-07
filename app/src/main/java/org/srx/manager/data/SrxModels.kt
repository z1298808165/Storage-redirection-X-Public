package org.srx.manager.data

import android.content.pm.ApplicationInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val ModuleDir = "/data/adb/modules/storage.redirect.x"
const val PendingModuleDir = "/data/adb/modules_update/storage.redirect.x"
const val ConfigDir = "$ModuleDir/config"
const val AppsDir = "$ConfigDir/apps"
const val TemplatesConfigPath = "$ConfigDir/templates.json"
const val FileMonitorFiltersConfigPath = "$ConfigDir/file_monitor_filters.json"
const val LogsDir = "$ModuleDir/logs"
const val GlobalConfigPath = "$ConfigDir/global.json"
// stats 存放在模块目录之外的持久目录，避免模块升级时计数丢失。
const val StatsPersistDir = "/data/adb/storage.redirect.x"
const val StatsPath = "$StatsPersistDir/stats"
const val RuntimeDisablePath = "$ModuleDir/.runtime_disabled"
const val BootModuleVersionPath = "$ModuleDir/.boot_module_version"
const val SrxCtlPath = "$ModuleDir/bin/srxctl"
const val SrxDaemonPath = "$ModuleDir/bin/srx_daemon"
const val DiagnosticArchiveScriptPath = "$ModuleDir/service.d/diagnostic_archive.sh"
const val FileMonitorLogPath = "$LogsDir/file_monitor.log"
/** eBPF 监视后端状态文件（daemon 侧 ebpf_monitor.rs 的 STATE_FILE 同名同路径）。 */
const val EbpfMonitorStatePath = "$LogsDir/.ebpf_state"
const val BackupMaxBytes = 8 * 1024 * 1024

@Serializable
data class GlobalConfig(
    @SerialName("file_monitor_enabled") val fileMonitorEnabled: Boolean = false,
    @SerialName("fuse_fix_enabled") val fuseFixEnabled: Boolean = true,
    /** 数据面由 native 按设备能力自动选择，字段仅用于保持配置格式稳定。 */
    @SerialName("storage_backend_mode") val storageBackendMode: String = "auto",
    /** 监视采集方式：inotify（默认）/ ebpf；非法值由归一化与 daemon 双侧回落 inotify。 */
    @SerialName("monitor_backend") val monitorBackend: String = "inotify",
    @SerialName("verbose_logging_enabled") val verboseLoggingEnabled: Boolean = false,
    @SerialName("auto_enable_redirect_for_new_apps")
    val autoEnableRedirectForNewApps: Boolean = false,
    @SerialName("auto_enable_new_apps_template_id") val autoEnableNewAppsTemplateId: String = "",
    @SerialName("app_config_auto_save") val appConfigAutoSave: Boolean = false,
)

@Serializable
data class AppConfig(
    val users: Map<String, UserProfile> = emptyMap(),
)

@Serializable
data class ConfigTemplate(
    val id: String,
    val name: String,
    val config: AppConfig = AppConfig(),
)

@Serializable
data class ConfigTemplateStore(
    val templates: List<ConfigTemplate> = emptyList(),
)

@Serializable
data class FileMonitorFilters(
    @SerialName("excluded_paths") val excludedPaths: List<String> = listOf("Android/data"),
    @SerialName("excluded_operations")
    val excludedOperations: List<String> =
        listOf(
            "attrib*",
            "chmod*",
            "delete*",
            "fchmod*",
            "ftruncate*",
            "futimens*",
            "link*",
            "open*:read",
            "open:read",
            "provider_open:read",
            "rename*",
            "rmdir*",
            "symlink*",
            "truncate*",
            "unlink*",
            "utimens*",
        ),
)

@Serializable
data class UserProfile(
    val enabled: Boolean = true,
    @SerialName("mapping_mode_only") val mappingModeOnly: Boolean = false,
    @SerialName("allowed_real_paths") val allowedRealPaths: List<String> = emptyList(),
    @SerialName("excluded_real_paths") val excludedRealPaths: List<String> = emptyList(),
    @SerialName("sandboxed_paths") val sandboxedPaths: List<String> = emptyList(),
    @SerialName("read_only_paths") val readOnlyPaths: List<String> = emptyList(),
    @SerialName("path_mappings") val pathMappings: Map<String, String> = emptyMap(),
)

enum class ModuleStatus {
  Enabled,
  Disabled,
  RebootRequired,
  Unknown,
}

enum class AppFilter {
  User,
  System,
  Configured,
}

data class InstalledApp(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val appInfo: ApplicationInfo?,
    val profileEnabled: Boolean? = null,
    val isInstalled: Boolean = appInfo != null,
    /** 该条目按哪个 Android 用户加载：配置状态必须按同一用户判定，否则分身用户会显示主用户的启用状态。 */
    val userId: String = "0",
) {
  val isConfigured: Boolean
    get() = profileEnabled != null

  val isMissing: Boolean
    get() = isConfigured && !isInstalled

  val isEnabled: Boolean
    get() = isInstalled && profileEnabled == true

  // 搜索框每次输入都会重算过滤结果，逐项调用 lowercase() 会在大列表上产生大量临时字符串，
  // 因此在构造后一次性缓存小写形式供 UI 复用。
  val searchLabel: String by lazy(LazyThreadSafetyMode.PUBLICATION) { label.lowercase() }

  val searchPackageName: String by
      lazy(LazyThreadSafetyMode.PUBLICATION) { packageName.lowercase() }
}

internal fun LogEntry.packageUser(packageName: String, selectedUser: String): String =
    if (packageName == callerPackage && callerUid != null && callerUid >= 0)
        (callerUid / 100000).toString()
    else selectedUser

data class LogEntry(
    val timestamp: String,
    val timeText: String,
    val processPackage: String,
    val callerPackage: String,
    val packageName: String,
    val label: String,
    val operation: String,
    val action: String,
    val path: String,
    val ok: Boolean,
    val errorText: String = "",
    val fromPath: String = "",
    val backendPath: String = "",
    val landingPath: String = "",
    val watchPackage: String = "",
    val identifyMethod: String = "",
    val identifyReliability: String = "",
    val callerUid: Int? = null,
    val callerPid: Int? = null,
    val callerStartTime: Long? = null,
    val callerContext: String = "",
    val callerBoundary: String = "",
    val nativeIdentity: String = "",
    /** request 是调用方操作，observation 是 daemon 对文件系统结果的观察。 */
    val eventRole: String = "",
    val correlationId: String = "",
    val observerPackage: String = "",
    val observationCount: Int = 0,
    val source: String = "",
    val resultGroup: String = "",
    val filterOperation: String = "",
    val operationIntent: String = "",
    /** 本次操作的决策结果：redirect / passthrough / deny / rule_miss（旧记录为空）。 */
    val decision: String = "",
    val isModuleExportRecord: Boolean = false,
    /** ret/errno 来自内核真实返回（kretprobe 配对探针带 ret_verified=1）；缺省为入口占位值。 */
    val retVerified: Boolean = false,
    /** 观察行携带的 errno 数值（仅 ret_verified 行有判定意义）：环境性失败与规则拒绝的可见性判据用。 */
    val errno: Int? = null,
    /** 上报时刻落盘路径的 stat 实据（仅 eBPF 观察行携带）：true=实测有文件、 false=实测无文件、null=该行未携带（inotify 行与旧日志）。 */
    val existsOnDisk: Boolean? = null,
    /**
     * 孤立的 eBPF 观察行（合并视图隐藏、完整逐条模式保留）：未验证且实测无文件（或旧日志无 exists 字段），或 verified 失败且 errno
     * 属环境性失败（EEXIST/ENOENT/ENOTDIR）。配对成功、有实据、verified 成功与规则拒绝（EACCES/EPERM/EROFS）的行恒为 false。
     */
    val attemptOnly: Boolean = false,
) {
  val hasApplicationIdentity: Boolean
    get() = identifyMethod !in setOf("shared_uid", "executor") && callerBoundary.isBlank()
}

data class DashboardState(
    val status: ModuleStatus = ModuleStatus.Unknown,
    val version: String = "",
    val globalConfig: GlobalConfig = GlobalConfig(),
    val enabledApps: Int = 0,
    val runtimeActivations: String = "0",
    val storageBackend: StorageBackendStatus? = null,
    val monitorBackendState: EbpfMonitorState? = null,
)

@Serializable
data class BackupPayload(
    val magic: String,
    val schema: Int,
    val module: BackupModuleInfo,
    val createdAt: String,
    val summary: BackupSummary,
    val integrity: BackupIntegrity,
    val data: BackupData,
)

@Serializable
data class BackupModuleInfo(
    val id: String,
    val version: String = "",
)

@Serializable
data class BackupSummary(
    val appCount: Int,
    val userCount: Int,
)

@Serializable
data class BackupIntegrity(
    val algorithm: String,
    val value: String,
)

@Serializable
data class BackupData(
    val global: GlobalConfig = GlobalConfig(),
    val apps: Map<String, AppConfig> = emptyMap(),
    val templates: List<ConfigTemplate> = emptyList(),
    @SerialName("monitor_filters") val monitorFilters: FileMonitorFilters = FileMonitorFilters(),
    val ui: BackupUiPreferences? = null,
)

@Serializable
data class BackupUiPreferences(
    @SerialName("predictive_back") val predictiveBack: Boolean? = null,
    @SerialName("swipe_back_gesture") val swipeBackGesture: Boolean? = null,
    @SerialName("page_swipe_gesture") val pageSwipeGesture: Boolean? = null,
    // 旧版的两个开关：新版界面已合并成 bottomBarStyle。仍然导出，是为了新备份还原到旧版 App 时形态不变；
    // 还原时若备份里没有 bottom_bar_style，会用它们推导一次三档样式。
    @SerialName("floating_bottom_bar") val floatingBottomBar: Boolean? = null,
    // 所有枚举类偏好都按**名字**存 String，不放枚举类型：库枚举 ThemePaletteStyle / ThemeColorSpec
    // 不是 @Serializable；本项目自己的枚举若按类型存，将来加档位时旧版 App 会整包解析失败（而不是只跳过这一项）。
    // 解析侧统一走 parseEnumName：认不出的值按"没设过"处理，不会让备份整体作废。
    @SerialName("bottom_bar_style") val bottomBarStyle: String? = null,
    @SerialName("top_bar_style") val topBarStyle: String? = null,
    @SerialName("liquid_glass") val liquidGlass: Boolean? = null,
    // 对应官方示例的 "Enable Blur Effect"：null 表示老备份没带这一项，还原时保持当前值。
    @SerialName("blur_effect") val blurEffect: Boolean? = null,
    @SerialName("dynamic_color") val dynamicColor: Boolean? = null,
    @SerialName("accent_color") val accentColor: Int? = null,
    @SerialName("color_style") val colorStyle: String? = null,
    @SerialName("color_spec") val colorSpec: String? = null,
    @SerialName("theme_mode") val themeMode: String? = null,
    @SerialName("theme_style") val themeStyle: String? = null,
    @SerialName("page_scale") val pageScale: Float? = null,
    @SerialName("logs_grouped_by_app") val logsGroupedByApp: Boolean? = null,
    @SerialName("logs_show_raw_entries") val logsShowRawEntries: Boolean? = null,
    @SerialName("auto_check_updates") val autoCheckUpdates: Boolean? = null,
    @SerialName("update_channel") val updateChannel: String? = null,
)
