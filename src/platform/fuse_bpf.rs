//! `fuse-bpf` 的实际启用状态：MediaProvider 的 FuseDaemon 是否**真的**在用 BPF 服务存储。
//!
//! 为什么需要它：`Android/{data,obb}/<pkg>` 的服务方在两种设备上不同——带 `fuse-bpf` 时由
//! MediaProvider 的 FUSE 服务（它把 mode 归一到 0664，并让所有进程看到同一层页缓存）；
//! 没有 `fuse-bpf` 时 vold 把这些目录从 f2fs 直连 bind 进应用命名空间，而 MP 的
//! `is_app_accessible_path` 会对**任何**经 FUSE 访问 app-private 路径的请求返回 ENOENT
//! （连属主也拒，源码注释是「emulated storage 用 bind 挂载这些目录，本就不该经 FUSE 访问」）。
//! 我们恢复自有私有目录时必须选对服务方，否则应用拿到的是一层它读不到的视图
//! （公开 issue #22：企业微信 GP 版 `create_directories` 拿到 ENOENT 后 abort）。
//!
//! 判据**照抄** AOSP `FuseDaemon::Start()` 的两步，而不是只看属性：
//!
//! ```text
//! bpf_enabled = IsFuseBpfEnabled();                    // 1) 意图：属性链
//! if (bpf_enabled) {
//!     bpf_fd = retrieveProgram(FUSE_BPF_PROG_PATH);    // 2) 真的取到 prog 才算数
//!     if (!bpf_fd.ok()) bpf_enabled = false;
//! }
//! ```
//!
//! 只看意图会在「意图 on 但 prog 取不到」的 ROM 上判错：那台设备的 MP 实际会拒绝，我们却会
//! 以为它在服务，于是把应用送进拒绝分支。`retrieveProgram` 取的是
//! `/sys/fs/bpf/prog_fuseMedia_fuse_media`，因此「该文件是否存在」就是第二步的可观测代理。
//!
//! 判定按 `(boot_id, prog 是否 pinned)` 记忆化：同一开机内属性链与 pinned 程序都不变；
//! `prog` 变化（MP 重启后重新 pin）会触发重算。

use std::sync::{Mutex, OnceLock};

use crate::platform::module_paths;

/// 意图与最终状态共用同一组取值：`Enabled` / `Disabled` / `Unknown`。
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub enum Intent {
    Enabled,
    Disabled,
    Unknown,
}

impl Intent {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Enabled => "on",
            Self::Disabled => "off",
            Self::Unknown => "unknown",
        }
    }
}

/// 一次判定：意图 + prog 可观测 + 依 AOSP 公式得出的实际状态。
#[derive(Clone, Debug)]
pub struct Decision {
    pub intent: Intent,
    pub prog_pinned: bool,
    /// AOSP `bpf_enabled` 的等价结果。`Unknown` 只出现在意图读不到时，调用方按
    /// 「保守取 FUSE 视图」处理（绝不发明新视图）。
    pub state: Intent,
    pub source: &'static str,
    pub boot_id: String,
}

impl Decision {
    /// 是否应当走 f2fs 后端形态（即 MP 在拒绝经 FUSE 的 app-private 访问）。
    pub fn serves_backend(&self) -> bool {
        self.state == Intent::Disabled
    }
}

const PROG_PATH: &str = "/sys/fs/bpf/prog_fuseMedia_fuse_media";
const KERNEL_FEATURE_PATH: &str = "/sys/fs/fuse/features/fuse_bpf";
/// 属性链顺序与 AOSP `IsFuseBpfEnabled()` 一致：先看 vold 写入的运行期结果，再看持久覆盖，
/// 再看编译期默认，最后才看内核特性文件。
const INTENT_PROPS: [&str; 3] = [
    "ro.fuse.bpf.is_running",
    "persist.sys.fuse.bpf.override",
    "ro.fuse.bpf.enabled",
];

static CACHE: OnceLock<Mutex<Option<Decision>>> = OnceLock::new();

fn cache() -> &'static Mutex<Option<Decision>> {
    CACHE.get_or_init(|| Mutex::new(None))
}

/// 当前判定（记忆化）。`boot_id` 或 `prog_pinned` 变化时重算。
pub fn current() -> Decision {
    let boot_id = crate::platform::read_boot_id();
    let prog_pinned = std::fs::symlink_metadata(PROG_PATH).is_ok();
    if let Ok(guard) = cache().lock()
        && let Some(cached) = guard.as_ref()
        && cached.boot_id == boot_id
        && cached.prog_pinned == prog_pinned
    {
        return cached.clone();
    }
    let decision = compute(boot_id, prog_pinned);
    if let Ok(mut guard) = cache().lock() {
        *guard = Some(decision.clone());
    }
    decision
}

