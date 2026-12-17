use crate::config::SettingsHub;
use crate::domain::PathMapping;
use crate::platform::{self, module_paths};
use crate::redirect::policy;
use std::ffi::CString;

pub(super) struct SystemWriterContext {
    pub(super) is_system_writer: bool,
    pub(super) is_media_provider: bool,
    pub(super) is_monitor_bridge: bool,
    pub(super) should_install_fuse_fix: bool,
    pub(super) has_merged_writer_mappings: bool,
    pub(super) merged_writer_mappings: Vec<PathMapping>,
}

// 解析系统代写进程的重定向上下文，决定挂载或 Hook 模式
pub(super) fn resolve_system_writer_context(
    package_name: &str,
    app_uid: i32,
    config: &SettingsHub,
    should_redirect: &mut bool,
    should_monitor: &mut bool,
    is_system_writer_hook_redirect: &mut bool,
) -> SystemWriterContext {
    let is_media_provider = policy::is_media_provider_package(package_name);
    let is_monitor_bridge =
        policy::is_file_monitor_bridge_package(package_name) && !is_media_provider;
    let mut context = SystemWriterContext {
        is_system_writer: policy::is_system_writer_package(package_name),
        is_media_provider,
        is_monitor_bridge,
        should_install_fuse_fix: false,
        has_merged_writer_mappings: false,
        merged_writer_mappings: Vec::new(),
    };

    let is_file_monitor_enabled = config.is_file_monitor_enabled();
    if context.is_monitor_bridge && is_file_monitor_enabled && !*should_redirect {
        // 桥接进程默认降级为纯监视，避免影响 SAF/下载/MTP 代写识别链路。
        // 但仅在应用自身没有被显式启用时才降级：桥接进程也会对**自己**配置的路径
        // 发起原生写入（如下载提供器写 .xlDownload），若此处把已启用的
        // should_redirect 清零，挂载请求将变成零规则，FUSE 层拿不到
        // sandboxed_paths 沙盒策略，原生 mkdir/open 直接穿透到真实存储
        // （2026-10-21 真机：com.android.providers.downloads 配置了
        // sandboxed_paths=[.xlDownload]，仍被真实创建即源于此）。
        *is_system_writer_hook_redirect = false;
        if !*should_monitor {
            *should_monitor = true;
        }
        log::info!("monitor bridge on pkg={} uid={}", package_name, app_uid);
    } else if context.is_monitor_bridge && is_file_monitor_enabled {
        log::info!(
            "monitor bridge keeps app redirect pkg={} uid={} (app has enabled profile)",
            package_name,
            app_uid
        );
    }

    if !context.is_system_writer {
        return context;
    }

    policy::refresh_shared_uid_cache();
    context.merged_writer_mappings = config.get_merged_path_mappings_for_user(app_uid);
    context.has_merged_writer_mappings = !context.merged_writer_mappings.is_empty();

    let has_enabled_apps = config.has_effective_enabled_redirect_apps_for_user(app_uid);

    // 配置变更后 MediaProvider 进程可能继续运行。
    // 热启用后的文件查询与 Java 写入需要采用相同的调用方规则。
    if context.is_media_provider || context.has_merged_writer_mappings || has_enabled_apps {
        *should_redirect = true;
        *is_system_writer_hook_redirect = true;
    } else {
        *should_redirect = false;
        *is_system_writer_hook_redirect = false;
    }
    if !*should_monitor && context.is_media_provider && is_file_monitor_enabled {
        *should_monitor = true;
    }
    // MediaProvider 可能早于应用配置启动；始终预装 media-runtime native hook，
    // 后续 mkdir/mkdirat 仍按调用方和实时完整路径配置决定重定向或原样放行。
    context.should_install_fuse_fix = context.is_media_provider;

    if context.has_merged_writer_mappings {
        log::info!(
            "writer map-mode on merged={} (per-caller hook)",
            context.merged_writer_mappings.len()
        );
    } else if has_enabled_apps {
        log::info!("writer map-mode on: effective enabled apps exist, caller default redirect");
    } else if context.is_media_provider {
        log::info!("writer hooks ready for future media caller profiles");
    } else {
        log::info!("writer map-mode skip: no enabled apps, fallback monitor/bypass");
    }

    context
}

