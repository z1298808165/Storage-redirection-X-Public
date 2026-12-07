#![feature(iter_next_chunk, unix_process_user_group_ids)]
#![allow(dead_code)]

#[cfg(unix)]
#[path = "../../../src/daemon_identity_query.rs"]
pub mod daemon_identity_query;

use std::collections::HashMap;

pub mod caller_context {
    include!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../src/hook/context.rs"
    ));
}

pub mod shared_uid_policy {
    include!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../src/redirect/policy.rs"
    ));
}

pub mod redirect {
    pub use crate::shared_uid_policy as policy;
}

pub mod monitor {
    // identity.rs 的中间层 hint 回查在夹具内取桩：harness 不模拟 hint 持久化，
    // 推断始终 miss（等价于 30 秒窗口内无同路径登记），归因落回进程身份。
    pub struct RecentPrivateOwnerIdentity {
        pub package_name: String,
        pub source: &'static str,
        pub confidence: &'static str,
        pub correlation_id: String,
    }

    pub fn remember_public_path_caller_hint_with_op_filter(
        _path: &str,
        _package: &str,
        _uid: i32,
        _source: &'static str,
        _confidence: &'static str,
        _filter: &str,
        _correlation: &str,
    ) -> String {
        String::new()
    }

    pub fn infer_recent_path_caller_identity(
        _path: &str,
        _user_id: i32,
    ) -> Option<RecentPrivateOwnerIdentity> {
        None
    }
}
pub mod log_identity {
    include!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../src/log_daemon/identity.rs"
    ));
}

pub mod platform {
    pub mod log_fields {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/log_fields.rs"
        ));
    }
    pub mod proc_identity {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/proc_identity.rs"
        ));
    }
    pub use proc_identity::process_start_time_ticks;
    pub mod module_paths {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/module_paths.rs"
        ));
    }
    pub mod errno {
        pub fn last() -> i32 {
            std::io::Error::last_os_error().raw_os_error().unwrap_or(-1)
        }
        pub fn text(code: i32) -> String {
            std::io::Error::from_raw_os_error(code).to_string()
        }
    }
    pub mod packages {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/packages.rs"
        ));
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    pub mod mount_namespace {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/mount_namespace.rs"
        ));
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    pub mod companion_socket {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/companion_socket.rs"
        ));
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    pub mod fs {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/fs.rs"
        ));
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    pub mod inotify {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/inotify.rs"
        ));
    }
    pub mod lru_cache {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/lru_cache.rs"
        ));
    }
    pub mod paths {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/paths.rs"
        ));
    }
    // paths 已按职责拆出同级模块；夹具用 include! 复用同一份实现，必须与
    // src/platform.rs 的模块清单保持一致，否则 include 进来的重导出会找不到模块。
    pub mod paths_alias {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/paths_alias.rs"
        ));
    }
    pub mod paths_roots {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/paths_roots.rs"
        ));
    }
    pub mod paths_rules {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/paths_rules.rs"
        ));
    }
    pub mod paths_safety {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/paths_safety.rs"
        ));
    }
    pub mod uid {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/uid.rs"
        ));
    }
    // domain.rs（夹具同源 include）调用 crate::platform::user_id_from_uid；
    // 与 src/platform.rs 一致地重导出，保持两侧调用路径相同。
    pub use uid::{ANDROID_USER_ID_OFFSET, user_id_from_uid};
    // inotify 的 FileChangeWaiter 经 super:: 引用 unique_fd；夹具的 platform 模块
    // 必须同步声明，否则 include 进来的 inotify 在夹具内解析不到该模块（CI 编译失败，
    // 而 Windows 本地因平台差异编译不出而被掩盖）。
    pub mod unique_fd {
        include!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../src/platform/unique_fd.rs"
        ));
    }
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub mod hyos_request {
    include!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../src/lifecycle/hyos_request.rs"
    ));
}

pub mod mount_timing {
    include!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../src/lifecycle/mount_timing.rs"
    ));
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub mod companion_policy {
    include!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../src/lifecycle/companion_policy.rs"
    ));
}

