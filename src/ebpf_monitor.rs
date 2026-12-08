//! 进程内 eBPF 文件访问采集：kprobe 一组 syscall，读用户态路径后经 ringbuf 上送。
//!
//! 设计目标：替代 `daemon_monitor` 的 inotify 目录树（真机 1.7 万个目录、约 8MB）。
//! eBPF 在内核侧直接拿到 {pid, tgid, uid, flags, path}，用户态不需要保存任何目录表。
//!
//! 能力梯度：本机或目标机不满足条件时（无 BTF、tracefs 不可写、`bpf()` 被拒），
//! `probe()` 返回 false，调用方继续使用 inotify 后端——两条路径互不影响。
//!
//! 已知内核约束（都是真机踩出来的）：
//! - tracefs 新建的 kprobe 事件默认关闭，必须写 `enable=1`，否则 perf 不会回调 BPF；
//! - 删除 kprobe 前必须 `enable=0`，否则 `EBUSY`；
//! - ringbuf 数据区对用户态只读，mmap 必须分两段（consumer 页 RW、数据区 RO）；
//! - map 指针只能以 `ld_imm64 + BPF_PSEUDO_MAP_FD` 传入，32 位立即数会被当标量拒绝。

use std::collections::HashMap;
use std::ffi::CString;
use std::fs;
use std::io::Write;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use crate::redirect::policy;

/// 由 `assets/ebpf/events.c` 用 NDK clang 编译、`llvm-objcopy` 抽出的 `.text`。
/// 重新生成见 `assets/ebpf/README.md`。
///
/// 指令块按架构分开：syscall 包装函数的符号名与 pt_regs 寄存器序号都不同
/// （arm64 用 x0..x2，x86_64 用 di/si/dx），编译时见 `assets/ebpf/README.md`。
#[cfg(target_arch = "aarch64")]
mod insns {
    pub const OPENAT: &[u8] = include_bytes!("../assets/ebpf/ev_openat_arm64.bin");
    pub const OPENAT2: &[u8] = include_bytes!("../assets/ebpf/ev_openat2_arm64.bin");
    pub const UNLINKAT: &[u8] = include_bytes!("../assets/ebpf/ev_unlinkat_arm64.bin");
    pub const RENAMEAT2: &[u8] = include_bytes!("../assets/ebpf/ev_renameat2_arm64.bin");
    pub const UNLINK: &[u8] = include_bytes!("../assets/ebpf/ev_unlink_arm64.bin");
    pub const RMDIR: &[u8] = include_bytes!("../assets/ebpf/ev_rmdir_arm64.bin");
    pub const RENAME: &[u8] = include_bytes!("../assets/ebpf/ev_rename_arm64.bin");
    pub const RENAMEAT: &[u8] = include_bytes!("../assets/ebpf/ev_renameat_arm64.bin");
    pub const FCHMODAT: &[u8] = include_bytes!("../assets/ebpf/ev_fchmodat_arm64.bin");
    pub const FCHOWNAT: &[u8] = include_bytes!("../assets/ebpf/ev_fchownat_arm64.bin");
    pub const UTIMENSAT: &[u8] = include_bytes!("../assets/ebpf/ev_utimensat_arm64.bin");
    pub const TRUNCATE: &[u8] = include_bytes!("../assets/ebpf/ev_truncate_arm64.bin");
    pub const LINKAT: &[u8] = include_bytes!("../assets/ebpf/ev_linkat_arm64.bin");
    pub const SYMLINKAT: &[u8] = include_bytes!("../assets/ebpf/ev_symlinkat_arm64.bin");
    // mkdir/mkdirat 配对探针：入口（KENTRY）暂存、返回（KRET）带上真实 ret 上送。
    pub const MKDIRAT_KENTRY: &[u8] = include_bytes!("../assets/ebpf/ev_mkdirat_kentry_arm64.bin");
    pub const MKDIRAT_KRET: &[u8] = include_bytes!("../assets/ebpf/ev_mkdirat_kret_arm64.bin");
    pub const MKDIR_KENTRY: &[u8] = include_bytes!("../assets/ebpf/ev_mkdir_kentry_arm64.bin");
    pub const MKDIR_KRET: &[u8] = include_bytes!("../assets/ebpf/ev_mkdir_kret_arm64.bin");
    pub const SYSCALL_PREFIX: &str = "__arm64_sys_";
}

#[cfg(target_arch = "x86_64")]
mod insns {
    pub const OPENAT: &[u8] = include_bytes!("../assets/ebpf/ev_openat_x86_64.bin");
    pub const OPENAT2: &[u8] = include_bytes!("../assets/ebpf/ev_openat2_x86_64.bin");
    pub const UNLINKAT: &[u8] = include_bytes!("../assets/ebpf/ev_unlinkat_x86_64.bin");
    pub const RENAMEAT2: &[u8] = include_bytes!("../assets/ebpf/ev_renameat2_x86_64.bin");
    pub const UNLINK: &[u8] = include_bytes!("../assets/ebpf/ev_unlink_x86_64.bin");
    pub const RMDIR: &[u8] = include_bytes!("../assets/ebpf/ev_rmdir_x86_64.bin");
    pub const RENAME: &[u8] = include_bytes!("../assets/ebpf/ev_rename_x86_64.bin");
    pub const RENAMEAT: &[u8] = include_bytes!("../assets/ebpf/ev_renameat_x86_64.bin");
    pub const FCHMODAT: &[u8] = include_bytes!("../assets/ebpf/ev_fchmodat_x86_64.bin");
    pub const FCHOWNAT: &[u8] = include_bytes!("../assets/ebpf/ev_fchownat_x86_64.bin");
    pub const UTIMENSAT: &[u8] = include_bytes!("../assets/ebpf/ev_utimensat_x86_64.bin");
    pub const TRUNCATE: &[u8] = include_bytes!("../assets/ebpf/ev_truncate_x86_64.bin");
    pub const LINKAT: &[u8] = include_bytes!("../assets/ebpf/ev_linkat_x86_64.bin");
    pub const SYMLINKAT: &[u8] = include_bytes!("../assets/ebpf/ev_symlinkat_x86_64.bin");
    pub const MKDIRAT_KENTRY: &[u8] = include_bytes!("../assets/ebpf/ev_mkdirat_kentry_x86_64.bin");
    pub const MKDIRAT_KRET: &[u8] = include_bytes!("../assets/ebpf/ev_mkdirat_kret_x86_64.bin");
    pub const MKDIR_KENTRY: &[u8] = include_bytes!("../assets/ebpf/ev_mkdir_kentry_x86_64.bin");
    pub const MKDIR_KRET: &[u8] = include_bytes!("../assets/ebpf/ev_mkdir_kret_x86_64.bin");
    pub const SYSCALL_PREFIX: &str = "__x64_sys_";
}

/// 全部探针的唯一清单：挂载循环与"清理历史残留探针"共用这一份，避免两处各自维护。
/// mkdir/mkdirat 的入口指令块是 KENTRY 变体（只暂存），返回探针见 KRET_SPECS。
type HookSpec = (&'static str, &'static str, &'static [u8]);
const HOOK_SPECS: &[HookSpec] = &[
    ("srx_openat", "openat", insns::OPENAT),
    ("srx_openat2", "openat2", insns::OPENAT2),
    ("srx_unlinkat", "unlinkat", insns::UNLINKAT),
    ("srx_renameat2", "renameat2", insns::RENAMEAT2),
    ("srx_mkdirat", "mkdirat", insns::MKDIRAT_KENTRY),
    ("srx_unlink", "unlink", insns::UNLINK),
    ("srx_rmdir", "rmdir", insns::RMDIR),
    ("srx_mkdir", "mkdir", insns::MKDIR_KENTRY),
    ("srx_rename", "rename", insns::RENAME),
    ("srx_renameat", "renameat", insns::RENAMEAT),
    ("srx_fchmodat", "fchmodat", insns::FCHMODAT),
    ("srx_fchownat", "fchownat", insns::FCHOWNAT),
    ("srx_utimensat", "utimensat", insns::UTIMENSAT),
    ("srx_truncate", "truncate", insns::TRUNCATE),
    ("srx_linkat", "linkat", insns::LINKAT),
    ("srx_symlinkat", "symlinkat", insns::SYMLINKAT),
];

/// 入口+返回配对探针（仅 mkdir/mkdirat）：入口探针（KENTRY 指令块）只把事件
/// 暂存 inflight map，返回探针（KRET 指令块）读 syscall 真实返回值后一次性
/// 上送——入口处拿不到返回值，硬编码 ret=0 会把失败伪装成成功。
/// `(入口探针名, 返回探针名, syscall, 返回探针指令块)`。
/// 返回探针必须先于入口探针挂上，否则入口暂存的事件没有上送方（静默缺口）。
type KretSpec = (&'static str, &'static str, &'static str, &'static [u8]);
const KRET_SPECS: &[KretSpec] = &[
    (
        "srx_mkdirat",
        "srx_mkdirat_ret",
        "mkdirat",
        insns::MKDIRAT_KRET,
    ),
    ("srx_mkdir", "srx_mkdir_ret", "mkdir", insns::MKDIR_KRET),
];

const BPF_MAP_CREATE: libc::c_int = 0;
const BPF_PROG_LOAD: libc::c_int = 5;
const BPF_MAP_TYPE_HASH: u32 = 1;
const BPF_MAP_TYPE_LRU_HASH: u32 = 9;
const BPF_MAP_TYPE_RINGBUF: u32 = 27;
const BPF_MAP_TYPE_PERCPU_ARRAY: u32 = 6;
const BPF_MAP_LOOKUP_ELEM: libc::c_int = 1;
const BPF_PROG_TYPE_KPROBE: u32 = 2;
const PERF_TYPE_TRACEPOINT: u32 = 2;
const PERF_EVENT_IOC_ENABLE: libc::c_ulong = 0x2400;
const PERF_EVENT_IOC_SET_BPF: libc::c_ulong = 0x4004_2408;

/// tracefs 挂载点：新内核在 `/sys/kernel/tracing`，老内核在 `/sys/kernel/debug/tracing`。
/// 启动时解析一次——两个候选都是固定路径，运行中不会换挂载点。
fn tracefs_root() -> &'static str {
    static ROOT: std::sync::OnceLock<&'static str> = std::sync::OnceLock::new();
    ROOT.get_or_init(|| {
        for candidate in ["/sys/kernel/tracing", "/sys/kernel/debug/tracing"] {
            if std::path::Path::new(&format!("{candidate}/kprobe_events")).exists() {
                return candidate;
            }
        }
        "/sys/kernel/tracing"
    })
}

