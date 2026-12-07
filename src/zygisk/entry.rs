// Zygisk 入口与 companion 入口实现，把外部回调接到 RuntimeFlow 上
use super::abi::{
    Api, ApiTable, AppSpecializeArgs, ModuleAbi, ServerSpecializeArgs, ZYGISK_API_VERSION,
};
use crate::lifecycle::{RuntimeFlow, run_companion_pipeline};
use crate::logging::Logger;
use crate::platform;
use crate::runtime_control;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Mutex, OnceLock};

// 全局 RuntimeFlow 实例，所有 specialize 回调从这里取共享状态
static FLOW: OnceLock<Mutex<RuntimeFlow>> = OnceLock::new();
// 首次 on_load 时填好后保持不变的 ABI 结构
static MODULE_ABI: OnceLock<ModuleAbi> = OnceLock::new();
// 模块 entry 被调用的累计次数，仅用于日志采样
static ENTRY_CALL_COUNT: AtomicUsize = AtomicUsize::new(0);
// 入口日志采样间隔，避免每次加载都刷一行
const ENTRY_LOG_STEP: usize = 64;

// 首次调用以及每隔 ENTRY_LOG_STEP 次各打一条，其他静默
#[inline]
fn should_log_entry(call_index: usize) -> bool {
    call_index == 1 || call_index.is_multiple_of(ENTRY_LOG_STEP)
}

// 防止 LTO 把 no_mangle 导出符号优化掉
#[used]
static ZYGISK_MODULE_ENTRY_KEEP: unsafe extern "C" fn(*mut ApiTable, *mut jni_sys::JNIEnv) =
    zygisk_module_entry;
#[used]
static ZYGISK_COMPANION_ENTRY_KEEP: unsafe extern "C" fn(libc::c_int) = zygisk_companion_entry;

// 直写 logcat 的最小声明：entry 诊断发生在 Logger 初始化之前，不能依赖日志门面。
unsafe extern "C" {
    fn __android_log_print(
        prio: libc::c_int,
        tag: *const libc::c_char,
        fmt: *const libc::c_char,
        ...
    ) -> libc::c_int;
}

// Zygisk 加载模块时调用；拿到 API 表与 env 后完成注册并触发首次 on_load
#[unsafe(no_mangle)]
pub unsafe extern "C" fn zygisk_module_entry(table: *mut ApiTable, env: *mut jni_sys::JNIEnv) {
    module_entry_impl(table, env);
}

unsafe fn module_entry_impl(table: *mut ApiTable, env: *mut jni_sys::JNIEnv) {
    // 诊断（2026-10-30 A14 模拟器）：Zygisk Next 加载模块 so 后入口是否真的被
    // 调用无法从 running.log 区分（Logger 尚未初始化时 info 日志不可见），这里
    // 直接写 logcat。tag=SrxEntry，可用 `logcat | grep SrxEntry` 直接核对。
    const ANDROID_LOG_INFO: libc::c_int = 4;
    let tag = b"SrxEntry\0";
    let msg = b"zygisk_module_entry invoked\0";
    // SAFETY: tag/msg 均为 NUL 结尾的静态字面量，__android_log_print 为变参 C 函数。
    unsafe {
        __android_log_print(
            ANDROID_LOG_INFO,
            tag.as_ptr().cast::<libc::c_char>(),
            msg.as_ptr().cast::<libc::c_char>(),
        );
    }
    let call_index = ENTRY_CALL_COUNT.fetch_add(1, Ordering::Relaxed) + 1;
    Logger::init(None);

    if !runtime_control::is_module_runtime_enabled() {
        if should_log_entry(call_index) {
            log::info!("entry exit reason=runtime_disabled");
        }
        return;
    }

    if should_log_entry(call_index) {
        log::debug!(
            "entry call n={} table={:p} env={:p}",
            call_index,
            table,
            env
        );
    }
    if table.is_null() {
        log::info!("entry exit reason=null_table");
        return;
    }

    let api_level = platform::android_api_level();
    let is_supported_api = api_level >= platform::MIN_SUPPORTED_API_LEVEL;
    if should_log_entry(call_index) {
        log::info!(
            "entry android_api api={} min={} supported={}",
            api_level,
            platform::MIN_SUPPORTED_API_LEVEL,
            is_supported_api
        );
    }
    if !is_supported_api {
        if should_log_entry(call_index) {
            log::info!(
                "entry exit reason=unsupported_android api={} min={}",
                api_level,
                platform::MIN_SUPPORTED_API_LEVEL
            );
        }
        return;
    }

    let flow_lock = FLOW.get_or_init(|| Mutex::new(RuntimeFlow::new()));
    let flow_ptr = std::ptr::from_ref(flow_lock) as *mut std::ffi::c_void;
    let api = Api::new(table);

    let abi = MODULE_ABI.get_or_init(|| ModuleAbi {
        api_version: ZYGISK_API_VERSION,
        impl_ptr: flow_ptr,
        pre_app_specialize: Some(pre_app_specialize),
        post_app_specialize: Some(post_app_specialize),
        pre_server_specialize: Some(pre_server_specialize),
        post_server_specialize: Some(post_server_specialize),
    });

    let register = (*table).register_module;
    if let Some(func) = register {
        let registered = func(table, std::ptr::from_ref(abi).cast_mut());
        if should_log_entry(call_index) || !registered {
            if registered {
                log::debug!("entry register_module result=ok");
            } else {
                log::warn!("entry register_module result=failed");
            }
        }
        if !registered {
            return;
        }
    } else {
        log::info!("entry exit reason=null_register_module");
        return;
    }

    if let Ok(mut flow) = flow_lock.lock() {
        flow.on_load(api, env);
    } else {
        log::info!("entry exit reason=flow_lock_failed");
    }
}

