use super::{MonitorFilterConfig, SettingsHub, SettingsState};
use crate::config::{
    DaemonMonitorConfigSnapshot, DaemonReconcileConfigSnapshot, MonitorAppSpec,
    ResolvedUserProfile, ResolvedUserProfileFlags, UserProfile, UserRedirectEnablement,
};
use crate::platform;
use crate::platform::lru_cache::LruCache;
use crate::redirect::policy;
use std::cell::RefCell;
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{LazyLock, Mutex};

const SELF_PACKAGE_NAME: &str = "com.storage.redirect.x";

// 优化：监控路径匹配缓存
const MONITOR_PATH_CACHE_SIZE: usize = 128;
const MONITOR_DECISION_LOG_STEP: u64 = 1024;

struct MonitorPathMatchCache {
    config_version: u64,
    entries: LruCache<String, bool>,
}

impl MonitorPathMatchCache {
    fn new() -> Self {
        Self {
            config_version: 0,
            entries: LruCache::new(MONITOR_PATH_CACHE_SIZE),
        }
    }

    fn prepare_version(&mut self, config_version: u64) -> bool {
        if self.config_version == config_version {
            return true;
        }
        if config_version < self.config_version {
            return false;
        }
        self.config_version = config_version;
        self.entries.clear();
        true
    }

    /// 接收借用的键，命中已有键时只原地更新值，不再产生任何分配。
    fn insert(&mut self, key: &str, value: bool) {
        self.entries.insert(key.to_string(), value);
    }

    fn get(&mut self, key: &str) -> Option<bool> {
        self.entries.get(&key.to_string())
    }
}

thread_local! {
    // 事件热路径复用键缓冲，避免每条监控记录都重新分配缓存键。
    static MONITOR_CACHE_KEY_BUF: RefCell<String> = RefCell::new(String::new());
}

static MONITOR_PATH_MATCH_CACHE: LazyLock<Mutex<MonitorPathMatchCache>> =
    LazyLock::new(|| Mutex::new(MonitorPathMatchCache::new()));
static SYSTEM_WRITER_MONITOR_LOG_COUNT: AtomicU64 = AtomicU64::new(0);
static BRIDGE_MONITOR_LOG_COUNT: AtomicU64 = AtomicU64::new(0);
static UI_MONITOR_LOG_COUNT: AtomicU64 = AtomicU64::new(0);
static APP_MONITOR_LOG_COUNT: AtomicU64 = AtomicU64::new(0);

fn should_log_monitor_decision(counter: &AtomicU64) -> bool {
    let count = counter.fetch_add(1, Ordering::Relaxed) + 1;
    count == 1 || count.is_multiple_of(MONITOR_DECISION_LOG_STEP)
}

impl SettingsHub {
    // quality-allow(lint-suppression): 仅 daemon 使用的调用方不会出现在 cdylib 构建中。
    #[allow(dead_code)]
    pub fn get_daemon_reconcile_config_snapshot(&self) -> DaemonReconcileConfigSnapshot {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        let snapshot = DaemonReconcileConfigSnapshot {
            apps: if state.is_loaded {
                state.apps.clone()
            } else {
                HashMap::new()
            },
            storage_backend_mode: state.storage_backend_mode,
            is_file_monitor_enabled: state.is_file_monitor_enabled,
        };
        drop(state);
        snapshot
    }