fn tracefs_path(relative: &str) -> String {
    format!("{}/{}", tracefs_root(), relative)
}
const RING_BYTES: u32 = 1024 * 1024;
/// 配对探针暂存表容量：mkdir 低频（毫秒级返回），1024 条 ≈352KB 内核内存，
/// 现实中在途数远达不到上限；超过即 LRU 淘汰最旧表项（该次调用拿不到记录）。
const INFLIGHT_MAX_ENTRIES: u32 = 1024;
const PATH_MAX: usize = 160;
const EVENT_LEN: usize = 32 + PATH_MAX * 2;
/// ringbuf fd 的等待超时：无事件时阻塞这么久，用于周期性刷新包名映射。
/// 有事件时 poll 立刻返回，不做固定节拍轮询。
const POLL_TIMEOUT_MS: libc::c_int = 30_000;
/// poll 不可用（极老内核/异常 revents）时的退避间隔。
const POLL_SLEEP_MS: u64 = 20;
/// 包名映射的刷新周期：新装应用的写入要能被归因，不能等到 daemon 重启。
const PACKAGE_REFRESH_MS: i64 = 300_000;
/// 按需刷新的最小间隔：未知 uid 密集出现时不要把 packages.list 读爆。
const PACKAGE_REFRESH_MIN_MS: i64 = 10_000;
/// 启动阶段最多尝试次数：仅对"可能瞬态"的失败重试。
const RETRY_ATTEMPTS: usize = 3;
/// 采集状态落盘路径：管理器与诊断归档直接读它判断后端是否生效。
const STATE_FILE: &str = "/data/adb/modules/storage.redirect.x/logs/.ebpf_state";
/// 关键探针：open / mkdir / delete / rename 主链路，缺任意一个都会造成明显记录缺口。
const CRITICAL_PROBES: [&str; 5] = [
    "srx_openat",
    "srx_openat2",
    "srx_unlinkat",
    "srx_renameat2",
    "srx_mkdirat",
];

static ACTIVE: AtomicBool = AtomicBool::new(false);
/// eBPF 退出（线程结束/panic）时置位，请 `daemon_monitor` 强制重建目录树。
/// 不能只依赖 `authoritative()` 变 false：reconfigure 的"配置版本未变就沿用现有树"
/// 捷径会直接返回，而 eBPF 存活期间树从未建过，结果就是永远不建。
static FALLBACK_REQUESTED: AtomicBool = AtomicBool::new(false);

/// 运行期持有的采集会话。历史上 `start()` 的返回值被 `std::mem::forget` 泄漏到
/// 进程退出（perf/kprobe 随进程消亡自动解除）；引入「监视采集方式」设置后，切换到
/// inotify 需要在运行期摘除探针，会话改由这里持有，Drop 走既有解绑路径（stop 标志
/// → join 消费线程 → 关 fd/删 kprobe）。
static SESSION: Mutex<Option<Session>> = Mutex::new(None);
/// 启动在途标志：start 含 16 个符号查找与逐个加载（秒级），同一时刻只允许一个
/// 启动流程在跑，配置变更回调不会重入。
static START_INFLIGHT: AtomicBool = AtomicBool::new(false);

/// 按「监视采集方式」配置同步 eBPF 会话，返回同步后 eBPF 是否实际在采集。
///
/// - `Ebpf`：未在跑时启动。耗时秒级，调用方放后台线程；内核不支持返回 false
///   （状态文件已记录原因），inotify 目录树经 `authoritative()` 自动接管。
/// - `Inotify`：会话在跑时摘除（秒级，消费线程 join），置位 FALLBACK_REQUESTED
///   并唤醒 daemon，下一轮 reconfigure 强制重建目录树——与线程死亡回退同一通道，
///   切换秒级生效。
///
/// 互斥由 SESSION 锁串行化：启动进行中到达的停止请求会等启动完成后再摘除，
/// 不会出现半启动状态。
pub fn sync_backend(requested: crate::config::MonitorBackendMode) -> bool {
    let mut guard = SESSION.lock().unwrap_or_else(|err| err.into_inner());
    // 唤醒只有一处出口：启动与停止两个方向都必须唤醒 daemon（否则监视线程要等
    // 最长 300 秒空闲超时才收敛），但没必要在两个分支各写一遍、也没必要在持锁
    // 状态下唤醒。早退分支（已在跑 / 启动在途）不改状态，因此不唤醒。
    let mut wake = false;
    let active = match requested {
        crate::config::MonitorBackendMode::Ebpf => {
            if ACTIVE.load(Ordering::Relaxed) {
                return true;
            }
            if START_INFLIGHT.swap(true, Ordering::Relaxed) {
                return false;
            }
            // 残留会话（消费线程已死亡、只剩对象未回收）先丢弃再重启。
            if let Some(stale) = guard.take() {
                drop(stale);
            }
            let started = match start() {
                Some(session) => {
                    *guard = Some(session);
                    true
                }
                None => false,
            };
            START_INFLIGHT.store(false, Ordering::Relaxed);
            if started {
                log::info!(
                    "ebpf monitor started reason=config_switch requested={}",
                    requested.as_str()
                );
                wake = true;
            }
            started
        }
        crate::config::MonitorBackendMode::Inotify => {
            if let Some(session) = guard.take() {
                drop(session);
                FALLBACK_REQUESTED.store(true, Ordering::Relaxed);
                record_state("stopped reason=config_switch");
                log::info!("ebpf monitor stopped reason=config_switch");
                wake = true;
            }
            false
        }
    };
    drop(guard);
    if wake {
        crate::log_daemon::wake_daemon_for_retry();
    }
    active
}

/// 取出并清除"需要重建目录树"的请求（由 reconfigure 调用）。
pub fn take_fallback_request() -> bool {
    FALLBACK_REQUESTED.swap(false, Ordering::Relaxed)
}

/// 消费线程是否仍在运行（会话存在且线程未结束）。
///
/// 判据是"线程活着"而不是 [`authoritative`]：degraded 双跑（关键钩子不全，
/// ACTIVE=false）里消费线程同样在冲刷驻留队列，监视线程不该跟着在每个到期点
/// 空醒。ACTIVE 在 try_start 尾部、线程 spawn 之前置位，用它判断"有没有人在
/// 消费"会把 spawn 前后的窄窗口误判成活着——直接看 `is_finished` 才是事实。
///
/// 用 `try_lock` 而不是阻塞等待：锁被占着说明有人正在管理会话
/// （`sync_backend` 持锁做秒级探针加载），按"活着"处理——监视线程不该为了
/// 算一个等待超时去等秒级的启动；启动在途时驻留队列必然为空，醒来也无事可做。
pub fn consumer_alive() -> bool {
    let Ok(guard) = SESSION.try_lock() else {
        return true;
    };
    guard.as_ref().is_some_and(|session| {
        session
            .thread
            .as_ref()
            .is_some_and(|thread| !thread.is_finished())
    })
}

/// 拆掉"消费线程已死"的残留会话，由 daemon 主循环在控制唤醒后调用。
///
/// 消费线程任何形态的死亡（catch_unwind 接住的 panic、mmap 失败早退、stop 置位
/// 正常退出）都走过 [`mark_backend_dead`]：ACTIVE 已清、状态文件已写
/// `thread_exit`、daemon 已被唤醒去重建 inotify 目录树——但会话本身还留在
/// SESSION 里，18 个 kprobe 与 perf fd 继续挂在全系统的 openat/mkdir/rename
/// 上，而 ringbuf 无人消费：纯系统级开销，且只有下一次「采集方式」配置变更
/// （主循环的 sync_backend 会 take 旧会话）才有人来收。死亡不自动重启：没有
/// 退避的重启会陷入"panic → 重启 → panic"风暴，inotify 树兜底采集，等下一次
/// 配置变更或重启模块再试 eBPF。
///
/// 只拆线程已结束的会话（`is_finished`）：degraded 双跑里活着的会话
/// （关键钩子不全、ACTIVE=false 但线程仍在消费）不能被误拆。
/// 本线程不是消费线程，`Drop` 里的 join 对已结束的线程立即返回，不会自等。
///
/// 用 `try_lock` 而不是阻塞等待：本函数跑在 daemon 主循环上，而
/// `sync_backend` 持着同一把锁做秒级探针加载——排队等于把主循环拖住数秒，
/// 正是启动被后台化（见 daemon 侧 spawn_ebpf_backend_thread 的注释）要避免的
/// 事。锁被占说明会话正在被管理（启动/停止/替换），本就轮不到拆；错过这一轮
/// 还有下一轮控制唤醒与配置变更兜底。锁中毒同样跳过：带毒状态下不做任何
/// 会话操作，交给下一位持有者。
pub fn teardown_dead_session() {
    let Ok(mut guard) = SESSION.try_lock() else {
        return;
    };
    let dead = match guard.as_ref() {
        None => false,
        Some(session) => session
            .thread
            .as_ref()
            .is_none_or(|thread| thread.is_finished()),
    };
    if !dead {
        return;
    }
    if let Some(session) = guard.take() {
        drop(session);
        // 与 release_for_ebpf_authoritative 同理：一次性状态切换是排障锚点
        //（"eBPF 怎么没的"从这行开始查），WARN 级才在默认 verbose=false 下落盘。
        log::warn!("ebpf monitor teardown dead session reason=thread_exit");
    }
}

/// 消费线程终止后的统一收尾：清 ACTIVE、请求重建目录树、唤醒 daemon。
///
/// 只改状态不够：`daemon_monitor::reconfigure` 对"配置版本未变"有快捷路径，
/// 而线程死亡不改变配置版本，所以必须置位 FALLBACK_REQUESTED 让下一轮
/// reconfigure 强制重建；再唤醒 daemon 主循环，否则要等下一个事件才轮到它。
/// 同步监视线程在无 inotify 事件时会长期休眠，主循环收到唤醒后向它转发一次
/// 刷新请求（见 daemon.rs），保证 fallback 在秒级生效而不是等下一个文件事件。
fn mark_backend_dead(hook_count: usize) {
    ACTIVE.store(false, Ordering::Relaxed);
    FALLBACK_REQUESTED.store(true, Ordering::Relaxed);
    record_state(&format!("stopped reason=thread_exit hooks={hook_count}"));
    crate::log_daemon::wake_daemon_for_retry();
}
/// 遇到未知 uid 时置位，由消费线程按需刷新包名映射（不轮询：没有 miss 就不刷新）。
static PACKAGE_REFRESH_REQUESTED: AtomicBool = AtomicBool::new(false);

/// eBPF 后端是否已接管采集。`daemon_monitor` 据此决定是否还建 inotify 树。
pub fn is_active() -> bool {
    ACTIVE.load(Ordering::Relaxed)
}

