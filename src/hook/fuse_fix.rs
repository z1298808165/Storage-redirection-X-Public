use super::runtime;
use crate::config::SettingsHub;
use crate::platform::elf_img::ElfImg;
use crate::platform::module_paths;
use crate::redirect::policy;
use std::ffi::c_void;
use std::mem::size_of;
use std::sync::Mutex;
use std::sync::RwLock;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU32, Ordering};

const LIB_FUSE_JNI: &str = "libfuse_jni.so";
const EQUALS_IGNORE_CASE_NDK_SYMBOL: &str =
    "_ZN7android4base16EqualsIgnoreCaseENSt6__ndk117basic_string_viewIcNS1_11char_traitsIcEEEES5_";
const EQUALS_IGNORE_CASE_STD_SYMBOL: &str =
    "_ZN7android4base16EqualsIgnoreCaseENSt3__117basic_string_viewIcNS1_11char_traitsIcEEEES5_";

const IS_APP_ACCESSIBLE_PATH_SYMBOLS: &[&str] = &[
    "_ZN13mediaprovider4fuseL22is_app_accessible_pathEP4fuseRKNSt6__ndk112basic_stringIcNS3_11char_traitsIcEENS3_9allocatorIcEEEEj",
    "_ZN13mediaprovider4fuseL22is_app_accessible_pathEP4fuseRKNSt3__112basic_stringIcNS3_11char_traitsIcEENS3_9allocatorIcEEEEj",
];
const IS_USER_ACCESSIBLE_PATH_SYMBOLS: &[&str] = &[
    "_ZN13mediaprovider4fuseL23is_user_accessible_pathEP8fuse_reqPK4fuseRKNSt6__ndk112basic_stringIcNS6_11char_traitsIcEENS6_9allocatorIcEEEE",
    "_ZN13mediaprovider4fuseL23is_user_accessible_pathEP8fuse_reqPK4fuseRKNSt3__112basic_stringIcNS6_11char_traitsIcEENS6_9allocatorIcEEEE",
];
const IS_PACKAGE_OWNED_PATH_SYMBOLS: &[&str] = &[
    "_ZL21is_package_owned_pathRKNSt6__ndk112basic_stringIcNS_11char_traitsIcEENS_9allocatorIcEEEES7_",
    "_ZL21is_package_owned_pathRKNSt3__112basic_stringIcNS_11char_traitsIcEENS_9allocatorIcEEEES7_",
];
const IS_BPF_BACKING_PATH_SYMBOLS: &[&str] = &[
    "_ZL19is_bpf_backing_pathRKNSt6__ndk112basic_stringIcNS_11char_traitsIcEENS_9allocatorIcEEEE",
    "_ZL19is_bpf_backing_pathRKNSt3__112basic_stringIcNS_11char_traitsIcEENS_9allocatorIcEEEE",
];
const SHOULD_OPEN_WITH_FUSE_SYMBOLS: &[&str] = &[
    "_ZN13mediaprovider4fuse10FuseDaemon18ShouldOpenWithFuseEibRKNSt6__ndk112basic_stringIcNS2_11char_traitsIcEENS2_9allocatorIcEEEE",
    "_ZN13mediaprovider4fuse10FuseDaemon18ShouldOpenWithFuseEibRKNSt3__112basic_stringIcNS2_11char_traitsIcEENS2_9allocatorIcEEEE",
];
static INSTALL_ATTEMPTED: AtomicBool = AtomicBool::new(false);
static COMPARE_HOOKS_REGISTERED: AtomicBool = AtomicBool::new(false);
static COMPARE_HOOKS_REFRESHED: AtomicBool = AtomicBool::new(false);
static COMPARE_HOOKS_PATCHED_DIRECT: AtomicBool = AtomicBool::new(false);
static DISABLED_LOGGED: AtomicBool = AtomicBool::new(false);
static LAST_RUNTIME_ENABLED: AtomicBool = AtomicBool::new(true);
static TARGET_ENABLED: AtomicBool = AtomicBool::new(false);
static TARGET_PACKAGE: RwLock<String> = RwLock::new(String::new());
static COMPARE_PATCH_LOCK: Mutex<()> = Mutex::new(());
static RETRY_COUNT: AtomicU32 = AtomicU32::new(0);
static LONG_TAIL_RETRY_MS: AtomicI64 = AtomicI64::new(i64::MIN / 2);
const MAX_RETRY_COUNT: u32 = 16;
// 重试预算耗尽后的长尾重试间隔：fuse_jni 由 FuseDaemonThread 按需 dlopen，
// 加载时机不受 MP 流量控制（2026-10-30 A17 模拟器实测：首批 open 耗尽 16 次，
// FuseDaemonThread 启动在其后），长尾重试保证零宽修复在 fuse_jni 映射后仍能
// 装上。只影响零宽修复自身的安装可靠性，不涉及其它功能。
const LONG_TAIL_RETRY_INTERVAL_MS: i64 = 10 * 60 * 1000;