pub mod registered_process {
    include!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../src/mount_intent/identity.rs"
    ));
}

pub mod domain {
    include!(concat!(env!("CARGO_MANIFEST_DIR"), "/../../src/domain.rs"));
}

use domain::PathMapping;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum StorageBackendMode {
    Auto,
    Fuse,
    Namespace,
}

impl StorageBackendMode {
    fn parse(_value: Option<&str>, _legacy_fuse_enabled: bool) -> Self {
        Self::Auto
    }

    fn as_str(self) -> &'static str {
        match self {
            Self::Auto => "auto",
            Self::Fuse => "fuse",
            Self::Namespace => "namespace",
        }
    }
}

#[derive(Clone)]
struct UserProfile {
    is_enabled: bool,
    is_mapping_mode_only: bool,
    allowed_real_paths: Vec<String>,
    excluded_real_paths: Vec<String>,
    sandboxed_paths: Vec<String>,
    read_only_paths: Vec<String>,
    path_mappings: Vec<PathMapping>,
}

#[derive(Clone)]
struct AppProfile {
    user_profiles: HashMap<i32, UserProfile>,
}

#[derive(Clone, Default)]
struct MonitorFilterConfig {
    excluded_paths: Vec<String>,
    excluded_operations: Vec<String>,
}

struct SettingsState {
    is_file_monitor_enabled: bool,
    is_fuse_fix_enabled: bool,
    is_fuse_daemon_redirect_enabled: bool,
    storage_backend_mode: StorageBackendMode,
    monitor_backend: MonitorBackendMode,
    is_verbose_logging_enabled: bool,
    monitor_filters: MonitorFilterConfig,
    apps: HashMap<String, AppProfile>,
    should_log_summary: bool,
}

/// 与主仓库 `src/config.rs` 的同名类型语义一致：缺失/未知值回落默认 inotify。
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum MonitorBackendMode {
    #[default]
    Inotify,
    Ebpf,
}

impl MonitorBackendMode {
    pub fn parse(value: Option<&str>) -> Self {
        match value {
            Some("ebpf") => Self::Ebpf,
            _ => Self::Inotify,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Inotify => "inotify",
            Self::Ebpf => "ebpf",
        }
    }
}

impl SettingsState {
    fn new() -> Self {
        Self {
            is_file_monitor_enabled: false,
            is_fuse_fix_enabled: true,
            is_fuse_daemon_redirect_enabled: false,
            storage_backend_mode: StorageBackendMode::Auto,
            monitor_backend: MonitorBackendMode::Inotify,
            is_verbose_logging_enabled: false,
            monitor_filters: MonitorFilterConfig::default(),
            apps: HashMap::new(),
            should_log_summary: false,
        }
    }
}

mod ingest {
    include!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../src/config/ingest.rs"
    ));
}

fn relative_rule(path: &str, storage_root: &str) -> String {
    let (prefix, body) = path
        .strip_prefix('!')
        .map_or(("", path), |value| ("!", value));
    let relative = platform::paths::relative_child_path(body, storage_root).unwrap_or(body);
    format!("{prefix}{relative}")
}