/// 采集后端选择：默认 **eBPF 可用时就不再建 inotify 目录树**（单后端）。
/// eBPF 不可用（内核不支持/挂不上钩子）时自动退回目录树，功能不退化。
///
/// 调试用的反向开关：创建 `logs/.ebpf_force_dual` 可强制两条后端并行，
/// 用于对账覆盖率——面向排障，不出现在设置界面。
const FORCE_DUAL_MARKER: &str = "/data/adb/modules/storage.redirect.x/logs/.ebpf_force_dual";

/// 幽灵治愈启用开关：默认停用，创建 `logs/.ebpf_ghost_heal` 才启用——
/// 用于受控验证；与并发批量删除的结构性竞态见治愈函数文档。
const GHOST_HEAL_MARKER: &str = "/data/adb/modules/storage.redirect.x/logs/.ebpf_ghost_heal";

pub fn authoritative() -> bool {
    is_active() && !std::path::Path::new(FORCE_DUAL_MARKER).exists()
}

#[repr(C)]
struct BpfMapCreateAttr {
    map_type: u32,
    key_size: u32,
    value_size: u32,
    max_entries: u32,
    map_flags: u32,
    inner_map_fd: u32,
    numa_node: u32,
    map_name: [u8; 16],
    map_ifindex: u32,
    btf_fd: u32,
    btf_key_type_id: u32,
    btf_value_type_id: u32,
}

#[repr(C)]
struct BpfProgLoadAttr {
    prog_type: u32,
    insn_cnt: u32,
    insns: u64,
    license: u64,
    log_level: u32,
    log_size: u32,
    log_buf: u64,
    kern_version: u32,
    prog_flags: u32,
    prog_name: [u8; 16],
    prog_ifindex: u32,
    expected_attach_type: u32,
}

struct Hook {
    probe_name: &'static str,
    perf_fd: i32,
    prog_fd: i32,
}

/// 一次采集会话。Drop 时摘除 perf 事件、关闭程序、删除 kprobe。
pub struct Session {
    ring_fd: i32,
    drop_fd: i32,
    inflight_fd: Option<i32>,
    hooks: Vec<Hook>,
    stop: Arc<AtomicBool>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl Drop for Session {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
        // 先关掉全部 perf/prog fd，再统一删探针：删除的前提是内核已经不再把这个
        // 事件当作"正在被 perf 使用"。逐条"关一个删一个"会让每条都落在最不利的
        // 时序上，而批量删除至少让后排的探针多等一个批次的时间。
        detach_hooks(&mut self.hooks);
        // SAFETY: 消费线程已被 join、闭包副本随线程消亡，此刻只有本会话持有这三个 fd。
        unsafe { close_session_map_fds(self.ring_fd, self.drop_fd, self.inflight_fd) };
        ACTIVE.store(false, Ordering::Relaxed);
    }
}

/// 关闭会话持有的三个 map fd（ringbuf、drop 计数、配对暂存）。
///
/// 三个会话收尾路径（`Session::Drop`、`try_start` 半途失败、消费线程 spawn 失败）
/// 共用，避免同一段 unsafe 复制三份。调用方必须保证此刻没有任何线程仍持有这些
/// fd 的副本：消费线程要么尚未启动、要么已被 join；`move` 闭包拿到的是 `i32`
/// 副本，随闭包一起消亡。
///
/// # Safety
///
/// 三个 fd 必须由本进程的 bpf 系统调用创建，且调用时是唯一持有者；重复关闭
/// 会把别的 fd 当成它们关掉。
unsafe fn close_session_map_fds(ring_fd: i32, drop_fd: i32, inflight_fd: Option<i32>) {
    // SAFETY: 由上方 Safety 契约保证 fd 合法且唯一持有。
    unsafe {
        libc::close(ring_fd);
        libc::close(drop_fd);
        if let Some(fd) = inflight_fd {
            libc::close(fd);
        }
    }
}

/// 摘掉一组钩子：先关 fd，再批量删除 kprobe 事件。
///
/// Session::Drop 与 spawn 失败清理共用。删除是**尽力而为**：内核在
/// `trace_probe_is_enabled` / `trace_event_dyn_busy` / `unregister_kprobe_event`
/// 任一成立时返回 EBUSY（v5.15 `unregister_trace_kprobe`），而 perf 引用的释放
/// 是异步的——真机实测残留可在 teardown 后存活数十秒到数分钟。删不掉不算错误：
/// 下次 attach 会通过 `stale_probe_matches` 复用同名残留（见 `attach_hook`），
/// 这里只把失败的探针名打进 WARN 留证，不再静默吞掉。
fn detach_hooks(hooks: &mut Vec<Hook>) {
    for hook in hooks.iter() {
        // SAFETY: fd 均由本会话创建并独占。
        unsafe {
            libc::close(hook.perf_fd);
            libc::close(hook.prog_fd);
        }
    }
    let mut pending: Vec<String> = hooks
        .iter()
        .map(|hook| hook.probe_name.to_string())
        .collect();
    hooks.clear();
    if !remove_probes_with_retry(&mut pending) {
        log::warn!(
            "ebpf session detach incomplete pending={} probes={:?}",
            pending.len(),
            pending
        );
    }
}

/// 尝试启动 eBPF 采集；不可用时返回 None（调用方继续走 inotify）。
///
/// 判定原则：**能挂上一个真实钩子才算可用**。之前那版用"有 BTF + 能建 map"
/// 预判，既会漏判（没有 BTF 但 kprobe 可用），也会误判（建 map 成功但 verifier
/// 拒绝），所以改成直接试着挂，挂不上才降级。
pub fn start() -> Option<Session> {
    if !tracefs_ready() {
        record_state("unavailable reason=no_tracefs");
        log::warn!("ebpf monitor unavailable reason=no_tracefs");
        return None;
    }
    // 启动前清一次历史残留。清不干净也继续往下走：attach 会复用规格一致的残留，
    // 只有"规格不一致且删不掉"才会真正失败——那种情况在下面按 stale_probes 落状态，
    // 不再伪装成"内核不支持 kprobe"。
    remove_stale_probes();
    let mut last_errno = 0;
    let mut attempts_done = 0;
    for attempt in 1..=RETRY_ATTEMPTS {
        attempts_done = attempt;
        match try_start() {
            Ok(session) => {
                let attached = session.hooks.len();
                // 关键钩子：open/mkdir/delete/rename 主链路。缺任意一个都会造成明显缺口，
                // 状态标 degraded 而不是静默 ok（attrib 类属次要，默认被过滤器排除）。
                let critical_ok = session
                    .hooks
                    .iter()
                    .filter(|hook| CRITICAL_PROBES.contains(&hook.probe_name))
                    .count();
                let critical_total = CRITICAL_PROBES.len();
                if critical_ok < critical_total {
                    record_state(&format!(
                        "degraded hooks={attached} critical={critical_ok}/{critical_total} attempts={attempt}"
                    ));
                } else {
                    record_state(&format!(
                        "ok hooks={attached} critical={critical_ok}/{critical_total} attempts={attempt}"
                    ));
                }
                return Some(session);
            }
            Err(errno) => {
                last_errno = errno;
                if attempt < RETRY_ATTEMPTS && is_retryable(errno) {
                    // 开机早期 tracefs 可能刚挂上、或上次异常退出的探测点还没释放，
                    // 这类失败隔一两秒重试就能过，不必整个会话退化。
                    log::info!("ebpf start retry attempt={attempt} errno={errno}");
                    std::thread::sleep(Duration::from_secs(if attempt == 1 { 1 } else { 3 }));
                    continue;
                }
                break;
            }
        }
    }
    // EEXIST 与"内核不支持"是两回事：它表示有同名残留探针且规格对不上（复用路径
    // 走不通），用户需要看到"探针残留"而不是"设备不支持"。其它 errno 原样上报。
    let reason = if last_errno == libc::EEXIST {
        "stale_probes".to_string()
    } else {
        format!("errno_{last_errno}")
    };
    record_state(&format!(
        "unavailable reason={reason} attempts={attempts_done}"
    ));
    log::warn!("ebpf monitor unavailable reason={reason} errno={last_errno}");
    None
}