    pub fn get_resolved_user_profile_snapshot(
        &self,
        package_name: &str,
        app_uid: i32,
    ) -> Option<ResolvedUserProfile> {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        let (user_id, user) = find_enabled_user_profile(&state, package_name, app_uid)?;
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

    pub fn get_resolved_user_profile_flags(
        &self,
        package_name: &str,
        app_uid: i32,
    ) -> Option<ResolvedUserProfileFlags> {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        let (_, user) = find_enabled_user_profile(&state, package_name, app_uid)?;
        Some(ResolvedUserProfileFlags {
            is_mapping_mode_only: user.is_mapping_mode_only,
        })
    }

    pub fn is_file_monitor_enabled(&self) -> bool {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        state.is_file_monitor_enabled
    }

    pub fn is_fuse_fix_enabled(&self) -> bool {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        state.is_fuse_fix_enabled
    }

    pub fn storage_backend_mode(&self) -> super::StorageBackendMode {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        state.storage_backend_mode
    }

    /// 文件监视采集后端的用户配置值。实际生效可能因 eBPF 不可用而回退，
    /// 以 daemon 写出的运行状态文件为准。
    // quality-allow(lint-suppression): 该方法只由 daemon 二进制调用，cdylib 目标不会使用。
    #[allow(dead_code)]
    pub fn monitor_backend(&self) -> super::MonitorBackendMode {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        state.monitor_backend
    }

    pub fn should_redirect(&self, package_name: &str, app_uid: i32) -> bool {
        self.get_resolved_user_profile_flags(package_name, app_uid)
            .is_some()
    }

    pub fn is_user_profile_enabled_in_memory(&self, package_name: &str, user_id: i32) -> bool {
        if package_name.is_empty() || user_id < 0 {
            return false;
        }
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        if !state.is_loaded {
            return false;
        }
        state
            .apps
            .get(package_name)
            .and_then(|app| app.user_profiles.get(&user_id))
            .is_some_and(|profile| profile.is_enabled)
    }

    pub fn get_user_redirect_enablement(
        &self,
        package_name: &str,
        app_uid: i32,
        user_id: i32,
    ) -> UserRedirectEnablement {
        let memory_flags = self.get_resolved_user_profile_flags(package_name, app_uid);
        let raw_flags = self.get_user_flags_in_raw_config(package_name, user_id);
        UserRedirectEnablement {
            enabled_in_memory: memory_flags.is_some(),
            has_raw_config: raw_flags.has_config,
            enabled_in_raw: raw_flags.is_enabled,
            is_mapping_mode_only: memory_flags
                .map(|profile| profile.is_mapping_mode_only)
                .unwrap_or(false)
                || raw_flags.is_mapping_mode_only,
        }
    }

    pub fn should_monitor(&self, package_name: &str, app_uid: i32) -> bool {
        if package_name == SELF_PACKAGE_NAME {
            return false;
        }

        let (is_loaded, is_file_monitor_enabled) = {
            let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
            (state.is_loaded, state.is_file_monitor_enabled)
        };

        if !is_loaded || !is_file_monitor_enabled {
            return false;
        }

        if policy::is_system_writer_package(package_name) {
            if should_log_monitor_decision(&SYSTEM_WRITER_MONITOR_LOG_COUNT) {
                log::info!(
                    "monitor on: writer proc pkg={} uid={}",
                    package_name,
                    app_uid
                );
            }
            return true;
        }

        if policy::is_file_monitor_bridge_package(package_name) {
            if should_log_monitor_decision(&BRIDGE_MONITOR_LOG_COUNT) {
                log::info!(
                    "monitor on: bridge proc pkg={} uid={}",
                    package_name,
                    app_uid
                );
            }
            return true;
        }

        if policy::is_file_monitor_ui_package(package_name) {
            if should_log_monitor_decision(&UI_MONITOR_LOG_COUNT) {
                log::info!("monitor on: ui proc pkg={} uid={}", package_name, app_uid);
            }
            return true;
        }

        if crate::config::should_capture_unconfigured_app(package_name, app_uid, true) {
            if should_log_monitor_decision(&APP_MONITOR_LOG_COUNT) {
                log::info!(
                    "monitor on: app passthrough proc pkg={} uid={} source=fuse_monitor_only",
                    package_name,
                    app_uid
                );
            }
            return true;
        }

        false
    }

    // quality-allow(lint-suppression): 仅 daemon 使用的调用方不会出现在 cdylib 构建中。
    #[allow(dead_code)]
    pub fn get_daemon_monitor_config_snapshot(&self) -> DaemonMonitorConfigSnapshot {
        let (apps, is_file_monitor_enabled) = {
            let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
            if !state.is_loaded {
                return DaemonMonitorConfigSnapshot {
                    app_specs: Vec::new(),
                    is_file_monitor_enabled: false,
                };
            }
            (state.apps.clone(), state.is_file_monitor_enabled)
        };
        if apps.is_empty() {
            return DaemonMonitorConfigSnapshot {
                app_specs: Vec::new(),
                is_file_monitor_enabled,
            };
        }

        let mut specs = Vec::new();
        for (package_name, app) in &apps {
            if package_name == SELF_PACKAGE_NAME || policy::is_system_writer_package(package_name) {
                continue;
            }
            for (user_id, profile) in &app.user_profiles {
                specs.push(MonitorAppSpec {
                    package_name: package_name.clone(),
                    user_id: *user_id,
                    is_enabled: profile.is_enabled,
                    is_mapping_mode_only: profile.is_mapping_mode_only,
                    allowed_real_paths: profile.allowed_real_paths.clone(),
                    excluded_real_paths: profile.excluded_real_paths.clone(),
                    sandboxed_paths: profile.sandboxed_paths.clone(),
                    read_only_paths: profile.read_only_paths.clone(),
                    path_mappings: profile.path_mappings.clone(),
                });
            }
        }
        specs.sort_by(|left, right| {
            left.user_id
                .cmp(&right.user_id)
                .then_with(|| left.package_name.cmp(&right.package_name))
        });
        DaemonMonitorConfigSnapshot {
            app_specs: specs,
            is_file_monitor_enabled,
        }
    }

    pub fn has_enabled_redirect_apps_for_user(&self, app_uid: i32) -> bool {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        if !state.is_loaded {
            return false;
        }
        let user_id = platform::user_id_from_uid(app_uid);
        for app in state.apps.values() {
            if let Some(user) = app.user_profiles.get(&user_id)
                && user.is_enabled
            {
                return true;
            }
        }
        false
    }

    pub fn has_effective_enabled_redirect_apps_for_user(&self, app_uid: i32) -> bool {
        if self.has_enabled_redirect_apps_for_user(app_uid) {
            return true;
        }

        let user_id = platform::user_id_from_uid(app_uid);
        self.has_any_enabled_user_profile_in_raw_config(user_id)
    }

    pub fn has_enabled_read_only_paths_for_user(&self, user_id: i32) -> bool {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        if !state.is_loaded || user_id < 0 {
            return false;
        }
        state.apps.values().any(|app| {
            app.user_profiles.get(&user_id).is_some_and(|profile| {
                profile.is_enabled && profile.read_only_paths.iter().any(|path| !path.is_empty())
            })
        })
    }

    pub fn get_app_count(&self) -> usize {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        state.apps.len()
    }

    pub fn should_filter_monitor_record(&self, path: &str, operation: &str) -> bool {
        let state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        should_filter_monitor_record_locked_for_version(
            &state.monitor_filters,
            self.config_version(),
            path,
            operation,
        )
    }
}

fn find_enabled_user_profile<'a>(
    state: &'a SettingsState,
    package_name: &str,
    app_uid: i32,
) -> Option<(i32, &'a UserProfile)> {
    if !state.is_loaded || package_name == SELF_PACKAGE_NAME {
        return None;
    }
    let app = state.apps.get(package_name)?;
    let user_id = platform::user_id_from_uid(app_uid);
    let user = app.user_profiles.get(&user_id)?;
    user.is_enabled.then_some((user_id, user))
}