unsafe extern "C" {
    fn srx_fuse_fix_install(
        is_app_accessible_path: *mut c_void,
        is_user_accessible_path: *mut c_void,
        is_package_owned_path: *mut c_void,
        is_bpf_backing_path: *mut c_void,
        should_open_with_fuse: *mut c_void,
        reply_open_slot: *mut c_void,
        reply_create_slot: *mut c_void,
        passthrough_enable_slot: *mut c_void,
        passthrough_open_slot: *mut c_void,
        allow_process_wide_fallback: bool,
    ) -> i32;
    fn srx_fuse_fix_is_installed() -> bool;
    fn srx_fuse_fix_set_enabled(enabled: bool);
    fn srx_fuse_fix_strcasecmp(lhs: *const libc::c_char, rhs: *const libc::c_char) -> libc::c_int;
    fn srx_fuse_fix_equals_ignore_case(lhs: usize, rhs: usize) -> bool;
}

pub fn install_if_enabled(package_name: &str) {
    let uid = std::os::unix::process::uid().cast_signed();
    if !policy::is_media_provider_package(package_name) && !policy::is_shared_uid_process(uid) {
        return;
    }
    mark_target_package(package_name);
    install_target_if_enabled();
}

pub fn retry_if_target_enabled() {
    if !TARGET_ENABLED.load(Ordering::Relaxed) {
        return;
    }
    install_target_if_enabled();
}

/// 成功加载库是新的安装机会，不受此前「库尚未出现」的退避预算限制。
pub(crate) fn retry_after_late_load() {
    RETRY_COUNT.store(0, Ordering::Relaxed);
    LONG_TAIL_RETRY_MS.store(i64::MIN / 2, Ordering::Relaxed);
    retry_if_target_enabled();
}

pub fn refresh_runtime_config() {
    let enabled = sync_runtime_enabled_from_settings();
    if TARGET_ENABLED.load(Ordering::Relaxed) && !unsafe { srx_fuse_fix_is_installed() } {
        log::info!(
            "media fuse compatibility runtime refresh enabled={}, retry install for active target",
            enabled
        );
        install_target_if_enabled();
    }
}

/// 记录 `libfuse_jni.so` 尚未加载导致的跳过与重试。
///
/// 该库由媒体提供者的 FUSE daemon 按需 dlopen，模块加载早于 FUSE daemon 启动时拿不到它属于
/// 预期情况，重试上限内的每次调用都会走到这里。因此只有首次按 warn 记录，后续重试降到
/// debug，重试预算耗尽时补一条 info，避免同一进程把成功路径的告警刷成噪声。
fn log_fuse_library_pending(prefix: &str) {
    let attempt = RETRY_COUNT.load(Ordering::Relaxed);
    if attempt == 0 {
        log::warn!("{prefix}: {} not loaded", LIB_FUSE_JNI);
    } else if attempt.saturating_add(1) >= MAX_RETRY_COUNT {
        log::info!(
            "{prefix}: {} not loaded, retries exhausted count={}",
            LIB_FUSE_JNI,
            attempt.saturating_add(1)
        );
    } else {
        log::debug!(
            "{prefix}: {} not loaded, retry={}",
            LIB_FUSE_JNI,
            attempt.saturating_add(1)
        );
    }
}