/// 建表、挂钩子、起消费线程。任一步失败返回 errno（-1 表示无具体 errno）。
fn try_start() -> Result<Session, i32> {
    let ring_fd =
        create_map(BPF_MAP_TYPE_RINGBUF, 0, 0, RING_BYTES, b"srxring").ok_or_else(last_errno)?;
    let Some(drop_fd) = create_map(BPF_MAP_TYPE_PERCPU_ARRAY, 4, 8, 1, b"srxdrop") else {
        // SAFETY: ring_fd 由 bpf 调用创建。
        unsafe { libc::close(ring_fd) };
        return Err(last_errno());
    };
    // 配对探针（mkdir/mkdirat）的事件暂存表：入口存、返回取。LRU 变体让
    // 极端情况下的残留表项（返回探针未命中的进程异常）自淘汰，无需任何
    // 周期性清理。value 尺寸即 evt 全长（EVENT_LEN）。
    // 创建失败只牺牲 mkdir/mkdirat 配对（critical 判定让目录树兜底），
    // open 等直报探针照常挂——不至于整个后端不可用。
    let inflight_fd = create_map(
        BPF_MAP_TYPE_LRU_HASH,
        8,
        EVENT_LEN as u32,
        INFLIGHT_MAX_ENTRIES,
        b"srxinflight",
    );
    if inflight_fd.is_none() {
        log::warn!(
            "ebpf inflight map create failed errno={}, mkdir/mkdirat paired probes disabled",
            last_errno()
        );
    }

    let mut hooks = Vec::new();
    let mut failed: Vec<&'static str> = Vec::new();
    let mut first_errno = 0;
    for (probe_name, syscall, insns) in HOOK_SPECS {
        let symbol = format!("{}{syscall}", insns::SYSCALL_PREFIX);
        // 配对探针：返回探针先挂（否则入口暂存的事件没有上送方），再挂入口。
        // 返回探针挂不上时入口探针一并跳过——KENTRY 只存不报是静默记录缺口，
        // 宁可整对失败走 critical 兜底，也不留"看起来挂上了实际缺记录"的状态。
        let ret_hook = match KRET_SPECS.iter().find(|spec| spec.0 == *probe_name) {
            Some((_, ret_name, _, ret_insns)) => match inflight_fd {
                Some(fd) => {
                    match attach_hook(
                        ret_name,
                        &symbol,
                        ret_insns,
                        ring_fd,
                        drop_fd,
                        Some(fd),
                        true,
                    ) {
                        Ok(hook) => Some(hook),
                        Err(errno) => {
                            if first_errno == 0 {
                                first_errno = errno;
                            }
                            failed.push(probe_name);
                            log::warn!(
                                "ebpf kret hook attach failed probe={ret_name} errno={errno}"
                            );
                            continue;
                        }
                    }
                }
                None => {
                    failed.push(probe_name);
                    continue;
                }
            },
            None => None,
        };
        match attach_hook(
            probe_name,
            &symbol,
            insns,
            ring_fd,
            drop_fd,
            inflight_fd,
            false,
        ) {
            Ok(hook) => {
                if let Some(ret_hook) = ret_hook {
                    hooks.push(ret_hook);
                }
                hooks.push(hook);
            }
            Err(errno) => {
                if first_errno == 0 {
                    first_errno = errno;
                }
                failed.push(probe_name);
                if let Some(ret_hook) = ret_hook {
                    // 入口探针挂不上，返回探针必须一并摘掉：成对探针的契约是
                    // "整对成功或整对失败"，单独留一半会让采集语义与判据脱节。
                    // 复用批量摘除以获得同样的短退避与失败留证。
                    detach_hooks(&mut vec![ret_hook]);
                }
                log::warn!("ebpf hook attach failed probe={probe_name} errno={errno}");
            }
        }
    }
    if hooks.is_empty() {
        // SAFETY: 这三个 fd 都由本函数的 bpf 调用创建，且没有交给 Session。
        unsafe { close_session_map_fds(ring_fd, drop_fd, inflight_fd) };
        return Err(if first_errno == 0 { -1 } else { first_errno });
    }
    if !failed.is_empty() {
        // 部分失败会让该类操作完全采集不到（例如 openat 失败只剩 rename/delete），
        // 必须显式记录，不能只当作"启动了"。
        log::warn!(
            "ebpf monitor partial hooks failed={failed:?} attached={}",
            hooks.len()
        );
    }
    let critical_attached = hooks
        .iter()
        .filter(|hook| CRITICAL_PROBES.contains(&hook.probe_name))
        .count();
    if critical_attached < CRITICAL_PROBES.len() {
        // 关键钩子不全（例如只剩 truncate 挂上）时不能宣称可用：单后端会直接丢掉
        // open/mkdir/delete/rename 这些主链路记录。保持 ACTIVE=false，让目录树继续兜底，
        // 已挂上的钩子仍然工作（双跑去重负责合并）。
        log::warn!(
            "ebpf monitor critical hooks {critical_attached}/{} attached, keep inotify fallback",
            CRITICAL_PROBES.len()
        );
    } else {
        ACTIVE.store(true, Ordering::Relaxed);
        log::info!("ebpf monitor started hooks={}", hooks.len());
    }

    let hook_count = hooks.len();
    let stop = Arc::new(AtomicBool::new(false));
    let thread = {
        let stop = Arc::clone(&stop);
        let packages = Arc::new(std::sync::Mutex::new(load_package_map()));
        std::thread::Builder::new()
            .name("srx-ebpf".to_string())
            .spawn(move || {
                // 消费线程的任何退出——mmap 失败提前 return、stop 置位正常退出、
                // panic 展开——都意味着 eBPF 后端不再可用。panic 若不接住，线程
                // 静默死亡而 ACTIVE 仍为 true（ACTIVE 只在 Session::Drop 里清除，
                // 而本会话被 mem::forget 泄漏、Drop 永不运行），daemon_monitor
                // 会一直认为"eBPF 在接管"，目录树永不重建，监视从此空白。
                let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    consume_loop(ring_fd, drop_fd, hook_count, packages, stop)
                }));
                if let Err(panic) = outcome {
                    let detail = panic
                        .downcast_ref::<&str>()
                        .map(|s| (*s).to_string())
                        .or_else(|| panic.downcast_ref::<String>().cloned())
                        .unwrap_or_else(|| "<non-string payload>".to_string());
                    log::warn!("ebpf consume thread panicked: {detail}");
                }
                mark_backend_dead(hook_count);
            })
    };
    let thread = match thread {
        Ok(handle) => Some(handle),
        Err(error) => {
            // spawn 失败时闭包被整体丢弃：ring_fd/drop_fd 是 `i32`（Copy），
            // `move` 闭包拿到的是副本，原绑定仍然有效，可以且必须在这里就地关闭
            // ——否则每轮重试失败泄漏 3 个 fd（`RETRY_ATTEMPTS=3`），而会话仍会被
            // 调用方 mem::forget、Drop 永不运行。
            // 关闭顺序与 `Session::Drop` 保持一致（hook fd → 探针 → map fd），
            // 两个收尾路径的行为不该有差别。
            log::warn!("ebpf consume thread spawn failed error={error}");
            detach_hooks(&mut hooks);
            // SAFETY: 这三个 fd 均由本轮 bpf 调用创建并归本函数所有；闭包里没有
            // 使用 inflight_fd，ring_fd/drop_fd 的副本随失败的闭包一起丢弃，
            // 从未被任何线程引用，因此这里是唯一持有者。
            unsafe { close_session_map_fds(ring_fd, drop_fd, inflight_fd) };
            // 关键钩子齐备时上面已置位 ACTIVE，而 ACTIVE 只表示"关键钩子挂上了"，
            // 不等于有线程在消费 ringbuf。`authoritative()` 只读 ACTIVE，且
            // daemon_monitor 现在会据此释放 inotify 目录树：不清掉这个位就会变成
            // "树已释放、事件无人消费"的彻底空白，重试也走同一分支。
            ACTIVE.store(false, Ordering::Relaxed);
            return Err(libc::ENOMEM);
        }
    };
    Ok(Session {
        ring_fd,
        drop_fd,
        inflight_fd,
        hooks,
        stop,
        thread,
    })
}

/// tracefs 是否挂载（唯一前置条件；不再用 BTF 判断，因为我们不用 CO-RE）。
fn tracefs_ready() -> bool {
    std::path::Path::new(&tracefs_path("kprobe_events")).exists()
}

/// 只有"可能瞬态"的错误才值得重试。
///
/// errno=524 不在其中：它是内核内部错误码 ENOTSUPP（不在 libc errno 体系里）
/// 经 bpf() 透传到用户态，代表 JIT/verifier 层面明确拒绝（例如 5.15 arm64 JIT
/// 不支持 BPF_ADD|BPF_FETCH 原子指令），不是瞬态故障，重试只会白等。正确处置
/// 是修指令集——events.c 已约定只用 5.8（ringbuf 地板）前就支持的指令。
fn is_retryable(errno: i32) -> bool {
    // EEXIST / EBUSY：上次异常退出留下的探测点尚未释放；
    // ENOSPC：verifier 日志或指令预算瞬时打满；ENOMEM：内核内存瞬时紧张。
    matches!(
        errno,
        libc::EEXIST | libc::EBUSY | libc::ENOSPC | libc::ENOMEM
    )
}

/// 读取 per-CPU 丢事件计数并求和。
fn read_dropped(map_fd: i32) -> u64 {
    // SAFETY: 只读取系统常量，无副作用。
    let cpus = unsafe { libc::sysconf(libc::_SC_NPROCESSORS_ONLN) }.max(1) as usize;
    let mut buf = vec![0u8; 8 * cpus];
    let key: u32 = 0;
    let mut attr = [0u64; 4];
    attr[0] = map_fd as u64;
    attr[1] = (&raw const key) as u64;
    attr[2] = buf.as_mut_ptr() as u64;
    // SAFETY: attr 指向本栈字段，buf 长度按 CPU 数分配，与 per-CPU 值尺寸一致。
    let rc = unsafe {
        libc::syscall(
            libc::SYS_bpf,
            BPF_MAP_LOOKUP_ELEM,
            attr.as_mut_ptr(),
            std::mem::size_of_val(&attr) as u32,
        )
    };
    if rc != 0 {
        return 0;
    }
    let mut total = 0u64;
    for index in 0..cpus {
        let start = index * 8;
        total += u64::from_ne_bytes(buf[start..start + 8].try_into().unwrap_or([0; 8]));
    }
    total
}

fn last_errno() -> i32 {
    std::io::Error::last_os_error().raw_os_error().unwrap_or(-1)
}

/// 采集状态落盘（诊断与管理端读取）：
/// `ok hooks=5 attempts=1` 或 `unavailable reason=errno_13 attempts=3`。
fn record_state(text: &str) {
    use std::os::unix::fs::PermissionsExt;
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |value| value.as_secs());
    let body = format!("{text} ts={stamp}\n");
    let tmp = format!("{STATE_FILE}.tmp");
    if fs::write(&tmp, body.as_bytes()).is_ok() {
        let _ = fs::rename(&tmp, STATE_FILE);
    }
    let _ = fs::set_permissions(STATE_FILE, PermissionsExt::from_mode(0o644));
}

fn create_map(map_type: u32, key_size: u32, value_size: u32, max: u32, name: &[u8]) -> Option<i32> {
    let mut map_name = [0u8; 16];
    for (slot, byte) in map_name.iter_mut().zip(name.iter().take(16)) {
        *slot = *byte;
    }
    let mut attr = BpfMapCreateAttr {
        map_type,
        key_size,
        value_size,
        max_entries: max,
        map_flags: 0,
        inner_map_fd: 0,
        numa_node: 0,
        map_name,
        map_ifindex: 0,
        btf_fd: 0,
        btf_key_type_id: 0,
        btf_value_type_id: 0,
    };
    // SAFETY: 调用方已保证指针与长度有效。
    let fd = unsafe {
        libc::syscall(
            libc::SYS_bpf,
            BPF_MAP_CREATE,
            &raw mut attr,
            std::mem::size_of::<BpfMapCreateAttr>() as u32,
        )
    };
    if fd < 0 {
        log::debug!(
            "ebpf map create failed type={map_type} err={}",
            std::io::Error::last_os_error()
        );
        return None;
    }
    Some(fd as i32)
}