fn should_filter_monitor_record_locked_for_version(
    filters: &MonitorFilterConfig,
    config_version: u64,
    path: &str,
    operation: &str,
) -> bool {
    let normalized_path = crate::platform::paths::normalize(path);
    // 调用方只传入内部规范化的小写操作名，避免在事件热路径重复分配。
    let op = operation;

    MONITOR_CACHE_KEY_BUF.with(|buf| {
        let mut cache_key = buf.borrow_mut();
        cache_key.clear();
        cache_key.push_str(&normalized_path);
        cache_key.push('|');
        cache_key.push_str(op);

        // 优化：为高频路径和操作组合提供快速缓存查找
        if let Ok(mut cache) = MONITOR_PATH_MATCH_CACHE.try_lock()
            && cache.prepare_version(config_version)
            && let Some(cached_result) = cache.get(cache_key.as_str())
        {
            return cached_result;
        }

        let path_matched = filters
            .excluded_paths
            .iter()
            .any(|rule| monitor_path_filter_matches(rule, &normalized_path));

        let op_matched = filters
            .excluded_operations
            .iter()
            .any(|rule| monitor_operation_filter_matches(rule, op));

        let result = path_matched || op_matched;

        // 优化：缓存匹配结果
        if let Ok(mut cache) = MONITOR_PATH_MATCH_CACHE.try_lock()
            && cache.prepare_version(config_version)
        {
            cache.insert(cache_key.as_str(), result);
        }

        result
    })
}

fn monitor_path_filter_matches(rule: &str, path: &str) -> bool {
    if rule.is_empty() || path.is_empty() {
        return false;
    }
    if !has_monitor_path_wildcard(rule) {
        return crate::platform::paths::is_same_or_child(path, rule);
    }
    if crate::platform::paths::matches(rule, path, true) {
        return true;
    }
    if let Some(base) = rule.strip_suffix("/**") {
        return crate::platform::paths::matches(base, path, true);
    }
    false
}

fn has_monitor_path_wildcard(pattern: &str) -> bool {
    pattern.contains('*') || pattern.contains('?')
}

fn monitor_operation_filter_matches(rule: &str, operation: &str) -> bool {
    if rule.is_empty() || operation.is_empty() {
        return false;
    }
    crate::platform::paths::matches(rule, operation, false)
}
