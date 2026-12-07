//! 应用崩溃环形副本：在 daemon 进程内读取 crash 日志缓冲并落盘。
//!
//! 历史形态：这段能力原先由独立子进程 `logcat -b crash` 承担（`service.d` 的
//! `start_app_error_ring_collector`）。crash 缓冲只在真崩溃时才有内容，常驻成本
//! 接近零，但**一个独立进程的 RSS 会全部计入模块**——真机实测
//! `srx-apperror-collector` 常驻 4108KB（PSS 仅 140KB，其余是与系统共享的页）。
//!
//! 这里改为进程内 liblog 读取：文件路径、过滤器、threadtime 格式与轮转参数
//! （`-r 4096 -n 5`）与原子进程逐项对齐，管理器与诊断归档读到的仍是同一份
//! `app-errors.log`，模块少一个常驻进程。
//!
//! 为什么不受 verbose 门控：应用崩溃栈只在崩溃瞬间存在，打开详细日志之后再
//! 去导已经拿不到；而订阅 crash 缓冲的稳态开销实测为 0.000% CPU、0 字节落盘
//! （见 `debug_collectors.sh` 的实测记录）。因此它按「崩溃取证」而非「调试日志」
//! 定位，保持常驻语义。

use std::ffi::{c_char, c_int, c_uint, c_void};
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;
use std::time::Duration;

use crate::platform::module_paths;

/// `LOG_ID_CRASH`（见 NDK `android/log.h`）。
const LOG_ID_CRASH: c_int = 4;
/// `logcat -r 4096`：单个文件上限 4 MiB。
const RING_MAX_BYTES: u64 = 4 * 1024 * 1024;
/// `logcat -n 5`：当前文件 + 4 个备份。
const RING_BACKUPS: usize = 4;
/// 单次读取缓冲。logd 单条上限约 4 KiB，栈溢出条目会更大，64 KiB 足够。
const READ_BUF_BYTES: usize = 64 * 1024;
/// 读取失败后的重连间隔（崩溃取证不是实时业务，退避几秒不影响可用性）。
const RECONNECT_DELAY: Duration = Duration::from_secs(5);
/// 失败日志节流。
const FAILURE_LOG_INTERVAL_MS: i64 = 300_000;

/// liblog 的 `logger_entry` 头（v0–v4 布局一致，`hdr_size` 自描述）。
#[repr(C)]
struct LoggerEntry {
    len: u16,
    hdr_size: u16,
    pid: i32,
    tid: i32,
    sec: i32,
    nsec: i32,
    lid: u32,
    uid: u32,
}

type LoggerListOpen = unsafe extern "C" fn(c_int, c_int, c_uint, c_int) -> *mut c_void;
type LoggerListRead = unsafe extern "C" fn(*mut c_void, *mut c_void, c_int) -> c_int;
type LoggerListFree = unsafe extern "C" fn(*mut c_void);

struct LogApi {
    open: LoggerListOpen,
    read: LoggerListRead,
    free: LoggerListFree,
}

/// 运行时解析 liblog 的日志读取接口。
///
/// 这几个接口是 logcat 的底层实现，NDK 头文件已不再声明，但 liblog 仍导出；
/// 用 `dlsym` 而不是直接链接，避免个别版本缺符号时整个二进制装载失败。
fn resolve_api() -> Option<LogApi> {
    // SAFETY: dlsym 只查符号，不接触调用方内存；返回指针在下面逐个判空。
    unsafe {
        let open = libc::dlsym(
            libc::RTLD_DEFAULT,
            c"android_logger_list_open".as_ptr().cast::<c_char>(),
        );
        let read = libc::dlsym(
            libc::RTLD_DEFAULT,
            c"android_logger_list_read".as_ptr().cast::<c_char>(),
        );
        let free = libc::dlsym(
            libc::RTLD_DEFAULT,
            c"android_logger_list_free".as_ptr().cast::<c_char>(),
        );
        if open.is_null() || read.is_null() || free.is_null() {
            return None;
        }
        Some(LogApi {
            open: std::mem::transmute::<*mut c_void, LoggerListOpen>(open),
            read: std::mem::transmute::<*mut c_void, LoggerListRead>(read),
            free: std::mem::transmute::<*mut c_void, LoggerListFree>(free),
        })
    }
}

/// 进程内接管标记：`service.d` 见到它就跳过启动外部 `logcat` 采集器。
pub const INPROC_MARKER: &str = "/data/adb/modules/storage.redirect.x/logs/.app_error_ring_inproc";