/// 建一条 kprobe/kretprobe、加载对应程序并挂上 perf 事件。
///
/// 模块自身进程的排除在 BPF 侧按 comm 前缀完成（见 events.c 的 is_module_process）：
/// 宿主代开后端文件会把一次访问放大成两条，真机实测 4 秒 8 万条里 99.9% 来自宿主自己，
/// 必须在采集侧就丢掉，不能等用户态过滤。
///
/// `ret=true` 时按 kretprobe 建（tracefs `r:` 行），程序是 KRET 变体：
/// 查 inflight map 取回入口暂存的事件、读真实返回值后上送。其余参数与
/// 入口探针一致；tracepoint id / perf 挂接 / 程序加载对两类探针完全相同。
fn attach_hook(
    probe_name: &'static str,
    symbol: &str,
    insns: &'static [u8],
    ring_fd: i32,
    drop_fd: i32,
    inflight_fd: Option<i32>,
    ret: bool,
) -> Result<Hook, i32> {
    let mut patched = insns.to_vec();
    patch_map_fd(&mut patched, ring_fd, 0x5a5a_1234);
    patch_map_fd(&mut patched, drop_fd, 0x5a5a_7777);
    if let Some(fd) = inflight_fd {
        patch_map_fd(&mut patched, fd, 0x5a5a_8888);
    }

    // 幂等：同名探测点可能来自上次异常退出（或调试期的临时探针）。先试删一次，
    // 但**不能依赖删除成功**：内核在 perf 引用尚未释放时拒绝删除（实测窗口可达
    // 数十秒到数分钟），这时若残留规格与本次一致就直接复用它，否则这一轮 attach
    // 会全部 EEXIST，表现为"钩子一个都挂不上"，还会被上层误报成内核不支持。
    // 删不掉不算错，所以这里不检查返回值（复用路径会接手）。
    remove_probe(probe_name);
    let line = format!("{}:{probe_name} {symbol}\n", if ret { 'r' } else { 'p' });
    if let Err(error) = append_kprobe_event(&line) {
        let errno = error.raw_os_error().unwrap_or(-1);
        if errno == libc::EEXIST && stale_probe_matches(probe_name, symbol, ret) {
            log::warn!("ebpf kprobe reuse leftover name={probe_name}");
        } else {
            log::warn!("ebpf kprobe create failed name={probe_name} err={error}");
            // 写入可能已经落了一半，清一次；不存在时 tracefs 只返回 ENOENT，无副作用。
            remove_probe(probe_name);
            return Err(errno);
        }
    }
    let Some(tracepoint_id) =
        fs::read_to_string(tracefs_path(&format!("events/kprobes/{probe_name}/id")))
            .ok()
            .and_then(|text| text.trim().parse::<u64>().ok())
    else {
        log::warn!("ebpf kprobe id missing name={probe_name}");
        // 探针已经创建成功，这里必须删掉：否则它会常驻内核、每次 syscall 空转。
        remove_probe(probe_name);
        return Err(libc::ENOENT);
    };
    let _ = fs::write(
        tracefs_path(&format!("events/kprobes/{probe_name}/enable")),
        b"1",
    );

    let prog_fd = match load_program(&patched, probe_name) {
        Ok(fd) => fd,
        Err(errno) => {
            remove_probe(probe_name);
            return Err(errno);
        }
    };
    let perf_fd = match attach(tracepoint_id, prog_fd) {
        Ok(fd) => fd,
        Err(errno) => {
            // SAFETY: prog_fd 由 bpf 系统调用创建。
            unsafe { libc::close(prog_fd) };
            remove_probe(probe_name);
            return Err(errno);
        }
    };
    Ok(Hook {
        probe_name,
        perf_fd,
        prog_fd,
    })
}

/// 把 `ld_imm64` 里的 64 位魔法常量换成真实 map fd（src 改为 BPF_PSEUDO_MAP_FD）。
fn patch_map_fd(insns: &mut [u8], map_fd: i32, magic: i32) {
    for index in 0..insns.len() / 8 {
        let start = index * 8;
        if insns[start] != 0x18 {
            continue;
        }
        let high = i32::from_ne_bytes([
            insns[start + 12],
            insns[start + 13],
            insns[start + 14],
            insns[start + 15],
        ]);
        if high != magic {
            continue;
        }
        let dst = insns[start + 1] & 0x0f;
        insns[start + 1] = (1 << 4) | dst;
        insns[start + 4..start + 8].copy_from_slice(&map_fd.to_ne_bytes());
        insns[start + 12..start + 16].copy_from_slice(&0i32.to_ne_bytes());
    }
}

fn load_program(insns: &[u8], name: &str) -> Result<i32, i32> {
    // 先静默加载：开 log 时内核会把整条 verifier 轨迹写进 log 缓冲，缓冲不够
    // 会直接返回 ENOSPC（os error 28），看起来像"空间不足"，实际是日志溢满。
    let first_errno = match try_load(insns, name, 0, &mut Vec::new()) {
        Ok(fd) => return Ok(fd),
        Err(errno) => errno,
    };
    let mut log = vec![0u8; 128 * 1024];
    match try_load(insns, name, 1, &mut log) {
        Ok(fd) => Ok(fd),
        Err(errno) => {
            log.truncate(log.iter().position(|b| *b == 0).unwrap_or(log.len()));
            // 只打日志尾部：verifier 的结论（invalid / program too big / JIT 错误）
            // 在轨迹最后几行，而运行日志单条传输有约 16KB 截断，打全量恰好把
            // 结论截掉（2026-12-05 排查 5.15 errno=524 时实测）。
            let text = String::from_utf8_lossy(&log).trim().to_string();
            const LOG_TAIL_BYTES: usize = 4096;
            let tail = if text.len() <= LOG_TAIL_BYTES {
                text
            } else {
                let mut cut = text.len() - LOG_TAIL_BYTES;
                // 截点必须落在字符边界上：字节切片遇多字节字符中间会 panic，
                // 而 load_program 在 daemon 主线程的启动路径上，panic 就是起不来。
                while cut > 0 && !text.is_char_boundary(cut) {
                    cut -= 1;
                }
                let line_start = text[cut..]
                    .find('\n')
                    .map(|offset| cut + offset + 1)
                    .unwrap_or(cut)
                    .min(text.len());
                format!("…{}", &text[line_start..])
            };
            log::warn!("ebpf prog load failed prog={name} errno={errno} log_tail={tail}");
            Err(if errno == 0 { first_errno } else { errno })
        }
    }
}

fn try_load(insns: &[u8], name: &str, log_level: u32, log: &mut Vec<u8>) -> Result<i32, i32> {
    let license = CString::new("GPL").map_err(|_| libc::EINVAL)?;
    let mut prog_name = [0u8; 16];
    for (slot, byte) in prog_name.iter_mut().zip(name.bytes()) {
        *slot = byte;
    }
    let mut attr = BpfProgLoadAttr {
        prog_type: BPF_PROG_TYPE_KPROBE,
        insn_cnt: (insns.len() / 8) as u32,
        insns: insns.as_ptr() as u64,
        license: license.as_ptr() as u64,
        log_level,
        log_size: log.len() as u32,
        log_buf: if log.is_empty() {
            0
        } else {
            log.as_mut_ptr() as u64
        },
        kern_version: 0,
        prog_flags: 0,
        prog_name,
        prog_ifindex: 0,
        expected_attach_type: 0,
    };
    // SAFETY: attr 各字段指向本函数栈上的有效内存；insns 来自内嵌的常量指令块。
    let fd = unsafe {
        libc::syscall(
            libc::SYS_bpf,
            BPF_PROG_LOAD,
            &raw mut attr,
            std::mem::size_of::<BpfProgLoadAttr>() as u32,
        )
    };
    if fd < 0 {
        let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(-1);
        log::debug!("ebpf prog load attempt failed prog={name} level={log_level} errno={errno}");
        return Err(errno);
    }
    Ok(fd as i32)
}

/// 删除探针时的退避序列（毫秒）；第 0 项不等待，直接试第一次。
///
/// 为什么要重试：内核在 `unregister_trace_kprobe()` 里对"事件仍启用 / dyn 事件还有
/// 引用 / 仍被 ftrace 或 perf 占用"三种情况都返回 EBUSY，而 perf 引用的释放是异步的。
/// 真机实测（ishtar / 5.15.194）teardown 后 0.5 s、15 s 删除同一条探针都还是 EBUSY，
/// 同一批残留约 80 s 后才自行消失；另一轮残留更扛了 6 分钟以上。窗口长度不可预期，
/// 所以这里只做**短**退避（一批总共 ≤370 ms）把"正常时序"的失败吸收掉，长窗口靠
/// `attach_hook` 的残留复用路径兜底，绝不把配置切换卡在等待上。
const PROBE_REMOVE_BACKOFF_MS: [u64; 4] = [0, 20, 50, 300];

/// 尽最大努力删除给定探针，返回是否全部删干净；失败的探针名保留在 `pending` 里。
///
/// 只用于**批量**拆除（会话 teardown、启动清扫）：退避是按批共享的，一条探针单独
/// 走一遍退避没有意义——真机上单条 busy 窗口是分钟级，短退避跨不过去，只会把
/// attach 路径白睡 18×370 ms。
fn remove_probes_with_retry(pending: &mut Vec<String>) -> bool {
    for delay_ms in PROBE_REMOVE_BACKOFF_MS {
        if pending.is_empty() {
            return true;
        }
        if delay_ms > 0 {
            std::thread::sleep(std::time::Duration::from_millis(delay_ms));
        }
        pending.retain(|name| !remove_probe(name));
    }
    pending.is_empty()
}

/// 尝试删除一条探针：先关使能（事件仍启用时内核直接 EBUSY），再追加 `-:` 命令。
/// 只试一次、不等待；结果交给调用方决定是留着复用还是继续重试。
fn remove_probe(probe_name: &str) -> bool {
    // 使能文件可能不存在（探针已被别人删掉），写失败本身不构成问题。
    let _ = fs::write(
        tracefs_path(&format!("events/kprobes/{probe_name}/enable")),
        b"0",
    );
    match append_kprobe_event(&format!("-:{probe_name}\n")) {
        Ok(()) => true,
        Err(error) => {
            log::debug!("ebpf kprobe remove failed name={probe_name} err={error}");
            false
        }
    }
}

/// 以 O_APPEND 追加一条 kprobe_events 命令。
///
/// **禁止改成 `O_TRUNC`（shell 的 `>`）**：内核 `dyn_event_open()` 在 O_TRUNC 时会先
/// 执行 `dyn_events_release_all(NULL)`，只要还有一个动态事件在忙就整体返回 EBUSY。
/// 本机（MIUI + miuibpf）常驻一个 busy 探针，`echo ... > kprobe_events` 永久失败，
/// 用它排障会得出"内核不支持 kprobe"的错误结论。
fn append_kprobe_event(command: &str) -> std::io::Result<()> {
    let mut file = fs::OpenOptions::new()
        .append(true)
        .open(tracefs_path("kprobe_events"))?;
    file.write_all(command.as_bytes())
}