fn compute(boot_id: String, prog_pinned: bool) -> Decision {
    let (intent, source) = intent_from_properties();
    let state = match intent {
        Intent::Disabled => Intent::Disabled,
        Intent::Unknown => Intent::Unknown,
        // 意图 on 但 prog 取不到 ⇔ `retrieveProgram` 会失败 ⇔ MP 的 bpf_enabled 为 false。
        Intent::Enabled if prog_pinned => Intent::Enabled,
        Intent::Enabled => Intent::Disabled,
    };
    let decision = Decision {
        intent,
        prog_pinned,
        state,
        source,
        boot_id,
    };
    log::info!(
        "fuse_bpf intent={} state={} source={} prog={} boot={}",
        decision.intent.as_str(),
        decision.state.as_str(),
        decision.source,
        if prog_pinned { "pinned" } else { "absent" },
        decision.boot_id
    );
    write_state_file(&decision);
    decision
}

fn intent_from_properties() -> (Intent, &'static str) {
    for name in INTENT_PROPS {
        if let Some(value) = get_property(name) {
            let enabled = value == "1"
                || value.eq_ignore_ascii_case("true")
                || value.eq_ignore_ascii_case("yes");
            return (
                if enabled {
                    Intent::Enabled
                } else {
                    Intent::Disabled
                },
                name,
            );
        }
    }
    // 与 AOSP 同义：内核提供 fuse_bpf 特性即视为启用；文件读不到则视为未启用。
    match std::fs::read_to_string(KERNEL_FEATURE_PATH) {
        Ok(content) if content.trim() == "supported" => (Intent::Enabled, "kernel-file"),
        Ok(_) => (Intent::Disabled, "kernel-file"),
        Err(_) => (Intent::Unknown, "none"),
    }
}

/// 读系统属性（bionic `__system_property_get`，走共享内存，无 IPC）。
/// `None` 表示属性未设置——AOSP 的 `IsPropertySet` 同样以空串表示未设置。
fn get_property(name: &str) -> Option<String> {
    let Ok(c_name) = std::ffi::CString::new(name) else {
        return None;
    };
    let mut buffer = [0 as libc::c_char; 128];
    // SAFETY: c_name 是 NUL 结尾的属性名；buffer 是 128 字节可写缓冲，bionic 最多写入
    // buffer 长度减一的字节并以 NUL 结束。
    let len = unsafe { __system_property_get(c_name.as_ptr(), buffer.as_mut_ptr()) };
    if len <= 0 {
        return None;
    }
    // SAFETY: `__system_property_get` 保证写入以 NUL 结尾，且不超过 buffer 长度。
    let text = unsafe { std::ffi::CStr::from_ptr(buffer.as_ptr()) }.to_string_lossy();
    Some(text.trim().to_string())
}

// SAFETY: 只声明 bionic 已有符号，签名与 `<sys/system_properties.h>` 一致。
unsafe extern "C" {
    fn __system_property_get(name: *const libc::c_char, value: *mut libc::c_char) -> libc::c_int;
}

/// 写状态文件（tmp + rename 原子替换；权限 0644 供伴生进程读取）。
fn write_state_file(decision: &Decision) {
    let payload = format!(
        "version=1\nboot_id={}\nintent={}\nsource={}\nprog={}\nstate={}\n",
        decision.boot_id,
        decision.intent.as_str(),
        decision.source,
        if decision.prog_pinned {
            "pinned"
        } else {
            "absent"
        },
        decision.state.as_str()
    );
    let path = module_paths::FUSE_BPF_STATE_FILE;
    let tmp = format!("{path}.tmp");
    if std::fs::write(&tmp, payload.as_bytes()).is_err() {
        log::debug!("fuse_bpf state file write failed path={}", tmp);
        return;
    }
    // 0644：伴生进程（应用命名空间内）要读它来决定恢复源，文件内容只是"是否启用 BPF"
    // 这一个布尔与几项诊断字段，不含路径或 uid。
    let _ = std::fs::set_permissions(&tmp, std::os::unix::fs::PermissionsExt::from_mode(0o644));
    if std::fs::rename(&tmp, path).is_err() {
        log::debug!("fuse_bpf state file rename failed path={}", path);
    }
}