pub(super) fn should_defer_media_boot_extras(
    is_media_provider_context: bool,
    is_system_writer_hook_redirect: bool,
    should_install_fuse_fix: bool,
) -> bool {
    should_defer_media_boot_extras_for_state(
        is_media_provider_context,
        is_system_writer_hook_redirect,
        should_install_fuse_fix,
        platform::is_boot_completed(),
    )
}

pub(super) fn should_defer_media_boot_extras_for_state(
    is_media_provider_context: bool,
    is_system_writer_hook_redirect: bool,
    should_install_fuse_fix: bool,
    is_boot_completed: bool,
) -> bool {
    is_media_provider_context
        && (is_system_writer_hook_redirect || should_install_fuse_fix)
        && !is_boot_completed
}

/// Android 17 的 MediaProvider 是惰性启动：specialize 早于开机完成，且 heal
/// 在 API 37+ 不重启 Provider。此时不能清掉 fuse fix 武装标志，否则早启动
/// 死胡同；`fuse_fix.rs` 在 boot 完成前不消耗重试，等待 libfuse_jni/dlopen。
pub(super) fn should_keep_fuse_fix_armed_before_boot() -> bool {
    crate::platform::android_api_level() >= 37
}

pub(super) fn should_install_java_hook_for_writer(context: &SystemWriterContext) -> bool {
    if super::mp_hooks_disabled() {
        return false;
    }
    // MediaProvider 的 ContentValues 路径补丁需要 Java hook。Android 13
    // 上 MediaProvider 可能在模块配置写入前就已经启动，且测试/部分设备
    // 不能安全重启该进程；因此 Java mutation hook 需要在 MediaProvider
    // 首次 specialize 时预装。真正是否改写路径仍由 native callback 按
    // caller uid 和实时配置决定，这里不扩大普通应用或 native/PLT hook。
    //
    // 判定只看进程身份，与启用应用数、monitor 开关、boot 推迟状态都无关：
    // 这三项曾作为参数传入却从未参与判定，容易被误读成「零启用应用时不装
    // hook」。实际上只要 MediaProvider 走到这里就一定会装，因此
    // `state_absent` 只能说明 specialize 未执行到此处，而非配置导致跳过。
    context.is_system_writer && context.is_media_provider
}

/// 记录 MediaProvider Java hook 的安装结果，供失败后排查读取。
///
/// 系统代写进程只输出 logcat、不写模块日志文件，而 MediaProvider 的 specialize
/// 往往发生在测试流清空 logcat 之前，安装结果事后在两边都取不到。落盘后即可区分
/// 「hook 从未安装」与「已安装但未触发」这两种需要相反修复的情况。
///
/// 按 PID 分别保留状态，避免另一用户的 Provider 覆盖当前进程的就绪凭据；
/// 无后缀文件仅保留最新记录供诊断和旧版读取者使用。
///
/// 同时记录 boot id 和进程启动时钟。本文件位于跨重启保留的 `logs/` 下，PID 会在
/// 同一次开机内复用；两者共同区分当前进程实例与遗留记录。
pub(super) fn record_media_hook_install_state(stage: &str) {
    let path = module_paths::MEDIA_HOOK_INSTALL_STATE_FILE;
    if let Some(parent) = std::path::Path::new(path).parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let boot_completed = platform::is_boot_completed();
    let pid = std::process::id();
    let boot_id = platform::read_boot_id();
    let boot_id = if boot_id.is_empty() {
        "unknown".to_string()
    } else {
        boot_id
    };
    let start_ticks = platform::process_start_time_ticks(pid.cast_signed())
        .map_or_else(|| "unknown".to_string(), |ticks| ticks.to_string());
    let record = format!(
        "stage={stage} pid={pid} boot_id={boot_id} start_ticks={start_ticks} boot_completed={boot_completed}\n"
    );
    for path in [format!("{path}.{pid}"), path.to_string()] {
        let _ = std::fs::write(&path, record.as_bytes());
        if let Ok(c_path) = CString::new(path) {
            // SAFETY: CString 在调用期间有效，chmod 只调整该记录文件的权限。
            unsafe {
                libc::chmod(c_path.as_ptr(), 0o644);
            }
        }
    }
}

pub(super) fn mark_media_hook_deferred() {
    let path = module_paths::MEDIA_HOOK_DEFERRED_FILE;
    if let Some(parent) = std::path::Path::new(path).parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let _ = std::fs::write(path, b"1\n");
    if let Ok(c_path) = CString::new(path) {
        unsafe {
            libc::chmod(c_path.as_ptr(), 0o644);
        }
    }
}