/// 清扫历史 `srx_*` 探针。
///
/// 探针一旦创建就常驻内核，即使没有 perf 事件挂着也会在每次 syscall 命中时触发——
/// 改过名/删掉的旧探针不清理就是永久空转开销。启动时扫一次 `kprobe_events` 即可，
/// 不需要任何定时检查。
///
/// 与旧实现的差别：**不再有 `keep` 白名单**。旧版本只删"不在当前清单里"的探针，
/// 而同名残留正好在清单里，于是整条被跳过 —— 残留永远清不掉，下次 attach 全部
/// EEXIST，最后被翻译成"内核不支持 kprobe"。清不干净也不算失败（不阻塞启动）：
/// 由 `attach_hook` 的复用路径继续处理，所以这里只留日志、不把结果抛给调用方。
fn remove_stale_probes() {
    let Ok(text) = fs::read_to_string(tracefs_path("kprobe_events")) else {
        return;
    };
    let mut pending: Vec<String> = Vec::new();
    for line in text.lines() {
        // 行格式 `p:kprobes/srx_openat __arm64_sys_openat`、`r16:kprobes/srx_mkdirat_ret ...`。
        // 必须按"kind:group/name"解析：旧实现写死 `r:kprobes/` 前缀，而设备上确实存在
        // 带 maxactive 的 `r16:` 条目（历史版本/调试遗留），这类条目永远匹配不到。
        let Some((kind, rest)) = line.split_once(':') else {
            continue;
        };
        if !kind.starts_with('p') && !kind.starts_with('r') {
            continue;
        }
        let Some(rest) = rest.strip_prefix("kprobes/") else {
            continue;
        };
        let Some(name) = rest.split_whitespace().next() else {
            continue;
        };
        if name.starts_with("srx_") {
            pending.push(name.to_string());
        }
    }
    if pending.is_empty() {
        return;
    }
    log::info!("ebpf sweep stale probes count={}", pending.len());
    if remove_probes_with_retry(&mut pending) {
        log::info!("ebpf sweep stale probes done");
    } else {
        log::warn!(
            "ebpf sweep stale probes incomplete pending={} probes={:?}",
            pending.len(),
            pending
        );
    }
}

/// 判断 `kprobe_events` 里已存在的同名探针是否与本次要挂的规格完全一致。
///
/// 一致就能直接复用（读它的 id 挂新的 perf 事件），不必等内核把旧事件释放掉；
/// 不一致（例如旧版本改过 probe 点）时才必须删除后重建。
fn stale_probe_matches(probe_name: &str, symbol: &str, ret: bool) -> bool {
    let Ok(text) = fs::read_to_string(tracefs_path("kprobe_events")) else {
        return false;
    };
    text.lines().any(|line| {
        let Some((kind, rest)) = line.split_once(':') else {
            return false;
        };
        let is_ret = kind.starts_with('r');
        let is_entry = kind.starts_with('p');
        if (ret && !is_ret) || (!ret && !is_entry) {
            return false;
        }
        let Some(rest) = rest.strip_prefix("kprobes/") else {
            return false;
        };
        let mut fields = rest.split_whitespace();
        if fields.next() != Some(probe_name) {
            return false;
        }
        // 行格式：`<kind>:kprobes/<name> <symbol> [+offs(arg)]`。
        fields.next() == Some(symbol)
    })
}

fn attach(tracepoint_id: u64, prog_fd: i32) -> Result<i32, i32> {
    let mut attr = [0u8; 128];
    attr[0..4].copy_from_slice(&PERF_TYPE_TRACEPOINT.to_ne_bytes());
    attr[4..8].copy_from_slice(&128u32.to_ne_bytes());
    attr[8..16].copy_from_slice(&tracepoint_id.to_ne_bytes());
    // SAFETY: attr 是齐平的 128 字节缓冲，布局与 perf_event_attr 前缀一致。
    let fd = unsafe {
        libc::syscall(
            libc::SYS_perf_event_open,
            attr.as_ptr(),
            0i32,
            -1i32,
            -1i32,
            0u64,
        )
    };
    if fd < 0 {
        let error = std::io::Error::last_os_error();
        log::warn!("ebpf perf open failed err={error}");
        return Err(error.raw_os_error().unwrap_or(-1));
    }
    let fd = fd as i32;
    // SAFETY: fd 与 prog_fd 均由本会话创建。
    let rc = unsafe { libc::ioctl(fd, PERF_EVENT_IOC_SET_BPF as _, prog_fd as libc::c_ulong) };
    if rc != 0 {
        let error = std::io::Error::last_os_error();
        log::warn!("ebpf set bpf failed err={error}");
        // SAFETY: fd 由本会话创建并独占，只在这里关闭一次。
        unsafe { libc::close(fd) };
        return Err(error.raw_os_error().unwrap_or(-1));
    }
    // SAFETY: fd 由本会话创建且已绑定程序。
    let rc = unsafe { libc::ioctl(fd, PERF_EVENT_IOC_ENABLE as _, 0) };
    if rc != 0 {
        let error = std::io::Error::last_os_error();
        log::warn!("ebpf enable failed err={error}");
        // SAFETY: fd 由本会话创建并独占，只在这里关闭一次。
        unsafe { libc::close(fd) };
        return Err(error.raw_os_error().unwrap_or(-1));
    }
    Ok(fd)
}

/// ringbuf 的两段映射。用守卫持有，线程 panic 展开时也会释放——
/// 否则每次异常都会漏掉约 1MB 地址空间（munmap 写在函数末尾，panic 时执行不到）。
struct RingMapping {
    consumer: *mut libc::c_void,
    data: *mut libc::c_void,
    page: usize,
    ring: usize,
}

impl Drop for RingMapping {
    fn drop(&mut self) {
        // SAFETY: 两段映射由本结构独占，且只在这里释放一次。
        unsafe {
            let _ = libc::munmap(self.consumer, self.page);
            let _ = libc::munmap(self.data, self.ring * 2);
        }
    }
}

fn consume_loop(
    ring_fd: i32,
    drop_fd: i32,
    hook_count: usize,
    packages: Arc<std::sync::Mutex<HashMap<u32, String>>>,
    stop: Arc<AtomicBool>,
) {
    let page = 4096usize;
    let ring = RING_BYTES as usize;
    // SAFETY: 两段映射都针对本进程持有的 ringbuf fd，长度按内核要求对齐。
    let consumer_map = unsafe {
        libc::mmap(
            std::ptr::null_mut(),
            page,
            libc::PROT_READ | libc::PROT_WRITE,
            libc::MAP_SHARED,
            ring_fd,
            0,
        )
    };
    // SAFETY: 调用方已保证指针与长度有效。
    let data_map = unsafe {
        libc::mmap(
            std::ptr::null_mut(),
            ring * 2,
            libc::PROT_READ,
            libc::MAP_SHARED,
            ring_fd,
            page as libc::off_t,
        )
    };
    if consumer_map == libc::MAP_FAILED || data_map == libc::MAP_FAILED {
        log::warn!(
            "ebpf ring mmap failed err={}",
            std::io::Error::last_os_error()
        );
        return;
    }
    let mapping = RingMapping {
        consumer: consumer_map,
        data: data_map,
        page,
        ring,
    };
    let consumer_ptr = mapping.consumer.cast::<u64>();
    let producer_ptr = mapping.data as *const u64;
    let last_package_refresh_base = crate::platform::paths::monotonic_ms();
    let mut last_package_refresh = last_package_refresh_base;
    let mut last_dropped = 0u64;
    // 只 poll ringbuf：perf 事件挂 BPF 后没有可读环形缓冲，poll 会立刻返回 POLLHUP，
    // 拿它做"钩子丢失"检测全是误报。实际上内核也不允许删除仍挂着 perf 事件的 kprobe
    // （返回 EBUSY），所以"钩子被外部摘掉"这条路径不存在；进程级失效由看门狗覆盖。
    let mut poll_fd = libc::pollfd {
        fd: ring_fd,
        events: libc::POLLIN,
        revents: 0,
    };
    let mut use_poll = true;
    while !stop.load(Ordering::Relaxed) {
        // SAFETY: 指针指向 ringbuf 映射，偏移已按记录长度校验。
        let producer = unsafe { std::ptr::read_volatile(producer_ptr) };
        let mut consumer = unsafe { std::ptr::read_volatile(consumer_ptr) };
        // 每轮取一次锁，drain 期间复用（消费者是单线程，锁竞争只来自 5 分钟一次的刷新）。
        // drain 放进独立作用域：锁必须在周期性刷新之前释放。
        // std::sync::Mutex 不可重入，同一线程重复 lock 会永久阻塞（真机实测：
        // 未知 uid 触发按需刷新后，采集线程卡在 futex，记录从此静默）。
        {
            let packages_guard = packages.lock().ok();
            while consumer < producer {
                let offset = (consumer % ring as u64) as usize;
                // data 映射的前 page 字节是 producer 位置，记录区从 page 开始。
                // SAFETY: 指针在 ringbuf 映射内，偏移已校验。
                let record = unsafe { (mapping.data as *const u8).add(mapping.page + offset) };
                // SAFETY: 记录区从页边界开始，每条记录按 8 字节推进，记录头满足 u32 的对齐要求。
                let header = unsafe { std::ptr::read_volatile(record.cast::<u32>()) };
                // 头部低 30 位是长度，最高位 BUSY、次高位 DISCARD（见内核 bpf_ringbuf_hdr）。
                // 不处理 BUSY 会读到未写完的记录：长度是 len|0x8000_0000，既会被当成合法
                // 事件解析（历史上打出过 srx_hostbind 这种垃圾记录），又会把 consumer 推进
                // 一整个环，之后永远 consumer >= producer ——真机上表现为「启动约 30 秒后
                // 采集静默、线程仍在、状态仍是 ok」。
                const BUSY_BIT: u32 = 1 << 31;
                const DISCARD_BIT: u32 = 1 << 30;
                let busy = header & BUSY_BIT != 0;
                let discard = header & DISCARD_BIT != 0;
                let len = (header & !(BUSY_BIT | DISCARD_BIT)) as usize;
                if busy {
                    // 生产者还没提交：不推进 consumer，下一轮再看。
                    break;
                }
                if len == 0 {
                    // 空记录：只跳过头部，不能跳到环末尾（那会吞掉后面所有待处理记录）。
                    consumer += 8;
                    continue;
                }
                if discard {
                    // 生产者显式丢弃的记录：按长度对齐跳过，不解析内容。
                    consumer = record_end(consumer, len);
                    continue;
                }
                if len >= EVENT_LEN {
                    // 只有长度足够的记录才解析，短记录视为损坏并跳过
                    // SAFETY: 指针在 ringbuf 映射内，偏移已校验。
                    let payload = unsafe { record.add(8) };
                    if let Some(guard) = packages_guard.as_deref() {
                        dispatch(payload, len, guard);
                    }
                }
                // ringbuf 记录的 len 只计 payload（不含 8 字节头）。
                consumer += (len as u64 + 8).next_multiple_of(8);
            }
        }
        // SAFETY: 指针来自 ringbuf 映射的消费者位置页。
        unsafe { std::ptr::write_volatile(consumer_ptr, consumer) };
        let now = crate::platform::paths::monotonic_ms();
        let dropped = read_dropped(drop_fd);
        if dropped > last_dropped {
            log::warn!("ebpf ring dropped events total={dropped}");
            // 写回状态文件：管理端/诊断可以直接看到"本轮采集有丢包"，不必翻日志。
            record_state(&format!(
                "ok hooks={hook_count} attempts=1 dropped={dropped}"
            ));
            last_dropped = dropped;
        }
        // 事件驱动的按需刷新（新装应用）＋ 兜底的长周期刷新，二者都比固定节拍省。
        // 最小间隔 10 秒，避免大量未知 uid 时反复读 packages.list。
        let near_refresh = now.saturating_sub(last_package_refresh) >= PACKAGE_REFRESH_MS;
        let demand_refresh = PACKAGE_REFRESH_REQUESTED.swap(false, Ordering::Relaxed)
            && now.saturating_sub(last_package_refresh) >= PACKAGE_REFRESH_MIN_MS;
        if near_refresh || demand_refresh {
            last_package_refresh = now;
            let refreshed = load_package_map();
            if let Ok(mut guard) = packages.lock() {
                *guard = refreshed;
            }
        }
        // 等新事件：ringbuf fd 可 poll，有数据立即返回；超时用于周期性刷新。
        // 不能用固定节拍轮询——项目里所有常驻循环都要求事件驱动。
        // 驻留复判先于 poll：写入类观察在窗口内等请求 hint 落位后裁决（与 inotify
        // 侧 pending_observations 同构）；poll 超时据此收紧到最近到期点，无事件时
        // 也只等到下一个复判时刻，不引入固定节拍。
        crate::daemon_monitor::flush_due_ebpf_observations();
        let poll_timeout = match crate::daemon_monitor::ebpf_pending_flush_delay_ms() {
            Some(delay) => delay
                .min(i64::from(POLL_TIMEOUT_MS))
                .max(1)
                .min(i64::from(libc::c_int::MAX)) as libc::c_int,
            None => POLL_TIMEOUT_MS,
        };
        if use_poll {
            // SAFETY: 传给 poll 的地址指向一个已初始化的 pollfd，数量为 1，内核可写回
            // revents；超时值已收敛到 c_int 范围内，不会因截断变成负值而无限等待。
            let rc = unsafe { libc::poll(&raw mut poll_fd, 1, poll_timeout) };
            if rc < 0 {
                let error = std::io::Error::last_os_error();
                if error.raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                log::warn!("ebpf ring poll failed err={error}, fallback to sleep loop");
                use_poll = false;
            } else if rc > 0 && (poll_fd.revents & (libc::POLLERR | libc::POLLNVAL)) != 0 {
                log::warn!(
                    "ebpf ring poll revents=0x{:x}, fallback to sleep loop",
                    poll_fd.revents
                );
                use_poll = false;
            }
        } else {
            std::thread::sleep(Duration::from_millis(POLL_SLEEP_MS));
        }
    }
    // 映射由 `mapping` 的 Drop 释放。
}