pub(super) fn sync_runtime_enabled_from_settings() -> bool {
    let enabled = SettingsHub::instance().is_fuse_fix_enabled();
    unsafe {
        srx_fuse_fix_set_enabled(enabled);
    }
    let installed = unsafe { srx_fuse_fix_is_installed() };
    let previous_enabled = LAST_RUNTIME_ENABLED.swap(enabled, Ordering::Relaxed);
    if previous_enabled != enabled {
        let package_name = TARGET_PACKAGE
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone();
        log::info!(
            "fuse fix runtime enabled={} installed={} target={} pkg={}",
            enabled,
            installed,
            TARGET_ENABLED.load(Ordering::Relaxed),
            package_name
        );
        if enabled && !previous_enabled {
            log::info!(
                "fuse fix re-enabled in media provider process without provider restart installed={} pkg={}",
                installed,
                package_name
            );
        }
    }
    if enabled {
        DISABLED_LOGGED.store(false, Ordering::Relaxed);
    }
    enabled
}

fn mark_target_package(package_name: &str) {
    TARGET_ENABLED.store(true, Ordering::Relaxed);
    let mut target = TARGET_PACKAGE
        .write()
        .unwrap_or_else(|err| err.into_inner());
    if target.is_empty() {
        *target = package_name.to_string();
    }
}

