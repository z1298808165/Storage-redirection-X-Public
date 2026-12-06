use crate::domain::PathMapping;
use crate::platform;
use crate::platform::module_paths;
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{LazyLock, Mutex};

/// 普通应用存储数据面的内部规划模式。
///
/// 配置入口固定返回 `Auto`；其余变体仅保留给规划器表达设备能力探测和回退结果。
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum StorageBackendMode {
    #[default]
    Auto,
    Fuse,
    Namespace,
}

impl StorageBackendMode {
    /// 配置面固定使用自动选择；具体后端由运行时根据设备能力和挂载计划决定。
    pub fn parse(_value: Option<&str>, _legacy_fuse_enabled: bool) -> Self {
        // 规划变体只在部分目标的运行时路径构造；在 daemon 目标中保留其类型可见性。
        let _planner_fallbacks = [Self::Fuse, Self::Namespace];
        Self::Auto
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Auto => "auto",
            Self::Fuse => "fuse",
            Self::Namespace => "namespace",
        }
    }
}

/// 文件监视的采集后端，由用户在管理端「监视采集方式」设置项选择。
///
/// `Inotify` 是默认值：内核目录监听，路径完整、所有内核可用；`Ebpf` 由用户显式开启，
/// 内核探针归因更准、覆盖更全，但依赖 kprobe/tracefs，不支持时运行时自动回退 inotify
/// 并写回状态。历史上 eBPF 可用即自动接管，2026-12-06 起改为用户可配置。
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum MonitorBackendMode {
    #[default]
    Inotify,
    Ebpf,
}

impl MonitorBackendMode {
    /// 缺失或无法识别的值一律回落默认 inotify，与全局配置其它键的缺失语义一致。
    pub fn parse(value: Option<&str>) -> Self {
        match value {
            Some("ebpf") => Self::Ebpf,
            _ => Self::Inotify,
        }
    }

    // quality-allow(lint-suppression): 只被 daemon 二进制侧的 sync_backend 日志消费，
    // cdylib 目标自己的死代码分析看不到跨 crate 调用链。
    #[allow(dead_code)]
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Inotify => "inotify",
            Self::Ebpf => "ebpf",
        }
    }
}

#[path = "config/consensus.rs"]
mod consensus;
#[path = "config/fingerprint.rs"]
mod fingerprint;
#[path = "config/ingest.rs"]
mod ingest;
#[path = "config/inspect.rs"]
mod inspect;
#[path = "config/merge.rs"]
mod merge;
#[path = "config/raw_scan.rs"]
mod raw_scan;
#[path = "config/source.rs"]
mod source;
#[path = "config/watcher.rs"]
pub mod watcher;

#[derive(Clone)]
pub struct UserProfile {
    pub is_enabled: bool,
    pub is_mapping_mode_only: bool,
    pub allowed_real_paths: Vec<String>,
    pub excluded_real_paths: Vec<String>,
    pub sandboxed_paths: Vec<String>,
    pub read_only_paths: Vec<String>,
    pub path_mappings: Vec<PathMapping>,
}

#[derive(Clone)]
pub struct AppProfile {
    pub user_profiles: HashMap<i32, UserProfile>,
}

#[derive(Clone)]
pub struct ResolvedUserProfile {
    pub user_id: i32,
    pub redirect_target: String,
    pub is_mapping_mode_only: bool,
    pub allowed_real_paths: Vec<String>,
    pub excluded_real_paths: Vec<String>,
    pub sandboxed_paths: Vec<String>,
    pub read_only_paths: Vec<String>,
    pub path_mappings: Vec<PathMapping>,
}

/// 判断未配置重定向的普通应用是否进入“监视专用 FUSE”数据面。
///
/// 该模式只用于共享存储上的文件操作审计：不改变路径后端，不安装应用侧 native hook，
/// 由每个应用 namespace 中的 passthrough FUSE 捕获请求并把后端保持为真实存储。
pub fn should_capture_unconfigured_app(package_name: &str, uid: i32, enabled: bool) -> bool {
    enabled
        && !package_name.is_empty()
        && package_name != "com.storage.redirect.x"
        && (10_000..90_000).contains(&(uid % platform::ANDROID_USER_ID_OFFSET))
        && !crate::redirect::policy::is_system_writer_package(package_name)
        && !crate::redirect::policy::is_file_monitor_bridge_package(package_name)
        && !crate::redirect::policy::is_file_monitor_ui_package(package_name)
}

/// 内核 FUSE passthrough 是否被逃生口关闭（`.fuse_passthrough_disabled` 标记文件）。
///
/// 默认（无标记）**自动开启**。daemon 在首次共享宿主挂载后只读探测请求用户的既有标记；
/// 仅核对宿主设备后的重开或读取 EIO 会触发设备级降级并重建宿主会话。标记文件是紧急排障通道，
/// 不是配置开关。
pub fn is_fuse_passthrough_disabled() -> bool {
    std::path::Path::new(module_paths::FUSE_PASSTHROUGH_DISABLE_FILE).exists()
}