/// 一条记录占用的总字节数（8 字节头 + 载荷，按 8 字节对齐）。
/// 与 libbpf 的消费推进规则一致：`(len + BPF_RINGBUF_HDR_SZ)` 向上取整到 8。
fn record_end(position: u64, payload_len: usize) -> u64 {
    let total = position + payload_len as u64 + 8;
    (total + 7) & !7
}

fn dispatch(payload: *const u8, len: usize, packages: &HashMap<u32, String>) {
    // SAFETY: 调用方已保证指针与长度有效。
    let read_u32 = |offset: usize| unsafe {
        let mut buf = [0u8; 4];
        std::ptr::copy_nonoverlapping(payload.add(offset), buf.as_mut_ptr(), 4);
        u32::from_ne_bytes(buf)
    };
    let read_str = |offset: usize, cap: usize| {
        let avail = len.saturating_sub(offset).min(cap);
        let mut bytes = vec![0u8; avail];
        // SAFETY: 源指针在 ringbuf 映射内，长度已由记录长度与偏移校验。
        unsafe {
            std::ptr::copy_nonoverlapping(payload.add(offset), bytes.as_mut_ptr(), avail);
        }
        let end = bytes.iter().position(|b| *b == 0).unwrap_or(bytes.len());
        String::from_utf8_lossy(&bytes[..end]).to_string()
    };
    let tgid = read_u32(4);
    let uid = read_u32(8);
    let kind = read_u32(12);
    let dfd = read_u32(16).cast_signed();
    let dfd2 = read_u32(20).cast_signed();
    // 配对探针（mkdir/mkdirat，KRET 变体）从 syscall 返回侧带来的真实返回值；
    // 直报事件恒 0（入口处拿不到结果）。ret_verified 区分占位与真实结果。
    let ret = read_u32(28).cast_signed();
    let ret_verified = matches!(kind, 6 | 9);
    let raw_path = read_str(32, PATH_MAX);
    let raw_path2 = read_str(32 + PATH_MAX, PATH_MAX);

    // uid 直接命中的包名；共享 uid 组映射为空串、完全未知的 uid 也是空串，
    // 两者都交给 daemon_monitor 的反查链（与 inotify 同一套），不在这里丢记录。
    let package = packages.get(&uid).map_or_else(
        || {
            // 新装应用/尚未进映射表：置位请求刷新，本次先交给反查链兜底。
            PACKAGE_REFRESH_REQUESTED.store(true, Ordering::Relaxed);
            String::new()
        },
        |name| name.clone(),
    );
    // 展示路径统一成 /storage/emulated/<u>/... 形态：inotify 侧记录的就是这个形态，
    // 过滤规则（如 excluded_paths 的 "Android/data"）与展示匹配才能同判。
    let resolved = resolve_path(&raw_path, tgid, dfd);
    let display_path = to_display_path(&resolved);
    let unresolved = display_path.starts_with("<unresolved");
    if unresolved {
        // 未解析（dirfd 在解析前已关闭）时连前缀都判不出来，范围检查（is_target_path）
        // 也做不了：范围检查要求路径落在 /storage/emulated 的监视目录内，未解析行是
        // 监视记录里唯一可能指向公共存储之外（典型是应用私有目录）的来源。早期只对
        // root/系统 uid 丢弃（防 vendor 开机动作借道冒进，2026-12-05 ishtar 六条
        // <unresolved dfd=N> 即 root 的 cp 毫秒级退出），应用 uid 走"逃生门"保留，
        // 初衷是 mtio 类工具经 dirfd 写公共存储的场景。但真机观测两批未解析行全是
        // 噪音（2026-12-06 XTao 设备 5/5：抖音 tombstone.txt/dlog.txt、饿了么
        // font-family，都是应用经已关闭句柄写自己私有目录，解析成功就会被用户的
        // Android/data 过滤器滤掉），逃生门从未产出过有效记录，保留下来只会把
        // <unresolved dfd=N> 占位符原样带进监视页。现在一律丢弃，留一条 info 级
        // 日志（running.log 默认 WARN 不可见，开详细日志即可追溯）供诊断；句柄
        // 存活的绝大多数场景仍能正常解析并上报，不受影响。若留痕中出现"相对路径
        // 写公共存储且句柄秒关"的真实实例，升级方向是 BPF 源头解析（syscall 入口
        // 事件点内核侧 d_path，入口处句柄必然有效，竞态归零）。
        log::info!(
            "ebpf unresolved dirfd dropped uid={uid} tgid={tgid} dfd={dfd} kind={kind} raw={raw_path}"
        );
        return;
    }
    if !is_target_path(&display_path) {
        return;
    }
    let (operation, mask) = match kind {
        1 | 3 => ("open:write", 0x8u32),
        // unlinkat / unlink / rmdir：目录与文件删除都归 delete
        2 | 7 | 8 => ("delete", 0x200u32),
        // 重命名：renameat2 / renameat / rename 三个入口都覆盖
        4 | 10 | 11 => ("rename", 0x40u32 | 0x80u32),
        // 建目录：mkdirat / mkdir 两个入口都覆盖
        6 | 9 => ("mkdir", 0x100u32),
        // fchmodat / fchownat / utimensat / truncate：attrib 类，
        // 默认过滤器会排除，保留能力以便用户放开过滤后可见
        12..=15 => ("attrib", 0x2u32),
        // linkat / symlinkat：inotify 侧按 IN_CREATE 处理，这里用 create，
        // 默认过滤器不排除 create*，与 inotify 可见性一致。
        16 | 17 => ("create", 0x100u32),
        _ => return,
    };
    let backend_path = to_backend_path(&display_path);
    // 绕过 MP 视图的直删（root 文件管理器对 /data/media 操作）会把 MP 的节点簿记
    // 留在幽灵态：同名 O_CREAT 恒 ENOENT（模拟器 2026-12-05 四步复现）。治愈只在
    // 文件 unlink 事件上触发；rmdir 的目录幽灵需要另一条分支，暂不支持。
    if matches!(kind, 2 | 7) {
        maybe_heal_bypass_deleted_name(&backend_path, uid, tgid, &package);
    }
    crate::daemon_monitor::emit_ebpf_observation(
        &package,
        &display_path,
        &backend_path,
        operation,
        mask,
        tgid,
        uid as i32,
        ret,
        ret_verified,
    );
    if kind == 4 {
        let target = to_display_path(&resolve_path(&raw_path2, tgid, dfd2));
        // rename 目标与源同判：目标未解析时同样直接丢弃（与主路径的未解析策略
        // 对齐，见上），已解析目标照常做范围检查。
        let target_unresolved = target.starts_with("<unresolved");
        if !target_unresolved && is_target_path(&target) {
            let target_backend = to_backend_path(&target);
            crate::daemon_monitor::emit_ebpf_observation(
                &package,
                &target,
                &target_backend,
                operation,
                mask,
                tgid,
                uid as i32,
                0,
                false,
            );
        }
    }
}

/// 相对路径用 `/proc/<tgid>/fd/<dfd>` 还原；失败保留原样（不让它凭空消失）。
fn resolve_path(raw: &str, tgid: u32, dfd: i32) -> String {
    if raw.starts_with('/') {
        return raw.to_string();
    }
    if dfd < 0 {
        // AT_FDCWD（内核侧 -100）的相对路径：用户态读 /proc/<tgid>/cwd 还原。
        // BPF 侧只对应用 uid（>=10000）放行这类事件，系统进程的相对访问不会进 ring。
        if dfd == -100
            && let Ok(cwd) = fs::read_link(format!("/proc/{tgid}/cwd"))
        {
            return normalize_join(&cwd.to_string_lossy(), raw);
        }
        return format!("<unresolved dfd={dfd}>{raw}");
    }
    fs::read_link(format!("/proc/{tgid}/fd/{dfd}")).map_or_else(
        |_| format!("<unresolved dfd={dfd}>{raw}"),
        |link| normalize_join(&link.to_string_lossy(), raw),
    )
}