fn install_target_if_enabled() {
    let enabled = sync_runtime_enabled_from_settings();
    if unsafe { srx_fuse_fix_is_installed() } {
        INSTALL_ATTEMPTED.store(true, Ordering::Relaxed);
        return;
    }
    let native_probe = crate::platform::system_property_get("debug.srx.fuse_probe")
        .or_else(|| crate::platform::system_property_get("persist.debug.srx.fuse_probe"))
        .or_else(|| std::fs::read_to_string(module_paths::FUSE_PROBE_FILE).ok())
        .map(|probe| probe.trim().to_string())
        .filter(|probe| {
            matches!(
                probe.as_str(),
                "core"
                    | "extended"
                    | "all"
                    | "all_compare"
                    | "late"
                    | "reply"
                    | "passthrough"
                    | "openwithfuse"
            )
        });
    if let Some(probe) = native_probe.as_deref() {
        log::debug!(
            "fuse fix diagnostic property={} api={}",
            probe,
            crate::platform::android_api_level()
        );
    }
    if should_skip_native_fuse_fix_for_platform(crate::platform::android_api_level())
        && native_probe.is_none()
    {
        if !INSTALL_ATTEMPTED.swap(true, Ordering::AcqRel) {
            log::warn!(
                "fuse fix native hooks skipped on Android 13/14 x86_64; Java media mutation remains active"
            );
        }
        // 跳过的是 srx_hook 对 libfuse_jni 符号体系的 hook；归因所需的 FUSE 请求
        // 头捕获走独立的 read patch 通道（read.rs 自带库候选、重试与限频），在此
        // 形态（A13/A14 模拟器）请求读取方是 libappfuse.so——2026-10-25 本地
        // 模拟器实证 libfuse_jni 不加载而 libappfuse 承载 FuseDaemon 读循环。
        crate::hook::ops::read::ensure_fuse_engine_read_patch();
        return;
    }
    if native_probe.as_deref() == Some("late") && !crate::platform::is_boot_completed() {
        log::info!("fuse fix delayed probe waiting for boot completion");
        INSTALL_ATTEMPTED.store(false, Ordering::Release);
        return;
    }
    if !enabled && !DISABLED_LOGGED.swap(true, Ordering::Relaxed) {
        log::info!(
            "zero-width fuse fix disabled; media fuse compatibility hooks remain installable installed={}",
            // SAFETY: 此无参查询只读取 hook 自有的 native 状态。
            unsafe { srx_fuse_fix_is_installed() }
        );
    }
    if native_probe.as_deref() == Some("all_compare") {
        register_compare_hooks_once();
    }
    if RETRY_COUNT.load(Ordering::Relaxed) >= MAX_RETRY_COUNT {
        // 预算耗尽后降频长尾重试：fuse_jni 映射完成后（FuseDaemon 启动）的
        // 下一次触发即装上零宽修复；成功后由 installed 状态短路。
        let now_ms = crate::platform::paths::monotonic_ms();
        let last_ms = LONG_TAIL_RETRY_MS.load(Ordering::Relaxed);
        if now_ms.saturating_sub(last_ms) < LONG_TAIL_RETRY_INTERVAL_MS {
            return;
        }
        LONG_TAIL_RETRY_MS.store(now_ms, Ordering::Relaxed);
    }
    if INSTALL_ATTEMPTED.swap(true, Ordering::AcqRel) {
        return;
    }

    let Some(elf) = ElfImg::load(LIB_FUSE_JNI) else {
        log_fuse_library_pending("fuse fix skip");
        INSTALL_ATTEMPTED.store(false, Ordering::Release);
        RETRY_COUNT.fetch_add(1, Ordering::Relaxed);
        return;
    };

    // libfuse_jni 已映射 = FuseDaemon 正在启动：此刻装上 FUSE 引擎读取补丁，
    // 消除「引擎补丁等待自身触发源」的归因空窗（引擎读取方 libfuse.so 同样
    // 刚映射完成，窗口内的系统 uid 请求此前无法归因）。
    crate::hook::ops::read::ensure_fuse_engine_read_patch();

    let is_app_accessible_path = find_any(&elf, IS_APP_ACCESSIBLE_PATH_SYMBOLS);
    let is_user_accessible_path = find_any(&elf, IS_USER_ACCESSIBLE_PATH_SYMBOLS);
    let is_package_owned_path = find_any(&elf, IS_PACKAGE_OWNED_PATH_SYMBOLS);
    let is_bpf_backing_path = find_any(&elf, IS_BPF_BACKING_PATH_SYMBOLS);
    let should_open_with_fuse = find_any(&elf, SHOULD_OPEN_WITH_FUSE_SYMBOLS);
    let reply_open_slot = find_first_plt_slot(&elf, "fuse_reply_open");
    let reply_create_slot = find_first_plt_slot(&elf, "fuse_reply_create");
    let passthrough_enable_slot = find_first_plt_slot(&elf, "fuse_passthrough_enable");
    let passthrough_open_slot = find_first_plt_slot(&elf, "fuse_passthrough_open");
    let (
        is_app_accessible_path,
        is_user_accessible_path,
        is_package_owned_path,
        is_bpf_backing_path,
    ) = if native_probe.as_deref() == Some("extended") {
        (
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        )
    } else {
        (
            is_app_accessible_path,
            is_user_accessible_path,
            is_package_owned_path,
            is_bpf_backing_path,
        )
    };
    // 默认与 reply 档：core-4 + reply×2。真机 2026-10-20 A/B（QQ 相机录制）：
    // should_open_with_fuse 与 passthrough×2 单独安装即可令录制「首次成功后续
    // 全败」（签名核对无误，疑为 inline 跳板对这几个函数的扰动），reply×2 与
    // core-4 无此问题；默认安装剔除三者，全量保留在 all/all_compare 调试档。
    let extended_slots_disabled = !matches!(
        native_probe.as_deref(),
        Some("all") | Some("all_compare") | Some("late")
    );
    let (
        should_open_with_fuse,
        reply_open_slot,
        reply_create_slot,
        passthrough_enable_slot,
        passthrough_open_slot,
    ) = if extended_slots_disabled {
        (
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        )
    } else {
        (
            should_open_with_fuse,
            reply_open_slot,
            reply_create_slot,
            passthrough_enable_slot,
            passthrough_open_slot,
        )
    };
    // 细分档位：reply 只保留 reply×2；passthrough 只保留 passthrough×2；
    // openwithfuse 只保留 should_open_with_fuse。其余五件套槽位保持 null。
    let reply_open_slot = if matches!(native_probe.as_deref(), None | Some("reply")) {
        find_first_plt_slot(&elf, "fuse_reply_open")
    } else {
        reply_open_slot
    };
    let reply_create_slot = if matches!(native_probe.as_deref(), None | Some("reply")) {
        find_first_plt_slot(&elf, "fuse_reply_create")
    } else {
        reply_create_slot
    };
    let passthrough_enable_slot = if native_probe.as_deref() == Some("passthrough") {
        find_first_plt_slot(&elf, "fuse_passthrough_enable")
    } else {
        passthrough_enable_slot
    };
    let passthrough_open_slot = if native_probe.as_deref() == Some("passthrough") {
        find_first_plt_slot(&elf, "fuse_passthrough_open")
    } else {
        passthrough_open_slot
    };
    let should_open_with_fuse = if native_probe.as_deref() == Some("openwithfuse") {
        find_any(&elf, SHOULD_OPEN_WITH_FUSE_SYMBOLS)
    } else {
        should_open_with_fuse
    };
    if native_probe.is_some() {
        log::warn!(
            "fuse fix diagnostic probe={} core_hooks={} extended_hooks={} compare_hooks={}",
            native_probe.as_deref().unwrap_or("unknown"),
            native_probe.as_deref() != Some("extended"),
            native_probe.as_deref() != Some("core"),
            native_probe.as_deref() == Some("all_compare")
        );
    }

    let installed = unsafe {
        srx_fuse_fix_install(
            is_app_accessible_path,
            is_user_accessible_path,
            is_package_owned_path,
            is_bpf_backing_path,
            should_open_with_fuse,
            reply_open_slot,
            reply_create_slot,
            passthrough_enable_slot,
            passthrough_open_slot,
            native_probe.is_none(),
        )
    };
    if installed > 0 {
        let package_name = TARGET_PACKAGE
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone();
        log::info!(
            "fuse fix installed pkg={} hooks={} app_accessible={} user_accessible={} package_owned={} bpf_backing={} should_open_with_fuse={} reply_open_slot={} reply_create_slot={} passthrough_enable_slot={} passthrough_open_slot={} process_wide_fallback={}",
            package_name,
            installed,
            !is_app_accessible_path.is_null(),
            !is_user_accessible_path.is_null(),
            !is_package_owned_path.is_null(),
            !is_bpf_backing_path.is_null(),
            !should_open_with_fuse.is_null(),
            !reply_open_slot.is_null(),
            !reply_create_slot.is_null(),
            !passthrough_enable_slot.is_null(),
            !passthrough_open_slot.is_null(),
            native_probe.is_none()
        );
    } else {
        INSTALL_ATTEMPTED.store(false, Ordering::Release);
        RETRY_COUNT.fetch_add(1, Ordering::Relaxed);
        log::warn!(
            "fuse fix install failed app_accessible={} user_accessible={} package_owned={} bpf_backing={} should_open_with_fuse={} reply_open_slot={} reply_create_slot={} passthrough_enable_slot={} passthrough_open_slot={} rc={}",
            !is_app_accessible_path.is_null(),
            !is_user_accessible_path.is_null(),
            !is_package_owned_path.is_null(),
            !is_bpf_backing_path.is_null(),
            !should_open_with_fuse.is_null(),
            !reply_open_slot.is_null(),
            !reply_create_slot.is_null(),
            !passthrough_enable_slot.is_null(),
            !passthrough_open_slot.is_null(),
            installed
        );
    }
}