// companion 子进程启动入口，client 是与主进程通信的 socket fd
#[unsafe(no_mangle)]
pub unsafe extern "C" fn zygisk_companion_entry(client: libc::c_int) {
    companion_entry_impl(client);
}

unsafe fn companion_entry_impl(client: libc::c_int) {
    // 子进程退出后由内核自动回收：companion 不关心子进程的退出码，但若保持默认，
    // 被信号杀死的子进程会以僵尸形态挂在它名下（真机可见一个 0 MB RSS 的
    // `[srx_daemon]`，PID 一直被占着，进程列表里很扎眼）。
    libc::signal(libc::SIGCHLD, libc::SIG_IGN);
    Logger::init(None);
    if !runtime_control::is_module_runtime_enabled() {
        // 早退也要给对端一个字节组：否则应用侧等到的是一次静默 EOF，与"执行方明确失败"
        // 无法区分（`ack=unavailable`），排查时会被引向错误方向。
        crate::lifecycle::write_companion_status(client, 0);
        log::info!("companion exit reason=runtime_disabled");
        return;
    }
    let api_level = platform::android_api_level();
    if api_level < platform::MIN_SUPPORTED_API_LEVEL {
        crate::lifecycle::write_companion_status(client, 0);
        log::info!(
            "companion exit reason=unsupported_android api={} min={}",
            api_level,
            platform::MIN_SUPPORTED_API_LEVEL
        );
        return;
    }
    log::info!("companion entry client={}", client);

    run_companion_pipeline(client);
}

// 应用 fork 后 specialize 前：读配置决定是否挂载、是否安装 hook
unsafe extern "C" fn pre_app_specialize(
    impl_ptr: *mut std::ffi::c_void,
    args: *mut AppSpecializeArgs,
) {
    if impl_ptr.is_null() {
        return;
    }
    let flow_lock = &*(impl_ptr as *const Mutex<RuntimeFlow>);
    if let Ok(mut flow) = flow_lock.lock() {
        flow.pre_app_specialize(args);
    }
}

// specialize 后阶段：等挂载就绪并完成 hook 安装
unsafe extern "C" fn post_app_specialize(
    impl_ptr: *mut std::ffi::c_void,
    args: *const AppSpecializeArgs,
) {
    if impl_ptr.is_null() {
        return;
    }
    let flow_lock = &*(impl_ptr as *const Mutex<RuntimeFlow>);
    if let Ok(mut flow) = flow_lock.lock() {
        flow.post_app_specialize(args);
    }
}

// system_server specialize 前：请求 Zygisk dlclose 自身，避免常驻
unsafe extern "C" fn pre_server_specialize(
    impl_ptr: *mut std::ffi::c_void,
    _args: *mut ServerSpecializeArgs,
) {
    if impl_ptr.is_null() {
        return;
    }
    let flow_lock = &*(impl_ptr as *const Mutex<RuntimeFlow>);
    if let Ok(mut flow) = flow_lock.lock() {
        flow.pre_server_specialize();
    }
}

// system_server specialize 后注册系统包事件接收器
unsafe extern "C" fn post_server_specialize(
    impl_ptr: *mut std::ffi::c_void,
    args: *const ServerSpecializeArgs,
) {
    if impl_ptr.is_null() {
        return;
    }
    let flow_lock = &*(impl_ptr as *const Mutex<RuntimeFlow>);
    if let Ok(mut flow) = flow_lock.lock() {
        flow.post_server_specialize(args);
    }
}
