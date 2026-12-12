//! 自有私有目录恢复的**重试队列**（跨进程用标记文件承载）。
//!
//! 为什么需要：`Android/{data,media,obb}/<pkg>` 的系统视图恢复只能在应用命名空间里、
//! 且必须在 MediaProvider 的 FUSE 视图**可解析**之后执行。冷启动首轮挂载经常落在
//! MP 就绪窗口内（真机 2026-11-04 实测可达数分钟：那一刻挂载表里视图都在位，
//! root 逐级可达，但 MP 对未注册 pid 的 lookup 一律拒绝），此时恢复只能失败；而
//! reconcile 的周期轮只处理 `missing` 挂载，已挂好的应用不会再来一次——于是失败变成
//! **永久状态**，自有私有目录长期留在直连层（两层页缓存分裂 → SQLite `-shm` 跨不过去
//! → WAL 回滚空主库）。
//!
//! 这里把失败落成按 Android/{data,media,obb} 分类的标记文件，由 daemon 主循环按退避把该包重新排进增量 reconcile
//! （等同一次该包的配置变更 → 重新挂载 → 恢复幂等重试）。只有对应类别成功后才清除该类标记。
//!
//! **就绪度感知**是关键设计：恢复失败分两类，预算分开算——
//! - 视图未就绪（`root_dir=false`，root 连存储根都解析不到）：MP 窗口内的必然失败，
//!   不增加 `ready_failures`，只按轮次退避重试；
//! - 视图就绪后仍失败：真问题（数据面拒绝、锚点失效等），计入就绪失败计数；计数只用于
//!   拉长退避，不再删除标记或放弃恢复。
//!
//! 用文件而不是内存表，是因为恢复执行在 daemon **fork 出的挂载子进程**里，子进程的
//! 静态表不会回传父进程；磁盘是两侧唯一共享的载体。

use crate::platform::{module_paths, paths};
use std::io::Write as _;
use std::os::fd::AsRawFd;
use std::sync::atomic::{AtomicI32, Ordering};

static DAEMON_WAKE_EVENTFD: AtomicI32 = AtomicI32::new(-1);

/// 由 daemon 主循环注入唤醒 fd；挂载子进程 fork 后继承同一个 eventfd。
pub fn set_daemon_wake_eventfd(fd: i32) {
    DAEMON_WAKE_EVENTFD.store(fd, Ordering::Release);
}

fn wake_daemon() {
    let fd = DAEMON_WAKE_EVENTFD.load(Ordering::Acquire);
    if fd >= 0 {
        let value = 1u64;
        // SAFETY: fd 已校验为非负的 eventfd 写端，value 是栈上 u64，长度与写入请求一致；
        // 写失败（含 EAGAIN）只是漏一次唤醒，daemon 仍会按截止点醒来，故忽略返回值。
        unsafe {
            libc::write(
                fd,
                (&raw const value).cast::<libc::c_void>(),
                std::mem::size_of::<u64>(),
            );
        }
    }
}

/// 最近一次 bind(MS_BIND) 失败的真实 errno（0 = 无记录）。
///
/// 恢复失败的告警此前取的是 `last_create_directory_errno()`——create 早成功、bind
/// 失败时日志会打出误导性的 errno=0。bind 侧把真实值存这里，失败日志直接引用。
static LAST_BIND_ERRNO: std::sync::atomic::AtomicI32 = std::sync::atomic::AtomicI32::new(0);

/// bind 失败时记录真实 errno（planner 的 mount 失败分支调用）。
pub fn note_bind_errno(errno: libc::c_int) {
    LAST_BIND_ERRNO.store(errno, std::sync::atomic::Ordering::Relaxed);
}