fn find_any(elf: &ElfImg, symbols: &[&str]) -> *mut c_void {
    for symbol in symbols {
        let addr = elf.find(symbol);
        if !addr.is_null() {
            return addr;
        }
    }
    std::ptr::null_mut()
}

fn find_first_plt_slot(elf: &ElfImg, symbol: &str) -> *mut c_void {
    elf.find_plt_slots(symbol)
        .into_iter()
        .next()
        .map_or(std::ptr::null_mut(), |slot| slot as *mut c_void)
}

/// native FuseFix 在该平台装不上（安装后 MediaProvider 起 FUSE 会话会 SIGSEGV），需要跳过。
///
/// 判据与软件摘除门禁 [`crate::system_fuse_view::needs_system_fuse_view_clear`] 同源：
/// 两者描述的是同一件事——「这个平台只能靠摘掉系统 FUSE 视图来兜底」。此前两处各自实现
/// 同一个表达式，任何一处漂移都会让两边结论矛盾。
fn should_skip_native_fuse_fix_for_platform(api_level: i32) -> bool {
    crate::system_fuse_view::needs_system_fuse_view_clear(api_level)
}

fn register_compare_hooks_once() {
    if COMPARE_HOOKS_REGISTERED.load(Ordering::Acquire) {
        refresh_compare_hooks();
        return;
    }

    if COMPARE_HOOKS_REGISTERED.swap(true, Ordering::AcqRel) {
        refresh_compare_hooks();
        return;
    }

    let errno = srx_hook::init(srx_hook::HookMode::Automatic, false);
    if !errno.is_ok() {
        COMPARE_HOOKS_REGISTERED.store(false, Ordering::Release);
        log::warn!("fuse fix compare hook init failed err={:?}", errno);
        return;
    }

    let strcasecmp_stub = super::stats::take_checked_hook_stub(
        "strcasecmp",
        srx_hook::hook_single_checked(
            LIB_FUSE_JNI,
            None,
            "strcasecmp",
            srx_fuse_fix_strcasecmp as *mut c_void,
            None,
            std::ptr::null_mut(),
        ),
    );
    let equals_ndk_stub = super::stats::take_checked_hook_stub(
        EQUALS_IGNORE_CASE_NDK_SYMBOL,
        srx_hook::hook_single_checked(
            LIB_FUSE_JNI,
            None,
            EQUALS_IGNORE_CASE_NDK_SYMBOL,
            srx_fuse_fix_equals_ignore_case as *mut c_void,
            None,
            std::ptr::null_mut(),
        ),
    );
    let equals_std_stub = super::stats::take_checked_hook_stub(
        EQUALS_IGNORE_CASE_STD_SYMBOL,
        srx_hook::hook_single_checked(
            LIB_FUSE_JNI,
            None,
            EQUALS_IGNORE_CASE_STD_SYMBOL,
            srx_fuse_fix_equals_ignore_case as *mut c_void,
            None,
            std::ptr::null_mut(),
        ),
    );

    if strcasecmp_stub.is_none() && equals_ndk_stub.is_none() && equals_std_stub.is_none() {
        COMPARE_HOOKS_REGISTERED.store(false, Ordering::Release);
        log::warn!("fuse fix compare hook register failed");
        return;
    }

    refresh_compare_hooks();

    log::info!(
        "fuse fix compare hooks registered strcasecmp={} equals_ndk={} equals_std={}",
        strcasecmp_stub.is_some(),
        equals_ndk_stub.is_some(),
        equals_std_stub.is_some()
    );
}