fn fuse_passthrough_boot_id() -> String {
    std::fs::read_to_string("/proc/sys/kernel/random/boot_id")
        .map(|content| content.trim().to_string())
        .unwrap_or_default()
}

/// passthrough 探测状态（仅当前 boot 有效）：`Some(true)`=探针通过，
/// `Some(false)`=内核缺陷（设备级降级），`None`=未知（本 boot 尚未探测）。
/// 绑定 boot_id：内核 OTA/重启后状态归零重新探测，避免一次性误判固化。
pub fn fuse_passthrough_probe_state() -> Option<bool> {
    let content = std::fs::read_to_string(module_paths::FUSE_PASSTHROUGH_STATE_FILE).ok()?;
    let mut boot_matches = false;
    let mut status = None;
    for line in content.lines() {
        if let Some(id) = line.strip_prefix("boot=") {
            boot_matches = !id.is_empty() && id == fuse_passthrough_boot_id();
        } else if let Some(value) = line.strip_prefix("status=") {
            status = match value {
                "ok" => Some(true),
                "broken" => Some(false),
                _ => None,
            };
        }
    }
    if boot_matches { status } else { None }
}

// quality-allow(lint-suppression): 调用方 daemon 侧探针位于 daemon_mount，仅由 bin #[path] 再编译。
#[allow(dead_code)]
pub fn write_fuse_passthrough_probe_state(ok: bool) {
    let boot_id = fuse_passthrough_boot_id();
    if boot_id.is_empty() {
        return;
    }
    let content = format!(
        "boot={}\nstatus={}\n",
        boot_id,
        if ok { "ok" } else { "broken" }
    );
    let _ = std::fs::write(module_paths::FUSE_PASSTHROUGH_STATE_FILE, content);
}

// quality-allow(lint-suppression): 字段由 daemon 二进制读取，cdylib 构建目标不会直接读取。
#[allow(dead_code)]
pub struct DaemonReconcileConfigSnapshot {
    apps: HashMap<String, AppProfile>,
    pub storage_backend_mode: StorageBackendMode,
    pub is_file_monitor_enabled: bool,
}

impl DaemonReconcileConfigSnapshot {
    // quality-allow(lint-suppression): 该方法只由 daemon 二进制调用，cdylib 目标不会使用。
    #[allow(dead_code)]
    pub fn resolve_profile(&self, package_name: &str, app_uid: i32) -> Option<ResolvedUserProfile> {
        if package_name == "com.storage.redirect.x" {
            return None;
        }
        let user_id = platform::user_id_from_uid(app_uid);
        let user = self.apps.get(package_name)?.user_profiles.get(&user_id)?;
        if !user.is_enabled {
            return None;
        }
        Some(ResolvedUserProfile {
            user_id,
            redirect_target: platform::paths::default_redirect_target(package_name, user_id),
            is_mapping_mode_only: user.is_mapping_mode_only,
            allowed_real_paths: user.allowed_real_paths.clone(),
            excluded_real_paths: user.excluded_real_paths.clone(),
            sandboxed_paths: user.sandboxed_paths.clone(),
            read_only_paths: user.read_only_paths.clone(),
            path_mappings: user.path_mappings.clone(),
        })
    }

    /// 枚举当前已配置（含未运行）应用的包名，供开机全量预登记宿主策略。
    ///
    /// 预登记按 uid 写策略、不创建挂载，因此不依赖应用进程是否运行。开机一次性
    /// 预登记所有已配置应用后，应用任意时刻冷启动都能从宿主快照确认 uid 并直接接入
    /// 共享会话，不必等 reconcile 轮询到该进程，也不必走 scoped 回退。
    // quality-allow(lint-suppression): 该方法只由 daemon 二进制调用，cdylib 目标不会使用。
    #[allow(dead_code)]
    pub fn configured_package_names(&self) -> impl Iterator<Item = &String> {
        self.apps.keys()
    }
}

#[derive(Clone, Copy)]
pub struct ResolvedUserProfileFlags {
    pub is_mapping_mode_only: bool,
}

#[derive(Clone, Copy, Default)]
pub struct RawUserProfileFlags {
    pub has_config: bool,
    pub is_enabled: bool,
    pub is_mapping_mode_only: bool,
}

#[derive(Clone, Copy)]
pub struct UserRedirectEnablement {
    pub enabled_in_memory: bool,
    pub has_raw_config: bool,
    pub enabled_in_raw: bool,
    pub is_mapping_mode_only: bool,
}

impl UserRedirectEnablement {
    pub fn is_enabled(&self) -> bool {
        if self.has_raw_config {
            self.enabled_in_raw
        } else {
            self.enabled_in_memory
        }
    }
}

#[derive(Clone)]
pub struct MonitorFilterConfig {
    // 配置载入后编译为带用户通配符的绝对匹配模式。
    pub excluded_paths: Vec<String>,
    // 配置载入后统一为去空白的小写匹配模式。
    pub excluded_operations: Vec<String>,
}

