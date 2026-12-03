//! 分配器空闲页归还。
//!
//! scudo 的 primary 分配器释放小对象后不会立即把页交还内核，突发负载
//! （套件尾段的配置/挂载风暴、日常的媒体库扫描）产生的分配峰值会长期
//! 滞留在 RSS 里：真机实测 daemon 静息态从 10MB 涨至 62MB 不回落，宿主
//! fork 时又以 COW 形式在子进程 RSS 中放大观感。静息期显式 `M_PURGE`
//! 可把 primary 空闲页归还内核；`M_PURGE` 自 API 30 起由 bionic scudo
//! 实现（模块最低支持 API 31），其它分配器对该选项按 mallopt 规范安全
//! 忽略，因此可以无条件调用。
//!
//! 2026-12 真机实测补充：`M_PURGE` 在 scudo 里是**分步**归还（按 size class
//! 轮转、每轮只释放一部分），单次调用只退一小截。多线程进程尤其明显——宿主
//! 会话有 16 个 FUSE worker 线程，各自的 quarantine 累积后，从服务循环线程
//! 调一次 `M_PURGE` 只能拿回零头：`malloc_info` 显示活对象 27MB，RSS 仍为
//! 76MB。API 34 起 bionic 提供 `M_PURGE_ALL`（遍历全部类别与线程缓存，代价
//! 约为普通 purge 的两倍），静息期每 5 分钟一次完全可以承受，因此优先用它，
//! 旧版本回退 `M_PURGE`。

use std::sync::atomic::{AtomicI64, Ordering};

/// bionic `mallopt` 的 `M_PURGE` 选项值（见 NDK sysroot malloc.h）。
const M_PURGE: libc::c_int = -101;
/// bionic `mallopt` 的 `M_PURGE_ALL` 选项值：立即归还全部可释放内存（API 34+）。
const M_PURGE_ALL: libc::c_int = -104;
/// bionic `mallopt` 的 `M_DECAY_TIME` 选项值。0 表示整页一旦空闲就归还内核。
// quality-allow(lint-suppression): 仅 daemon 二进制调用，cdylib 目标看不到调用方。
#[allow(dead_code)]
const M_DECAY_TIME: libc::c_int = -100;

/// 静息期归还的节流间隔。突发期间的频繁归还只会换来反复缺页；把归还
/// 摊到 5 分钟级，让峰值滞留最多一个节流窗口即被回收。
pub const QUIESCENT_PURGE_INTERVAL_MS: i64 = 300_000;

// SAFETY: mallopt 是 bionic libc 导出的稳定入口，只调整分配器内部行为，
// 不接触调用方内存。
unsafe extern "C" {
    fn mallopt(cmd: libc::c_int, value: libc::c_int) -> libc::c_int;
}

/// 把分配器已释放但仍滞留的页归还内核。
///
/// 只应在静息期调用（批次排空、周期兜底轮），避免突发负载期间的反复
/// 缺页；返回值忽略——失败或选项不支持时等效无操作。
pub fn release_free_pages() {
    // SAFETY: M_PURGE_ALL / M_PURGE 仅触发分配器内部空闲页回收，无内存安全影响。
    // 两次调用都不依赖 mallopt 的返回值语义（不同版本对未知选项的返回约定不一致）：
    // API 34+ 先全量归还，随后的分步归还在此时已无可释放页，是空操作；
    // API 31–33 不认识 M_PURGE_ALL，由第二步完成实际归还。
    // SAFETY: 调用方已保证指针与长度有效。
    let _ = unsafe { mallopt(M_PURGE_ALL, 0) };
    let _ = unsafe { mallopt(M_PURGE, 0) };
}

/// 让分配器在整页空闲时立即归还内核，而不是等设备默认的延迟衰减窗口。
///
/// 模块是常驻后台进程，用户对它的内存占用敏感度远高于微秒级分配延迟；默认的
/// 延迟归还（`M_DECAY_TIME=1`）会把静息 RSS 长期钉在历史峰值上。设为 0 后
/// scudo 在页内对象全部释放时当轮就 `madvise`，RSS 基本跟随活对象。
///
/// 必须在 fork 出宿主会话**之前**调用：宿主子进程继承同一份分配器配置，
/// 无需在子进程里重复设置（`exec` 出的看门狗不承担数据面分配，也不需要）。
// quality-allow(lint-suppression): 仅 daemon 二进制在 fork 宿主前调用，cdylib 目标不可见。
#[allow(dead_code)]
pub fn prefer_immediate_release() {
    // SAFETY: 仅调整分配器内部回收策略，不接触调用方内存。
    let _ = unsafe { mallopt(M_DECAY_TIME, 0) };
}

/// 按 [`QUIESCENT_PURGE_INTERVAL_MS`] 节流执行 [`release_free_pages`]。
///
/// 各常驻进程（daemon 主循环、共享宿主服务循环）在自己的空闲心跳里调用，
/// 单一进程内节流由本函数保证。
// quality-allow(lint-suppression): 调用方是 daemon.rs 的周期兜底入口，该文件仅由
// bin 目标编译，lib 目标不可见。
#[allow(dead_code)]
pub fn quiescent_purge_throttled() {
    static LAST_PURGE_MS: AtomicI64 = AtomicI64::new(0);
    let now_ms = crate::platform::paths::monotonic_ms();
    if now_ms.saturating_sub(LAST_PURGE_MS.load(Ordering::Relaxed)) < QUIESCENT_PURGE_INTERVAL_MS {
        return;
    }
    LAST_PURGE_MS.store(now_ms, Ordering::Relaxed);
    release_free_pages();
}