fn refresh_compare_hooks() {
    if COMPARE_HOOKS_REFRESHED.load(Ordering::Acquire) {
        return;
    }

    let (refresh_errno, refresh_errors) = srx_hook::refresh();
    for err in &refresh_errors {
        log::warn!(
            "fuse fix compare hook resolve failed path={} err={:?}",
            err.module_path,
            err.errno
        );
    }
    if !refresh_errno.is_ok() {
        log::warn!(
            "fuse fix compare hook refresh failed err={:?}",
            refresh_errno
        );
        return;
    }

    COMPARE_HOOKS_REFRESHED.store(true, Ordering::Release);
    log::info!("fuse fix compare hooks refreshed");
    patch_compare_hooks_direct_once();
}

fn patch_compare_hooks_direct_once() {
    if COMPARE_HOOKS_PATCHED_DIRECT.load(Ordering::Acquire) {
        return;
    }
    let _guard = COMPARE_PATCH_LOCK
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    if COMPARE_HOOKS_PATCHED_DIRECT.load(Ordering::Acquire) {
        return;
    }
    let Some(elf) = ElfImg::load(LIB_FUSE_JNI) else {
        log::warn!("fuse fix compare direct skip: {} not loaded", LIB_FUSE_JNI);
        return;
    };
    let strcasecmp_count =
        patch_plt_slots(&elf, "strcasecmp", srx_fuse_fix_strcasecmp as *mut c_void);
    let equals_ndk_count = patch_plt_slots(
        &elf,
        EQUALS_IGNORE_CASE_NDK_SYMBOL,
        srx_fuse_fix_equals_ignore_case as *mut c_void,
    );
    let equals_std_count = patch_plt_slots(
        &elf,
        EQUALS_IGNORE_CASE_STD_SYMBOL,
        srx_fuse_fix_equals_ignore_case as *mut c_void,
    );
    if strcasecmp_count == 0 && equals_ndk_count == 0 && equals_std_count == 0 {
        log::warn!("fuse fix compare direct patch found no slots");
        return;
    }
    COMPARE_HOOKS_PATCHED_DIRECT.store(true, Ordering::Release);
    log::info!(
        "fuse fix compare direct patched strcasecmp={} equals_ndk={} equals_std={}",
        strcasecmp_count,
        equals_ndk_count,
        equals_std_count
    );
}