fn normalize_join(base: &str, rel: &str) -> String {
    let mut parts: Vec<&str> = Vec::new();
    for part in base.split('/').chain(rel.split('/')) {
        match part {
            "" | "." => {}
            ".." => {
                parts.pop();
            }
            other => parts.push(other),
        }
    }
    format!("/{}", parts.join("/"))
}

/// `/data/media/<user>/...` → `/storage/emulated/<user>/...`：宿主代开事件拿到的是
/// 后端路径，展示层要与 inotify 侧记录一致（过滤规则按展示路径匹配）。
fn to_display_path(path: &str) -> String {
    if let Some(tail) = path.strip_prefix("/data/media/")
        && tail.contains('/')
    {
        return format!("/storage/emulated/{tail}");
    }
    // /mnt/user/<user>/emulated/<n>/... 与 /storage/emulated/<n>/... 是同一位置，
    // MediaProvider 写 pending 文件时两种形态都会出现，展示层统一成后者。
    // /mnt/runtime/<verb>/emulated/<n>/... 是某些系统进程看到的同一位置（MediaProvider/MTP
    // 常见）。不归一的话，同一次写入在不同进程视角下会显示成两个不同路径，过滤规则也匹配不上。
    if let Some(rest) = path
        .strip_prefix("/mnt/runtime/")
        .or_else(|| path.strip_prefix("/mnt/user/"))
        && let Some((_, rest)) = rest.split_once('/')
        && let Some(tail) = rest.strip_prefix("emulated/")
        && tail.contains('/')
    {
        return format!("/storage/emulated/{tail}");
    }
    path.to_string()
}

/// `/storage/emulated/<user>/...` → `/data/media/<user>/...`，与 inotify 后端的
/// backend 字段保持一致（诊断归档按这个口径比对）。
fn to_backend_path(path: &str) -> String {
    if let Some(tail) = path.strip_prefix("/storage/emulated/")
        && tail.contains('/')
    {
        return format!("/data/media/{tail}");
    }
    path.to_string()
}

/// 只收展示层归一后的用户可见存储路径。`to_display_path` 会把
/// `/data/media/<u>/...`、`/mnt/runtime/<verb>/emulated/<n>/...`、
/// `/mnt/user/<u>/emulated/<n>/...` 统一成 `/storage/emulated/<n>/...`；
/// 归一失败仍保留原前缀的都是挂载管理动作（vold 建挂载点、顶层目录 mkdir），
/// 不是用户存储里的文件操作，不应出现在监视记录里。
fn is_target_path(path: &str) -> bool {
    path.starts_with("/storage/")
}

/// 在途幽灵治愈并发上限：`rm -rf` 风暴下超限直接跳过——降级为不治愈
/// （等价修复前行为），不无限堆线程与视图子进程。
const GHOST_HEAL_INFLIGHT_CAP: u64 = 8;
static GHOST_HEAL_INFLIGHT: AtomicU64 = AtomicU64::new(0);

/// 在途计数的 RAII 释放器：任何提前返回都不会把名额粘住。
struct GhostHealInflight;
impl Drop for GhostHealInflight {
    fn drop(&mut self) {
        GHOST_HEAL_INFLIGHT.fetch_sub(1, Ordering::Relaxed);
    }
}

/// 判定一次 delete 事件是否为「绕过 MediaProvider 视图的直删」，是则异步治愈。
///
/// **默认停用**（`logs/.ebpf_ghost_heal` 标记存在才启用）。事件触发的治愈
/// 与任何并发批量删除存在结构性竞态——CI A16 场景 3 实证：脚本 `rm -rf`
/// 清理时，治愈线程在「目录已清空、未 rmdir」的窗口里重建占位文件，rm 以
/// `Directory not empty` 非零退出。这不是等待参数可调的时序问题：占位重建
/// 必然把名字塞回正在被遍历删除的目录，无法与逐项删除者互斥。根因级的
/// 安全形态是「在幽灵咬人时（MP 视图同名 create ENOENT）就地治愈」，需要
/// 在 MP 视图层挂钩，另立方案。
///
/// 启用后的过滤：MP 自己的删除（uid 命中媒体提供器）都经它自己的簿记受理，
/// 不产生幽灵；模块自身进程的直删（`-shm` 治愈兜底等）同样不该触发。空包名
/// （uid 不在 packages.list）按旁路处理：MP 的 uid 必然在名册里，误报的代价
/// 只是一次自然的空操作治愈。
fn maybe_heal_bypass_deleted_name(backend_path: &str, uid: u32, tgid: u32, package: &str) {
    if !std::path::Path::new(GHOST_HEAL_MARKER).exists() {
        return;
    }
    if !package.is_empty() && policy::is_media_provider_candidate(package) {
        return;
    }
    if tgid == std::process::id() {
        return;
    }
    let Some(rest) = backend_path.strip_prefix("/data/media/") else {
        return;
    };
    let Some((user, rel)) = rest.split_once('/') else {
        return;
    };
    let Ok(user_id) = user.parse::<i32>() else {
        return;
    };
    if rel.is_empty() {
        return;
    }
    // sqlite 边车由专用治愈负责：那边是「保名字」语义（补 0 字节常驻占位），
    // 与这里的「删名字」语义相反，两套治愈不能碰同一批名字。
    if rel.ends_with("-shm") || rel.ends_with("-wal") {
        return;
    }
    if GHOST_HEAL_INFLIGHT.load(Ordering::Relaxed) >= GHOST_HEAL_INFLIGHT_CAP {
        return;
    }
    let rel = rel.to_string();
    GHOST_HEAL_INFLIGHT.fetch_add(1, Ordering::Relaxed);
    // 治愈跑在独立线程：kprobe 在删除入口触发，后端文件可能尚未落幕，需要
    // 有界等待；视图 unlink 自带 1.5s 预算，不能占着 eBPF 消费线程。
    let spawn = std::thread::Builder::new()
        .name("srx-ghost-heal".to_string())
        .spawn(move || {
            let _inflight = GhostHealInflight;
            heal_bypass_deleted_name(user_id, &rel, uid);
        });
    if spawn.is_err() {
        GHOST_HEAL_INFLIGHT.fetch_sub(1, Ordering::Relaxed);
    }
}

/// 幽灵治愈：补 0 字节占位让 MP 的节点簿记重新有文件可指，再经 MP 视图 unlink
/// 让它在自己的簿记里显式失效该名称。直接对幽灵名做视图 unlink 会被 MP 以
/// ENOENT 拒绝（实证），占位是这条治愈路径成立的前提。
fn heal_bypass_deleted_name(user_id: i32, rel: &str, uid: u32) {
    let real_path = PathBuf::from(crate::platform::paths::data_media_user_root_for_current_ns(
        user_id,
    ))
    .join(rel);
    // kprobe 在删除入口触发：等在途 rm 落幕（有界 5×100ms），避免误判
    // 「删除失败的真实文件」为幽灵。
    for _ in 0..5 {
        if !real_path.exists() {
            break;
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    if real_path.exists() {
        // 等待预算内没落幕：这次事件不治愈（幽灵要等下一次同名删除才有机会），
        // 留一条 info 供 verbose 日志追查"删了却没治"的案例。
        log::info!(
            "fuse ghost heal skipped rel={} uid={} target still present",
            rel,
            uid
        );
        return;
    }
    let Ok(c_path) = CString::new(real_path.to_string_lossy().as_bytes()) else {
        return;
    };
    // EEXIST：恰好有人重建了真文件，幽灵没有形成，无需治愈。
    // SAFETY: c_path 以 NUL 结尾，open 与后续 unlink 调用期间保持有效。
    let fd = unsafe {
        libc::open(
            c_path.as_ptr(),
            libc::O_CREAT | libc::O_EXCL | libc::O_WRONLY | libc::O_CLOEXEC,
            0o600,
        )
    };
    if fd < 0 {
        // EEXIST 在上方注释解释过（正当情形，静默）；其它 errno 是环境异常
        //（权限/路径问题），幽灵没治好且不会再有同名删除事件，必须留下痕迹。
        let errno = std::io::Error::last_os_error();
        if errno.raw_os_error() != Some(libc::EEXIST) {
            log::info!(
                "fuse ghost heal skipped rel={} uid={} open failed errno={}",
                rel,
                uid,
                errno
            );
        }
        return;
    }
    // SAFETY: fd 是上方 open 得到的合法描述符，本函数独占，随后只关闭一次。
    unsafe { libc::close(fd) };
    let view = crate::fuse_redirect::media_view::unlink_relative_tolerant(user_id, rel);
    if view != crate::fuse_redirect::media_view::ViewUnlink::Removed {
        // 视图删除没受理（MP 停摆/并发让位/冷却中）：直删占位，回到治愈前的
        // 幽灵态——不留一个 MP 视角「存在但 root 属主」的假文件。
        // SAFETY: c_path 在调用期间保持有效。
        unsafe { libc::unlink(c_path.as_ptr()) };
    }
    log::info!(
        "fuse ghost heal after bypass delete rel={} uid={} view={}",
        rel,
        uid,
        view.as_str()
    );
}

/// `/data/system/packages.list` → uid 到包名。根因：eBPF 只给 uid，
/// 落盘记录需要包名做主键。
fn load_package_map() -> HashMap<u32, String> {
    let mut map: HashMap<u32, String> = HashMap::new();
    let mut shared: HashMap<u32, usize> = HashMap::new();
    let Ok(text) = fs::read_to_string("/data/system/packages.list") else {
        log::warn!("ebpf package map unavailable: cannot read packages.list");
        return map;
    };
    for line in text.lines() {
        let mut parts = line.split_whitespace();
        let Some(package) = parts.next() else {
            continue;
        };
        let Some(uid) = parts.next().and_then(|text| text.parse::<u32>().ok()) else {
            continue;
        };
        match map.get(&uid) {
            // 共享 uid（多包同 uid）不能按成员顺序挑一个：置空串，
            // 让 daemon_monitor 的反查链按路径归属裁决。
            Some(existing) if existing.is_empty() => {}
            Some(_) => {
                map.insert(uid, String::new());
                shared.insert(uid, 2);
            }
            None => {
                map.insert(uid, package.to_string());
            }
        }
        if let Some(count) = shared.get_mut(&uid) {
            *count += 1;
        }
    }
    map
}