/// 启动崩溃环形采集。
///
/// 返回是否成功接管。无法解析 liblog 接口时返回 false 并留下告警，调用方据此
/// 决定是否保留旧的外部采集器。
pub fn start() -> bool {
    let Some(api) = resolve_api() else {
        log::warn!("app error ring: liblog reader unavailable, crash ring disabled");
        let _ = fs::remove_file(INPROC_MARKER);
        return false;
    };
    // 先落标记再清理：标记是 service.d 侧“不要再起子进程”的唯一依据，
    // 晚于清理写入会在开机窗口里被并发 sync 抢在前面，拉起多个 logcat。
    let _ = fs::write(INPROC_MARKER, b"1\n");
    stop_legacy_collector();
    stop_stray_collectors();
    // 开机/重启时 service.d 的采集器同步往往比本函数更早跑完（标记是这里才写的），
    // 那一批 logcat 会在清扫之后才出现。补一次一次性延迟清扫，而不是周期轮询。
    let _ = std::thread::Builder::new()
        .name("srx-collector-sweep".to_string())
        .spawn(|| {
            std::thread::sleep(Duration::from_secs(20));
            stop_stray_collectors();
        });
    let spawned = std::thread::Builder::new()
        .name("srx-crash-ring".to_string())
        .spawn(move || run(api));
    match spawned {
        Ok(_) => {
            log::info!("app error ring started in-process log={}", ring_path());
            true
        }
        Err(error) => {
            let _ = fs::remove_file(INPROC_MARKER);
            log::warn!("app error ring thread start failed error={}", error);
            false
        }
    }
}

fn ring_path() -> String {
    format!("{}/app-errors.log", module_paths::LOG_DIR)
}

fn backup_path(path: &str, index: usize) -> String {
    format!("{path}.{index}")
}

/// 停掉旧版独立采集器（升级路径）。
///
/// 只在 pid 文件的 comm 确实是 `logcat` 时才动手，避免 pid 复用误杀。
fn stop_legacy_collector() {
    let pid_file = format!("{}/.app_error_ring.pid", module_paths::LOG_DIR);
    let Ok(text) = fs::read_to_string(&pid_file) else {
        return;
    };
    let Ok(pid) = text.trim().parse::<i32>() else {
        let _ = fs::remove_file(&pid_file);
        return;
    };
    let comm = fs::read_to_string(format!("/proc/{pid}/comm")).unwrap_or_default();
    if comm.trim() == "logcat" {
        // SAFETY: kill 只向指定 pid 发送信号；pid 已核对过 comm。
        unsafe {
            libc::kill(pid, libc::SIGTERM);
        }
        log::info!("app error ring: legacy collector stopped pid={pid}");
    }
    let _ = fs::remove_file(&pid_file);
}

/// 清掉所有以 crash ring 为目标文件的 `logcat` 进程。
///
/// 只按 pid 文件清理不够：脚本侧判定“不在跑”会再起一个，而每次清理都换 pid，
/// 开机并发窗口里就会积累出多个采集器（真机实测 6 个）。这里按 cmdline 兜底。
fn stop_stray_collectors() {
    let Ok(entries) = fs::read_dir("/proc") else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(pid) = i32::from_ascii_bytes(name.as_encoded_bytes()).ok() else {
            continue;
        };
        let Ok(comm) = fs::read_to_string(format!("/proc/{pid}/comm")) else {
            continue;
        };
        if comm.trim() != "logcat" {
            continue;
        }
        let Ok(cmdline) = fs::read(format!("/proc/{pid}/cmdline")) else {
            continue;
        };
        let cmdline = String::from_utf8_lossy(&cmdline);
        if !cmdline.contains("app-errors.log") {
            continue;
        }
        // SAFETY: pid 已核对为 logcat 且命令行指向我们的 ring 文件。
        unsafe {
            libc::kill(pid, libc::SIGTERM);
        }
        log::info!("app error ring: stray collector terminated pid={pid}");
    }
}

fn run(api: LogApi) {
    let mut writer = RingWriter::new(ring_path());
    let mut last_failure_log_ms = 0i64;
    loop {
        // tail=1 对齐 `logcat -T 1`：接管时只回放最后一条，随后持续跟随。
        // SAFETY: 函数指针由 liblog 解析后持有，参数按原型传入。
        let list = unsafe { (api.open)(LOG_ID_CRASH, 0, 1, 0) };
        if list.is_null() {
            log_failure_throttled(&mut last_failure_log_ms, "open");
            std::thread::sleep(RECONNECT_DELAY);
            continue;
        }
        let mut buf = vec![0u8; READ_BUF_BYTES];
        loop {
            let read =
                // SAFETY: list 是成功打开的日志句柄，缓冲区及其字节容量在 read 返回前有效。
                unsafe { (api.read)(list, buf.as_mut_ptr().cast::<c_void>(), buf.len() as c_int) };
            if read <= 0 {
                break;
            }
            if let Some(line) = format_entry(&buf[..read as usize]) {
                writer.append(&line);
            }
        }
        // SAFETY: 调用方已保证指针与长度有效。
        unsafe { (api.free)(list) };
        std::thread::sleep(RECONNECT_DELAY);
    }
}

fn log_failure_throttled(last: &mut i64, stage: &str) {
    let now = crate::platform::paths::monotonic_ms();
    if now.saturating_sub(*last) >= FAILURE_LOG_INTERVAL_MS {
        *last = now;
        log::warn!("app error ring: logd reader {stage} failed, retrying");
    }
}