/// 改写目标库指定符号的全部 PLT 槽位，返回成功改写的槽位数。
///
/// 供晚加载库的定向补丁使用（如 libfuse_jni 的 read）：绕开 srx_hook 的
/// hook 注册体系，由调用方提供独立包装函数直调原实现。
pub(crate) fn patch_plt_slots(elf: &ElfImg, symbol: &str, replacement: *mut c_void) -> usize {
    let mut patched = 0usize;
    for slot in elf.find_plt_slots(symbol) {
        if patch_plt_slot(slot, replacement as usize) {
            patched += 1;
        }
    }
    patched
}

fn patch_plt_slot(slot: usize, replacement: usize) -> bool {
    let page_size = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    if page_size <= 0 {
        log::warn!("fuse fix compare direct invalid page size");
        return false;
    }
    let page_size = page_size as usize;
    let page_start = slot & !(page_size - 1);
    if unsafe {
        libc::mprotect(
            page_start as *mut libc::c_void,
            page_size,
            libc::PROT_READ | libc::PROT_WRITE,
        )
    } != 0
    {
        log::warn!(
            "fuse fix compare direct mprotect rw failed slot={:#x} errno={}",
            slot,
            runtime::current_errno()
        );
        return false;
    }

    unsafe {
        std::ptr::write_volatile(slot as *mut usize, replacement);
    }

    if unsafe { libc::mprotect(page_start as *mut libc::c_void, page_size, libc::PROT_READ) } != 0 {
        log::warn!(
            "fuse fix compare direct mprotect ro failed slot={:#x} errno={}",
            slot,
            runtime::current_errno()
        );
    }
    unsafe {
        crate::platform::linker::__clear_cache(
            slot as *mut c_void,
            (slot + size_of::<usize>()) as *mut c_void,
        );
    }
    true
}
