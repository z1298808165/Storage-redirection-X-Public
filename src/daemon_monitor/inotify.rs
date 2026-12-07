use libc::{
    IN_ATTRIB, IN_CLOSE_WRITE, IN_CREATE, IN_DELETE, IN_DELETE_SELF, IN_IGNORED, IN_ISDIR,
    IN_MODIFY, IN_MOVE_SELF, IN_MOVED_FROM, IN_MOVED_TO, IN_Q_OVERFLOW, c_void, inotify_add_watch,
    inotify_init1, read,
};
use std::ffi::CString;

/// inotify 读取缓冲区。`inotify_event` 需要至少 4 字节对齐（wd/mask/cookie/len 均为 i32/u32），
/// 内核保证每个事件总长度是 sizeof(int) 的倍数，故缓冲区起始 4 字节对齐后首个及后续事件均满足对齐要求。
#[repr(align(4))]
pub(super) struct InotifyBuf<const N: usize>(pub(super) [u8; N]);

impl<const N: usize> InotifyBuf<N> {
    pub(super) const fn new() -> Self {
        Self([0u8; N])
    }
}

const EVENT_MASK: u32 = IN_CREATE
    | IN_MODIFY
    | IN_CLOSE_WRITE
    | IN_MOVED_TO
    | IN_MOVED_FROM
    | IN_DELETE
    | IN_ATTRIB
    | IN_DELETE_SELF
    | IN_MOVE_SELF;

pub(super) fn init_nonblocking() -> i32 {
    unsafe { inotify_init1(libc::IN_NONBLOCK | libc::IN_CLOEXEC) }
}

pub(super) fn close_fd(fd: i32) {
    unsafe {
        libc::close(fd);
    }
}

pub(super) fn read_into(fd: i32, buffer: &mut [u8]) -> isize {
    // SAFETY: buffer 的独占切片提供可写指针，read 的上限等于该切片的字节数。
    unsafe { read(fd, buffer.as_mut_ptr().cast::<c_void>(), buffer.len()) }
}

/// `inotify_add_watch` 失败原因。
///
/// 必须区分这几类：内核 watch 配额耗尽（`max_user_watches`，与模块内部的
/// `MAX_WATCHES` 无关）需要标记容量受限并告警；目录不存在属于正常竞态，交由
/// missing 重试处理；其余 errno 需要限频告警而不是静默跳过。
pub(super) enum AddWatchError {
    /// 内核 watch 配额耗尽或内存不足。
    Capacity(i32),
    /// 目标目录不存在或已被删除。
    Missing,
    /// 路径含 NUL 等无法构造 C 字符串的情况。
    InvalidPath,
    /// 其它 errno。
    Other(i32),
}

pub(super) fn add_watch(fd: i32, path: &str) -> Result<i32, AddWatchError> {
    let Some(c_path) = cstring_path(path) else {
        return Err(AddWatchError::InvalidPath);
    };
    let wd = unsafe { inotify_add_watch(fd, c_path.as_ptr(), EVENT_MASK) };
    if wd >= 0 {
        return Ok(wd);
    }
    let errno = crate::platform::errno::last();
    Err(match errno {
        libc::ENOSPC | libc::ENOMEM => AddWatchError::Capacity(errno),
        libc::ENOENT => AddWatchError::Missing,
        other => AddWatchError::Other(other),
    })
}

/// 逐个解析一次 read 返回的事件，集中维护长度和对齐边界检查。
pub(super) use crate::platform::inotify::for_each_event;

pub(super) fn event_name(event: &crate::platform::inotify::Event<'_>) -> String {
    if event.name.is_empty() {
        return String::new();
    }
    let name_bytes = event.name;
    let end = name_bytes
        .iter()
        .position(|byte| *byte == 0)
        .unwrap_or(name_bytes.len());
    if end == 0 {
        return String::new();
    }
    String::from_utf8_lossy(&name_bytes[..end]).to_string()
}

pub(super) fn is_safe_event_name(name: &str) -> bool {
    !name.is_empty() && name != "." && name != ".." && !name.contains('/')
}

pub(super) fn is_queue_overflow(mask: u32) -> bool {
    (mask & IN_Q_OVERFLOW) != 0
}

pub(super) fn is_watch_ignored(mask: u32) -> bool {
    (mask & IN_IGNORED) != 0
}

pub(super) fn is_self_removed(mask: u32) -> bool {
    (mask & (IN_DELETE_SELF | IN_MOVE_SELF)) != 0
}

pub(super) fn is_relevant_event(mask: u32) -> bool {
    (mask
        & (IN_CREATE
            | IN_MODIFY
            | IN_CLOSE_WRITE
            | IN_MOVED_TO
            | IN_MOVED_FROM
            | IN_DELETE
            | IN_ATTRIB))
        != 0
}

/// 内容写入本身不改变 owner/group/mode；创建、移入、关闭写入与属性变化仍做修复。
/// 保留其它相关事件的历史修复行为，只去掉纯 IN_MODIFY 的重复元数据检查。
pub(super) fn is_owner_repair_event(mask: u32) -> bool {
    is_relevant_event(mask & !IN_MODIFY)
}

pub(super) fn is_dir(mask: u32) -> bool {
    (mask & IN_ISDIR) != 0
}

pub(super) fn is_created_or_moved_to(mask: u32) -> bool {
    (mask & (IN_CREATE | IN_MOVED_TO)) != 0
}

pub(super) fn is_modify(mask: u32) -> bool {
    (mask & IN_MODIFY) != 0
}

pub(super) fn cstring_path(path: &str) -> Option<CString> {
    if path.is_empty() || path.contains('\0') {
        return None;
    }
    CString::new(path).ok()
}

pub(super) use crate::platform::errno::last as last_errno;
pub(super) use crate::platform::errno::text as errno_text;