impl MonitorFilterConfig {
    fn default() -> Self {
        Self {
            excluded_paths: vec!["/storage/emulated/*/Android/data".to_string()],
            excluded_operations: vec![
                "open:read".to_string(),
                "open*:read".to_string(),
                "provider_open:read".to_string(),
                "unlink*".to_string(),
                "delete*".to_string(),
                "rmdir*".to_string(),
                "link*".to_string(),
                "symlink*".to_string(),
                "truncate*".to_string(),
                "ftruncate*".to_string(),
                "chmod*".to_string(),
                "fchmod*".to_string(),
                "utimens*".to_string(),
                "futimens*".to_string(),
                "attrib*".to_string(),
            ],
        }
    }
}

#[derive(Clone)]
#[allow(dead_code)]
pub struct MonitorAppSpec {
    pub package_name: String,
    pub user_id: i32,
    pub is_enabled: bool,
    pub is_mapping_mode_only: bool,
    pub allowed_real_paths: Vec<String>,
    pub excluded_real_paths: Vec<String>,
    pub sandboxed_paths: Vec<String>,
    pub read_only_paths: Vec<String>,
    pub path_mappings: Vec<PathMapping>,
}

// quality-allow(lint-suppression): 仅 daemon 使用的快照类型不会出现在 cdylib 构建中。
#[allow(dead_code)]
pub struct DaemonMonitorConfigSnapshot {
    pub app_specs: Vec<MonitorAppSpec>,
    pub is_file_monitor_enabled: bool,
}

struct SettingsState {
    config_dir: String,
    is_file_monitor_enabled: bool,
    is_fuse_fix_enabled: bool,
    storage_backend_mode: StorageBackendMode,
    monitor_backend: MonitorBackendMode,
    is_verbose_logging_enabled: bool,
    monitor_filters: MonitorFilterConfig,
    apps: HashMap<String, AppProfile>,
    is_loaded: bool,
    should_log_summary: bool,
    last_fingerprint: u64,
    /// 最近一次成功载入时看到的**廉价指纹**（目录 + 两个根配置文件的 stat）。
    /// 非空时用它做「有没有人改过配置」的一秒级判定，避免每秒做完整指纹。
    last_quick_fingerprint: Option<u64>,
    /// 最近一次做**完整指纹**（readdir + 每个应用配置一次 stat）的时刻。
    /// 廉价指纹只覆盖「目录被碰过」的写入形态；就地覆盖写不会改目录 mtime，因此仍需
    /// 按分钟级做一次完整指纹兜底，不能让廉价判据把这类写入永久漏掉。
    last_full_fingerprint_ms: i64,
    invalid_packages: HashSet<String>,
}

impl SettingsState {
    fn new() -> Self {
        Self {
            config_dir: module_paths::CONFIG_DIR.to_string(),
            is_file_monitor_enabled: false,
            is_fuse_fix_enabled: true,
            storage_backend_mode: StorageBackendMode::Auto,
            monitor_backend: MonitorBackendMode::Inotify,
            is_verbose_logging_enabled: false,
            monitor_filters: MonitorFilterConfig::default(),
            apps: HashMap::new(),
            is_loaded: false,
            should_log_summary: true,
            last_fingerprint: 0,
            last_quick_fingerprint: None,
            last_full_fingerprint_ms: 0,
            invalid_packages: HashSet::new(),
        }
    }
}

pub struct SettingsHub {
    state: Mutex<SettingsState>,
    // 单调递增的配置代际号，用于缓存失效；磁盘指纹只用于判断是否需要重载。
    config_version: AtomicU64,
}

impl SettingsHub {
    pub(crate) fn new() -> Self {
        Self {
            state: Mutex::new(SettingsState::new()),
            config_version: AtomicU64::new(0),
        }
    }

    pub fn instance() -> &'static SettingsHub {
        &SETTINGS_HUB
    }

    pub fn config_version(&self) -> u64 {
        self.config_version.load(Ordering::Relaxed)
    }

    /// 当前已加载配置的内容指纹。
    ///
    /// 与 [`Self::config_version`] 的区别是**跨进程可比**：`config_version` 是进程内自增计数器，
    /// 应用进程与守护进程各自从 0 开始计数，两个域互不相干；而指纹由配置文件本身算出，任何进程
    /// 读同一份目录都得到同一个值，重启后也稳定。
    ///
    /// 挂载状态文件用它回答「这份挂载是不是按当前配置建立的」。不能用 `version=` 回答：
    /// 状态文件由应用侧 payload 与守护进程两侧分别写入，两侧的 `version` 分属不同计数器，
    /// 同一个文件里的值会在两个域之间跳变，据此判断必然误判。
    pub fn config_fingerprint(&self) -> u64 {
        self.state
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .last_fingerprint
    }

    fn bump_config_version(&self) {
        self.config_version.fetch_add(1, Ordering::Relaxed);
    }
}

static SETTINGS_HUB: LazyLock<SettingsHub> = LazyLock::new(SettingsHub::new);