/// 解析一条 logger 条目并按 logcat 的 threadtime 格式渲染。
///
/// 过滤器与 `AndroidRuntime:E libc:F DEBUG:F *:S` 等价：只保留这三类 Fatal/Crash
/// 信号，其余一律丢弃（包括其它 tag 的 E 级噪声）。
fn format_entry(raw: &[u8]) -> Option<String> {
    let header = raw.get(..std::mem::size_of::<LoggerEntry>())?;
    // SAFETY: header 已截到一个 LoggerEntry 的长度；字段是整数，读取不要求输入地址对齐。
    let entry = unsafe { std::ptr::read_unaligned(header.as_ptr().cast::<LoggerEntry>()) };
    let hdr = entry.hdr_size as usize;
    let len = entry.len as usize;
    let payload = raw.get(hdr..hdr.checked_add(len)?)?;
    if payload.is_empty() {
        return None;
    }
    let priority = i32::from(payload[0]);
    let rest = &payload[1..];
    let (tag, message) = rest.split_once(|byte| *byte == 0)?;
    let tag = std::str::from_utf8(tag).ok()?;
    if !accepted(tag, priority) {
        return None;
    }
    let message = String::from_utf8_lossy(message);
    // logd 的 payload 自带行尾换行；再补一个会让每条记录之间多出空行。旧 logcat 的
    // ring 是每行一条，诊断归档按行读，空行会被当成独立记录。
    let message = message.trim_end_matches(['\0', '\n']);
    Some(format_threadtime(&entry, priority, tag, message))
}

/// 与 `AndroidRuntime:E libc:F DEBUG:F *:S` 等价的过滤。
fn accepted(tag: &str, priority: i32) -> bool {
    const ERROR: i32 = 6;
    const FATAL: i32 = 7;
    match tag {
        "AndroidRuntime" => priority >= ERROR,
        "libc" | "DEBUG" => priority >= FATAL,
        _ => false,
    }
}

fn priority_char(priority: i32) -> char {
    match priority {
        0 => 'S',
        1 => '?',
        2 => 'V',
        3 => 'D',
        4 => 'I',
        5 => 'W',
        6 => 'E',
        7 => 'F',
        _ => '?',
    }
}

fn format_threadtime(entry: &LoggerEntry, priority: i32, tag: &str, message: &str) -> String {
    // SAFETY: 目标为 POD（C 结构/数组），全零是合法初值。
    let mut tm: libc::tm = unsafe { std::mem::zeroed() };
    let secs = libc::time_t::from(entry.sec);
    // SAFETY: 输入 time_t 与输出 tm 是两个独立的栈变量，均存活至 localtime_r 返回。
    let converted = unsafe { libc::localtime_r(&raw const secs, &raw mut tm) };
    let millis = entry.nsec / 1_000_000;
    if converted.is_null() {
        return format!(
            "-- -- {:02}:{:02}.{:03} {:>5} {:>5} {} {}: {}\n",
            0,
            0,
            millis,
            entry.pid,
            entry.tid,
            priority_char(priority),
            tag,
            message
        );
    }
    format!(
        "{:02}-{:02} {:02}:{:02}:{:02}.{:03} {:>5} {:>5} {} {}: {}\n",
        tm.tm_mon + 1,
        tm.tm_mday,
        tm.tm_hour,
        tm.tm_min,
        tm.tm_sec,
        millis,
        entry.pid,
        entry.tid,
        priority_char(priority),
        tag,
        message
    )
}

/// 与 `logcat -f <path> -r 4096 -n 5` 等价的环形写入。
struct RingWriter {
    path: String,
    file: Option<File>,
    bytes: u64,
}

impl RingWriter {
    fn new(path: String) -> Self {
        let bytes = fs::metadata(&path).map_or(0, |meta| meta.len());
        Self {
            path,
            file: None,
            bytes,
        }
    }

    fn append(&mut self, text: &str) {
        if self.file.is_none() && !self.open() {
            return;
        }
        let Some(file) = self.file.as_mut() else {
            return;
        };
        if file.write_all(text.as_bytes()).is_err() || file.flush().is_err() {
            self.file = None;
            return;
        }
        self.bytes = self.bytes.saturating_add(text.len() as u64);
        if self.bytes >= RING_MAX_BYTES {
            self.rotate();
        }
    }

    fn open(&mut self) -> bool {
        match OpenOptions::new()
            .create(true)
            .append(true)
            .mode(0o644)
            .open(&self.path)
        {
            Ok(file) => {
                self.bytes = file.metadata().map_or(0, |meta| meta.len());
                self.file = Some(file);
                true
            }
            Err(error) => {
                log::warn!(
                    "app error ring open failed path={} error={}",
                    self.path,
                    error
                );
                false
            }
        }
    }

    fn rotate(&mut self) {
        self.file = None;
        let oldest = backup_path(&self.path, RING_BACKUPS);
        let _ = fs::remove_file(&oldest);
        for index in (2..=RING_BACKUPS).rev() {
            let source = backup_path(&self.path, index - 1);
            if fs::metadata(&source).is_ok() {
                let _ = fs::rename(&source, backup_path(&self.path, index));
            }
        }
        let _ = fs::rename(&self.path, backup_path(&self.path, 1));
        self.bytes = 0;
        self.open();
    }
}