pub fn normalize_app_config(package_name: &str, json: &str) -> serde_json::Value {
    let mut state = SettingsState::new();
    assert!(ingest::parse_app_config(&mut state, package_name, json));
    let app = state.apps.get(package_name).expect("parsed app profile");
    let mut users = serde_json::Map::new();

    for (user_id, profile) in &app.user_profiles {
        let root = platform::paths::storage_user_root_for_user(*user_id);
        let mut allowed: Vec<String> = profile
            .allowed_real_paths
            .iter()
            .map(|path| relative_rule(path, &root))
            .chain(
                profile
                    .excluded_real_paths
                    .iter()
                    .map(|path| format!("!{}", relative_rule(path, &root))),
            )
            .collect();
        allowed.sort_by(|left, right| {
            left.trim_start_matches('!')
                .to_ascii_lowercase()
                .cmp(&right.trim_start_matches('!').to_ascii_lowercase())
                .then_with(|| left.cmp(right))
        });
        let mappings: serde_json::Map<String, serde_json::Value> = profile
            .path_mappings
            .iter()
            .map(|mapping| {
                (
                    relative_rule(&mapping.request_path, &root),
                    serde_json::Value::String(relative_rule(&mapping.final_path, &root)),
                )
            })
            .collect();

        users.insert(
            user_id.to_string(),
            serde_json::json!({
                "enabled": profile.is_enabled,
                "mapping_mode_only": profile.is_mapping_mode_only,
                "allowed_real_paths": allowed,
                "excluded_real_paths": [],
                "sandboxed_paths": profile.sandboxed_paths.iter().map(|path| relative_rule(path, &root)).collect::<Vec<_>>(),
                "read_only_paths": profile.read_only_paths.iter().map(|path| relative_rule(path, &root)).collect::<Vec<_>>(),
                "path_mappings": mappings,
            }),
        );
    }
    serde_json::json!({ "users": users })
}

/// 全局配置解析结果，供外置测试断言解析失败时是否保留了原有开关。
#[derive(Debug, PartialEq, Eq)]
pub struct GlobalConfigOutcome {
    pub is_ok: bool,
    pub is_file_monitor_enabled: bool,
    pub is_fuse_fix_enabled: bool,
    pub is_fuse_daemon_redirect_enabled: bool,
    pub is_verbose_logging_enabled: bool,
}

/// 以给定的“上一次生效开关”为起点解析全局配置，返回解析结果与解析后的开关。
pub fn parse_global_config_from(
    previous: (bool, bool, bool, bool),
    json: &str,
) -> GlobalConfigOutcome {
    let (monitor, fuse_fix, fuse_daemon, verbose) = previous;
    let mut state = SettingsState::new();
    state.is_file_monitor_enabled = monitor;
    state.is_fuse_fix_enabled = fuse_fix;
    state.is_fuse_daemon_redirect_enabled = fuse_daemon;
    state.is_verbose_logging_enabled = verbose;

    let is_ok = ingest::parse_global_config(&mut state, json);
    if is_ok {
        // 旧字段已从 native 状态移除；fixture 保留字段仅用于验证旧调用方不会继续生效。
        state.is_fuse_daemon_redirect_enabled = false;
    }
    GlobalConfigOutcome {
        is_ok,
        is_file_monitor_enabled: state.is_file_monitor_enabled,
        is_fuse_fix_enabled: state.is_fuse_fix_enabled,
        is_fuse_daemon_redirect_enabled: state.is_fuse_daemon_redirect_enabled,
        is_verbose_logging_enabled: state.is_verbose_logging_enabled,
    }
}

pub fn parse_storage_backend_mode(json: &str, legacy_fuse_enabled: bool) -> &'static str {
    let mut state = SettingsState::new();
    state.is_fuse_daemon_redirect_enabled = legacy_fuse_enabled;
    assert!(ingest::parse_global_config(&mut state, json));
    state.storage_backend_mode.as_str()
}

/// 解析全局配置里的「监视采集方式」，供 Python 守卫用 JSON 夹具对齐 daemon 行为。
pub fn parse_monitor_backend(json: &str) -> &'static str {
    let mut state = SettingsState::new();
    assert!(ingest::parse_global_config(&mut state, json));
    state.monitor_backend.as_str()
}

/// 以给定的“上一次生效排除列表”为起点解析监视过滤配置，返回解析结果与解析后的列表。
pub fn parse_monitor_filters_from(
    previous_excluded_paths: &[&str],
    json: &str,
) -> (bool, Vec<String>) {
    let mut state = SettingsState::new();
    state.monitor_filters.excluded_paths = previous_excluded_paths
        .iter()
        .map(|path| (*path).to_string())
        .collect();

    let is_ok = ingest::parse_monitor_filter_config(&mut state, json);
    (is_ok, state.monitor_filters.excluded_paths.clone())
}
