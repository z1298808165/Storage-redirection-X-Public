mod caller;
pub mod companion_api;
pub(crate) mod config_watcher;
mod context;
mod diagnostic;
mod entries;
mod fuse_fix;
mod jni_query;
mod media_fuse;
mod monitor;
mod ops;
mod path;
mod reload;
mod runtime;
pub mod stats;
mod util;

use crate::platform;
use std::ffi::CStr;

pub(crate) use caller::{enter_java_caller_scope, exit_java_caller_scope};
#[cfg(test)]
pub(crate) use context::set_request_identity;
pub(crate) use context::{
    current_request_identity, enter_explicit_caller_decision, enter_path_owner_inference_disabled,
    enter_provider_passthrough, enter_provider_virtual_scope, exit_provider_passthrough,
    exit_provider_virtual_scope, get_binder_saved_caller_package,
    get_current_caller_shared_user_id, is_binder_identity_cleared, is_caller_attribution_stopped,
    is_current_caller_scope_active, is_explicit_caller_decision_active,
    is_path_owner_inference_disabled, is_provider_passthrough_active,
    is_provider_virtual_scope_active, pop_current_caller_scope, process_mapped_dir_count,
    process_mapped_dir_target, provider_passthrough_virtual_dir_target,
    provider_passthrough_virtual_query_dir, provider_passthrough_virtual_query_target,
    push_current_caller_scope, remember_process_mapped_dir,
    remember_provider_passthrough_virtual_dir,
};
pub(crate) use context::{pop_scanned_file, push_scanned_file};
pub(crate) use jni_query::{
    cursor_row_action, is_redirect_enabled_for_caller_uid, path_exists_for_cursor_row,
    resolve_download_media_placeholder_path_for_caller, resolve_media_store_direct_path_for_caller,
    resolve_open_storage_path_for_caller, rewrite_cursor_storage_path_for_caller,
    rewrite_media_store_bucket_id_for_caller, rewrite_media_store_storage_path_for_caller,
    should_hide_cursor_storage_path_for_caller, storage_path_exists_by_syscall,
};
pub(crate) use media_fuse::{
    record_read_only_fuse_operation, should_allow_own_android_private_path_access,
    should_allow_public_mapping_target_access,
};
pub(crate) use ops::mutation::remember_provider_redirect_source_directory;
pub use stats::InterceptHub;

pub(crate) fn refresh_runtime_config_from_settings() {
    let hub = InterceptHub::instance();
    hub.refresh_monitor_runtime_config();
    fuse_fix::refresh_runtime_config();
    let package_name = hub.get_package_name();
    if hub.is_runtime_hook_initialized()
        && !package_name.is_empty()
        && platform::is_boot_completed()
    {
        fuse_fix::install_if_enabled(&package_name);
    }
}

pub(crate) fn refresh_runtime_config_after_disk_change() {
    reload::force_after_disk_change();
    refresh_runtime_config_from_settings();
}

pub(crate) fn refresh_runtime_config_throttled() {
    if context::ReentryGuard::is_reentrant() {
        return;
    }

    let _guard = context::ReentryGuard::enter();
    if matches!(
        reload::poll_or_check_throttled(),
        reload::RuntimeReloadCheck::Skipped
    ) {
        return;
    }
    refresh_runtime_config_from_settings();
}

/// 配置指纹复查间隔：事件通道在线时永不复查，不可用时退回 1 秒。
///
/// 供写入侧自检与 jni 查询路径共用，保证三处只有一套节流判据。
pub(crate) fn fallback_reload_interval_ms() -> i64 {
    reload::fallback_reload_interval_ms()
}

/// 共享节流阀的配置变更轮询，供 hook 决策路径内直接调用。
///
/// 不走 [`context::ReentryGuard`]：调用方本来就运行在 hook 决策内部（与
/// `process_system_writer_redirect` 的磁盘变更检查一致），再入守卫会把每次
/// 调用都判成重入而永远跳过轮询。返回 true 表示 SettingsHub 已重载，
/// 调用方需要据此重建自己持有的规则视图（如 PathRouter）。
pub(crate) fn poll_config_reload_throttled() -> bool {
    reload::poll_or_check_throttled().did_reload()
}

fn refresh_runtime_config_from_native_reentrant() {
    let did_reload = reload::poll_or_check_throttled().did_reload();

    if did_reload {
        log::debug!("runtime config refreshed from native reentrant path");
    }
    InterceptHub::instance().refresh_monitor_runtime_config();
    fuse_fix::sync_runtime_enabled_from_settings();
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn srx_refresh_runtime_config_from_native() {
    if context::ReentryGuard::is_reentrant() {
        refresh_runtime_config_from_native_reentrant();
        return;
    }
    refresh_runtime_config_throttled();
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn srx_should_allow_fuse_private_owner_sqlite_access(
    path: *const libc::c_char,
    caller_uid: u32,
) -> bool {
    if path.is_null() {
        return false;
    }

    let path = unsafe { CStr::from_ptr(path) }.to_string_lossy();
    media_fuse::should_allow_private_owner_sqlite_access(&path, caller_uid.cast_signed())
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn srx_should_allow_fuse_public_mapping_access(
    path: *const libc::c_char,
    caller_uid: u32,
) -> bool {
    if path.is_null() {
        return false;
    }

    let path = unsafe { CStr::from_ptr(path) }.to_string_lossy();
    media_fuse::should_allow_public_mapping_target_access(&path, caller_uid.cast_signed())
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn srx_should_allow_fuse_own_android_private_path_access(
    path: *const libc::c_char,
    caller_uid: u32,
) -> bool {
    if path.is_null() {
        return false;
    }

    // SAFETY: 此函数只读取入参指向的 C 字符串且边界由 FFI 调用方保证，非空已在上方校验。
    let path = unsafe { CStr::from_ptr(path) }.to_string_lossy();
    media_fuse::should_allow_own_android_private_path_access(&path, caller_uid.cast_signed())
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn srx_should_force_fuse_userspace_private_owner_sqlite(
    path: *const libc::c_char,
) -> bool {
    if path.is_null() {
        return false;
    }

    let path = unsafe { CStr::from_ptr(path) }.to_string_lossy();
    media_fuse::should_force_userspace_for_private_owner_sqlite_path(&path)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn srx_prepare_fuse_private_owner_sqlite_sidecar(
    path: *const libc::c_char,
) -> bool {
    if path.is_null() {
        return false;
    }

    let path = unsafe { CStr::from_ptr(path) }.to_string_lossy();
    media_fuse::prepare_private_owner_sqlite_sidecar(&path)
}

pub fn install_fuse_fix_if_enabled(package_name: &str) {
    fuse_fix::install_if_enabled(package_name);
}