/// 取最近一次 bind 失败的真实 errno。
pub fn last_bind_errno() -> libc::c_int {
    LAST_BIND_ERRNO.load(std::sync::atomic::Ordering::Relaxed)
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum PrivateRestoreKind {
    Data,
    Media,
    Obb,
}

impl PrivateRestoreKind {
    const fn bit(self) -> u8 {
        match self {
            Self::Data => 0b001,
            Self::Media => 0b010,
            Self::Obb => 0b100,
        }
    }

    pub fn from_relative(relative: &str) -> Option<Self> {
        let mut parts = relative.trim_start_matches('/').split('/');
        match (parts.next(), parts.next()) {
            (Some("Android"), Some("data")) => Some(Self::Data),
            (Some("Android"), Some("media")) => Some(Self::Media),
            (Some("Android"), Some("obb")) => Some(Self::Obb),
            _ => None,
        }
    }
}

const ALL_PRIVATE_RESTORE_KINDS: u8 = PrivateRestoreKind::Data.bit()
    | PrivateRestoreKind::Media.bit()
    | PrivateRestoreKind::Obb.bit();
/// 刷新标记与真实失败分开存储，避免 take_due_packages 增加轮数后无法清除。
const PENDING_REFRESH_REASON: u8 = 0x80;
const ALL_PENDING_BITS: u8 = ALL_PRIVATE_RESTORE_KINDS | PENDING_REFRESH_REASON;
const MARKER_VERSION: &str = "v2";

/// 当前包是否存在待恢复或待刷新标记。
///
/// daemon 的 current 短路只能依据挂载状态，不能替代这个待办集合；marker 存在时
/// 必须至少进入一次执行路径，让恢复成功、失败或 current 分类清除收口。
pub fn is_pending(package: &str) -> bool {
    marker_path(package).is_some_and(|path| std::path::Path::new(&path).is_file())
}

fn pending_dir() -> String {
    paths::join(module_paths::MODULE_DIR, "tmp/own_private_pending")
}

/// marker 事务的跨进程互斥。
///
/// marker 同时被 daemon、挂载 fork 子进程和宿主 FUSE 写入；只用 truncating
/// std::fs::write 会让读侧看到半写内容，也会让两个读改写事务互相覆盖。锁只覆盖
/// 小型文件 I/O，不覆盖真正的挂载动作。
struct PendingDirLock {
    _dir: std::fs::File,
}

impl PendingDirLock {
    fn acquire() -> Option<Self> {
        if std::fs::create_dir_all(pending_dir()).is_err() {
            return None;
        }
        let dir = std::fs::File::open(pending_dir()).ok()?;
        // SAFETY: dir 是当前进程持有的有效目录 fd；flock 只建立 advisory lock。
        if unsafe { libc::flock(dir.as_raw_fd(), libc::LOCK_EX) } != 0 {
            log::warn!(
                "own private pending directory lock failed err={}",
                std::io::Error::last_os_error()
            );
            return None;
        }
        Some(Self { _dir: dir })
    }
}

fn marker_text(rounds: u32, ready_failures: u32, pending: u8) -> String {
    format!("{MARKER_VERSION} {rounds} {ready_failures} {pending}")
}

fn corrupted_marker() -> (u32, u32, u8) {
    // 损坏/半写内容不能按零值清空：marker 存在本身就代表至少有一个目录失败或刷新
    // 待办，保守恢复全部类别位，等重挂流程逐类确认后清除。
    (0, 0, ALL_PENDING_BITS)
}

fn parse_marker(text: &str) -> (u32, u32, u8) {
    let mut fields = text.split_whitespace();
    let Some(first) = fields.next() else {
        return corrupted_marker();
    };
    if first == MARKER_VERSION {
        let Some(rounds) = fields.next().and_then(|value| value.parse::<u32>().ok()) else {
            return corrupted_marker();
        };
        let Some(ready) = fields.next().and_then(|value| value.parse::<u32>().ok()) else {
            return corrupted_marker();
        };
        let Some(pending) = fields.next().and_then(|value| value.parse::<u8>().ok()) else {
            return corrupted_marker();
        };
        if fields.next().is_some() {
            return corrupted_marker();
        }
        let pending = pending & ALL_PENDING_BITS;
        if pending == 0 {
            // 正常事务只会在至少一个待办位存在时写 v2；位全空说明文件被截断或
            // 篡改，不能把它当成“已经全部成功”。
            return corrupted_marker();
        }
        return (rounds, ready, pending);
    }

    let Some(rounds) = first.parse::<u32>().ok() else {
        return corrupted_marker();
    };
    let Some(ready) = fields.next().and_then(|value| value.parse::<u32>().ok()) else {
        return corrupted_marker();
    };
    if fields.next().is_some() {
        return corrupted_marker();
    }
    // 无版本旧格式只有计数：非零计数视为未知类别失败，保守保留重试。
    let pending = if rounds == 0 && ready == 0 {
        0
    } else {
        ALL_PRIVATE_RESTORE_KINDS
    };
    (rounds, ready, pending)
}

fn read_marker(path: &str) -> Option<(u32, u32, u8)> {
    let text = std::fs::read_to_string(path).ok()?;
    Some(parse_marker(&text))
}

fn read_marker_for_update(path: &str) -> (u32, u32, u8) {
    read_marker(path).unwrap_or_else(|| {
        if std::path::Path::new(path).is_file() {
            corrupted_marker()
        } else {
            (0, 0, 0)
        }
    })
}

fn marker_temp_path(path: &str) -> String {
    let (dir, name) = path.rsplit_once('/').unwrap_or(("", path));
    if dir.is_empty() {
        format!(".{name}.tmp")
    } else {
        format!("{dir}/.{name}.tmp")
    }
}

/// 原子发布 marker；调用方必须持有 PendingDirLock。
fn write_marker_atomic(path: &str, content: &str) -> std::io::Result<()> {
    let temp = marker_temp_path(path);
    let mut file = std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .open(&temp)?;
    file.write_all(content.as_bytes())?;
    file.flush()?;
    drop(file);
    std::fs::rename(&temp, path)?;
    Ok(())
}

fn remove_marker(path: &str) {
    let _ = std::fs::remove_file(path);
    let _ = std::fs::remove_file(marker_temp_path(path));
}

fn marker_path(package: &str) -> Option<String> {
    if package.is_empty() || package.contains('/') || package.contains("..") || package.len() > 160
    {
        return None;
    }
    Some(paths::join(&pending_dir(), package))
}

/// 返回距离最近待办到期的毫秒数；无 marker 时返回 None。
///
/// 只在 daemon 准备阻塞时扫描小型 marker 目录，不使用周期唤醒；marker 新建/刷新则由
/// note_failure 写 eventfd 立刻打断当前等待。此处使用 file mtime 的 elapsed 时长，
/// 调用方再换算为单调时钟 deadline，避免混用墙钟时间戳与 CLOCK_MONOTONIC。
pub fn next_due_delay_ms() -> Option<i64> {
    let entries = std::fs::read_dir(pending_dir()).ok()?;
    entries
        .flatten()
        .filter_map(|entry| {
            let name = entry.file_name();
            if name.to_string_lossy().starts_with('.') {
                return None;
            }
            let path = entry.path();
            let (rounds, _, _) = read_marker(&path.to_string_lossy())?;
            let age_ms = entry
                .metadata()
                .ok()
                .and_then(|metadata| metadata.modified().ok())
                .and_then(|modified| modified.elapsed().ok())
                .map_or(0, |elapsed| {
                    elapsed.as_millis().min(i64::MAX as u128) as i64
                });
            Some(backoff_ms(rounds).saturating_sub(age_ms).max(0))
        })
        .min()
}

/// 第 `rounds` 轮重试前的退避间隔：前三次 3 秒（覆盖热重载与短窗口），随后拉长到
/// 15 秒、60 秒、5 分钟，避免长窗口里高频重挂正在运行的应用。
fn backoff_ms(rounds: u32) -> i64 {
    match rounds {
        0..=3 => 3_000,
        4..=20 => 15_000,
        21..=100 => 60_000,
        _ => 300_000,
    }
}

/// 记一次失败：视图未就绪只推进轮次，视图就绪后的失败才计入就绪失败计数。
pub fn note_failure(package: &str, view_ready: bool, kind: PrivateRestoreKind) {
    let Some(path) = marker_path(package) else {
        return;
    };
    let Some(_lock) = PendingDirLock::acquire() else {
        return;
    };
    let (rounds, ready_failures, mut pending) = read_marker_for_update(&path);
    pending |= kind.bit();
    let rounds = rounds.saturating_add(1);
    let ready_failures = if view_ready {
        ready_failures.saturating_add(1)
    } else {
        ready_failures
    };
    match write_marker_atomic(&path, &marker_text(rounds, ready_failures, pending)) {
        Ok(()) => {
            wake_daemon();
            log::debug!(
                "own private restore retry scheduled pkg={} round={} ready_failures={} pending={} view_ready={}",
                package,
                rounds,
                ready_failures,
                pending,
                view_ready
            );
        }
        Err(error) => log::warn!(
            "own private restore retry schedule failed pkg={} err={}",
            package,
            error
        ),
    }
}

/// 记一次成功：只清除对应目录类别，其他目录仍失败时继续保留标记。
pub fn note_success(package: &str, kind: PrivateRestoreKind) {
    let Some(path) = marker_path(package) else {
        return;
    };
    if !std::path::Path::new(&path).is_file() {
        return;
    }
    let Some(_lock) = PendingDirLock::acquire() else {
        return;
    };
    let Some((rounds, ready_failures, pending)) = read_marker(&path) else {
        return;
    };
    let remaining = if kind == PrivateRestoreKind::Media {
        pending & !kind.bit() & !PENDING_REFRESH_REASON
    } else {
        // data/obb 成功不能提前消费 MediaProvider 换代刷新，media 类别仍需执行。
        pending & !kind.bit()
    };
    if remaining == 0 {
        remove_marker(&path);
    } else if let Err(error) =
        write_marker_atomic(&path, &marker_text(rounds, ready_failures, remaining))
    {
        log::warn!(
            "own private restore success marker update failed pkg={} err={}",
            package,
            error
        );
    }
}

/// 强制把一个包排进下一轮增量 reconcile，不增加失败计数。
///
/// MediaProvider 重启后，已成功的 `Android/media/<pkg>` 恢复 bind 仍指向上一代
/// FUSE 连接；mountinfo 的 root 字符串不变，现有幂等判据不会发现。这里由 daemon
/// 在检测到 MP 进程集合换代时对已配置应用调用一次，让挂载流程重新进入
/// restore_own_private_directories，由 dev 代际判据决定是否重绑。
pub fn note_refresh(package: &str) {
    let Some(path) = marker_path(package) else {
        return;
    };
    let Some(_lock) = PendingDirLock::acquire() else {
        return;
    };
    // 换代刷新是新的挂载事件：清掉轮数立即重试，但保留未完成类别和就绪失败计数。
    let (_, ready_failures, pending) = read_marker_for_update(&path);
    let pending = pending | PENDING_REFRESH_REASON;
    match write_marker_atomic(&path, &marker_text(0, ready_failures, pending)) {
        Ok(()) => {
            wake_daemon();
            log::debug!(
                "own private restore refresh scheduled pkg={} ready_failures={} pending={}",
                package,
                ready_failures,
                pending
            );
        }
        Err(error) => {
            log::warn!(
                "own private restore refresh schedule failed pkg={} err={}",
                package,
                error
            );
        }
    }
}

/// 确认某个包已不存在恢复待办，删除 marker 与可能残留的临时文件。
pub fn clear(package: &str) {
    let Some(path) = marker_path(package) else {
        return;
    };
    let temp = marker_temp_path(&path);
    if !std::path::Path::new(&path).is_file() && !std::path::Path::new(&temp).is_file() {
        return;
    }
    let Some(_lock) = PendingDirLock::acquire() else {
        return;
    };
    remove_marker(&path);
}

/// 取出本轮到期、需要重新挂载的包名。返回空表示无需额外 reconcile。
///
/// 每个到期项都会把轮数 +1 并刷新 mtime，因此 daemon 主循环即使用户配置没有任何
/// 变化，也会按 backoff_ms 的节奏把该包推进一轮挂载；两类计数只用于退避，不再
/// 到顶删除标记。
pub fn take_due_packages() -> Vec<String> {
    let Some(_lock) = PendingDirLock::acquire() else {
        return Vec::new();
    };
    let Ok(entries) = std::fs::read_dir(pending_dir()) else {
        return Vec::new();
    };
    let mut due = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name.starts_with('.') {
            continue;
        }
        let path = entry.path();
        let marker_text_path = path.to_string_lossy();
        let (rounds, ready_failures, pending) = read_marker_for_update(&marker_text_path);
        // mtime 缺失/读取失败时按 0 计龄，下一次退避截止点再试。
        let age_ms = entry
            .metadata()
            .ok()
            .and_then(|metadata| metadata.modified().ok())
            .and_then(|modified| modified.elapsed().ok())
            .map_or(0, |elapsed| {
                elapsed.as_millis().min(i64::MAX as u128) as i64
            });
        if age_ms < backoff_ms(rounds) {
            continue;
        }
        let next_rounds = rounds.saturating_add(1);
        if write_marker_atomic(
            &marker_text_path,
            &marker_text(next_rounds, ready_failures, pending),
        )
        .is_err()
        {
            continue;
        }
        log::info!(
            "own private restore retry pkg={} round={} ready_failures={} pending={}",
            name,
            next_rounds,
            ready_failures,
            pending
        );
        due.push(name);
    }
    due
}
