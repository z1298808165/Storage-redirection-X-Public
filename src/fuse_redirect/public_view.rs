//! 公共文件的数据、缓存与 fd 级元数据操作必须落在同一系统 MediaProvider FUSE
//! 视图：写入从打开起由系统 FUSE 维护页缓存，读取与 fd 级属性操作也走同一 inode，
//! 否则 writeback 缓存会与后端直读/直改分叉。这里不缓存挂载，不接收未裁决的应用路径。
use super::{BackendPath, RedirectPolicy};
use crate::platform::errno::last as last_errno;
use std::fs::{self, File, Metadata, OpenOptions};
use std::io;
use std::os::fd::AsRawFd;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::sync::{Condvar, Mutex, OnceLock};
use std::time::Duration;

static HOST_DEVICE: OnceLock<String> = OnceLock::new();

pub(super) fn register_host_device(device: &str) {
    // 每代宿主一个进程。用挂载登记值，不能从回调内 stat 宿主挂载点。
    HOST_DEVICE.get_or_init(|| device.to_owned());
}

// 宿主有 16 个工作线程。只对准入等待设置上限，留出处理其它路径的容量。
// 请求一旦交给系统，信号不保证能撤回，必须等真实返回值，禁止超时重放。
static ACTIVE: Mutex<usize> = Mutex::new(0);
static AVAILABLE: Condvar = Condvar::new();
const MAX_ACTIVE: usize = 8;

pub(super) struct Permit;
impl Permit {
    pub(super) fn acquire() -> io::Result<Self> {
        let active = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
        let (mut active, _) = AVAILABLE
            .wait_timeout_while(active, Duration::from_millis(500), |n| *n >= MAX_ACTIVE)
            .unwrap_or_else(|e| e.into_inner());
        if *active >= MAX_ACTIVE {
            return Err(io::Error::from_raw_os_error(libc::EBUSY));
        }
        *active += 1;
        Ok(Self)
    }
}
impl Drop for Permit {
    fn drop(&mut self) {
        *ACTIVE.lock().unwrap_or_else(|e| e.into_inner()) -= 1;
        AVAILABLE.notify_one();
    }
}

fn pin(path: &Path, flags: i32) -> io::Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_PATH | libc::O_NOFOLLOW | flags)
        .open(path)
}

fn stale() -> io::Error {
    io::Error::from_raw_os_error(libc::ESTALE)
}

struct View {
    _permit: Permit,
    root: File,
    device: u64,
}

impl View {
    fn current(policy: &RedirectPolicy) -> io::Result<Self> {
        let permit = Permit::acquire()?;
        let host = HOST_DEVICE.get().ok_or_else(stale)?;
        let user = policy.user_id;
        let mount = pin(
            Path::new(&format!("/proc/1/root/mnt/user/{user}/emulated")),
            libc::O_DIRECTORY,
        )?;
        let device = mount.metadata()?.dev();
        if libc::major(device) != 0 || format!("0:{}", libc::minor(device)) == *host {
            return Err(stale());
        }
        let root = pin(
            Path::new(&format!("/proc/self/fd/{}/{user}", mount.as_raw_fd())),
            libc::O_DIRECTORY,
        )?;
        let meta = root.metadata()?;
        if meta.dev() != device || meta.ino() != fs::metadata(&policy.real_root)?.ino() {
            return Err(stale());
        }
        Ok(Self {
            _permit: permit,
            root,
            device,
        })
    }

    fn path(&self, backend: &BackendPath) -> PathBuf {
        PathBuf::from(format!("/proc/self/fd/{}", self.root.as_raw_fd())).join(&backend.rel)
    }

    fn check_visible(&self, visible: &Metadata) -> io::Result<()> {
        if visible.dev() != self.device {
            return Err(stale());
        }
        Ok(())
    }

    fn check_visible_file(&self, visible: &Metadata) -> io::Result<()> {
        self.check_visible(visible)?;
        if !visible.is_file() {
            return Err(stale());
        }
        Ok(())
    }

    fn check_entry(&self, visible: &Metadata, actual: &Metadata) -> io::Result<()> {
        self.check_visible(visible)?;
        if visible.ino() != actual.ino() {
            return Err(stale());
        }
        Ok(())
    }

    fn check_file(&self, visible: &Metadata, actual: &Metadata) -> io::Result<()> {
        self.check_entry(visible, actual)?;
        if !visible.is_file() {
            return Err(stale());
        }
        Ok(())
    }
}

/// 只在系统视图创建，避免底层先留下空文件。已有目标先固定身份，不能在验证前截断。
pub(super) fn open(
    policy: &RedirectPolicy,
    backend: &BackendPath,
    flags: i32,
    mode: u32,
) -> io::Result<File> {
    let view = View::current(policy)?;
    let path = view.path(backend);
    let access = flags & libc::O_ACCMODE;
    let status = flags & (libc::O_SYNC | libc::O_DSYNC | libc::O_NONBLOCK);
    let mut options = OpenOptions::new();
    options
        .read(access == libc::O_RDONLY || access == libc::O_RDWR)
        .write(access == libc::O_WRONLY || access == libc::O_RDWR)
        // 外层 FUSE 按显式 offset 使用 pwrite；把 O_APPEND 传给这里会让系统视图
        // 与后端的偏移语义分叉，因此沿用原实现不携带它。
        .custom_flags(libc::O_NOFOLLOW | status);

    if flags & libc::O_CREAT != 0 {
        let mut create_options = options.clone();
        match create_options.create_new(true).mode(mode).open(&path) {
            Ok(file) => {
                // 经系统 MediaProvider FUSE 创建：属主由它按原生公共存储语义落下
                // （MP uid:media_rw），模块不得在系统视图上再做 chown 覆写原生属主。
                let metadata = match file.metadata() {
                    Ok(metadata) => metadata,
                    Err(error) => {
                        drop(file);
                        let _ = fs::remove_file(&path);
                        return Err(error);
                    }
                };
                if metadata.dev() != view.device || !metadata.is_file() {
                    drop(file);
                    let _ = fs::remove_file(&path);
                    return Err(stale());
                }
                return if flags & libc::O_TRUNC != 0 {
                    file.set_len(0).map(|()| file)
                } else {
                    Ok(file)
                };
            }
            Err(error)
                if error.kind() == io::ErrorKind::AlreadyExists && flags & libc::O_EXCL == 0 => {}
            Err(error) => return Err(error),
        }
    }

    let before = match pin(&backend.path, 0) {
        Ok(source) => Some(source.metadata()?),
        Err(error) if error.raw_os_error() == Some(libc::ENOENT) => None,
        Err(error) => return Err(error),
    };
    let visible = options.open(&path)?;
    let visible_metadata = visible.metadata()?;
    match before.as_ref() {
        Some(before) => {
            if !before.is_file() {
                return Err(stale());
            }
            view.check_file(&visible_metadata, before)?;
        }
        None => view.check_visible_file(&visible_metadata)?,
    }
    if flags & libc::O_TRUNC != 0 {
        // 只在已核验的系统视图文件句柄上截断，禁止回到底层路径重试；这样不会把
        // 截断请求再投递给另一代文件或同名替代文件。
        visible.set_len(0)?;
    }
    Ok(visible)
}

pub(super) fn rename(
    policy: &RedirectPolicy,
    old: &BackendPath,
    new: &BackendPath,
    noreplace: bool,
) -> io::Result<()> {
    let view = View::current(policy)?;
    let from = view.path(old);
    let to = view.path(new);
    let before = fs::symlink_metadata(&from)?;
    view.check_visible(&before)?;
    if !before.is_file() && !before.is_dir() {
        return Err(stale());
    }
    // 公共文件可能刚由系统视图创建，底层 backend 尚未出现；出现时只用 inode
    // 交叉校验，不比较 dev（系统 FUSE 与 f2fs 本来就是不同设备号）。
    if let Ok(backend_meta) = fs::symlink_metadata(&old.path)
        && backend_meta.ino() != before.ino()
    {
        return Err(stale());
    }
    let same = |m: &Metadata| m.dev() == view.device && m.ino() == before.ino();
    let result = if noreplace {
        // 系统视图也必须执行 RENAME_NOREPLACE；先检查目标再提交仍不够，
        // 目标可能在两个 syscall 之间被创建。
        let to_c = std::ffi::CString::new(to.as_os_str().as_bytes())
            .map_err(|_| io::Error::from_raw_os_error(libc::EINVAL))?;
        let from_c = std::ffi::CString::new(from.as_os_str().as_bytes())
            .map_err(|_| io::Error::from_raw_os_error(libc::EINVAL))?;
        // SAFETY: from_c 与 to_c 均为有效的 NUL 结尾路径并在 syscall 期间保持存活，
        // 其余参数为目录描述符与整型标志。
        let rc = unsafe {
            libc::syscall(
                libc::SYS_renameat2,
                libc::AT_FDCWD,
                from_c.as_ptr(),
                libc::AT_FDCWD,
                to_c.as_ptr(),
                libc::RENAME_NOREPLACE,
            )
        };
        if rc == 0 {
            Ok(())
        } else {
            Err(io::Error::from_raw_os_error(last_errno()))
        }
    } else {
        fs::rename(from, &to)
    };
    match &result {
        Err(e)
            if !matches!(
                e.raw_os_error(),
                Some(libc::EINTR | libc::EIO | libc::ENOTCONN | libc::ETIMEDOUT | libc::ESTALE)
            ) =>
        {
            return result;
        }
        _ => {}
    }
    let landed = fs::symlink_metadata(&new.path).is_ok_and(|m| m.ino() == before.ino());
    let visible_landed = fs::symlink_metadata(&to).is_ok_and(|m| same(&m));
    if landed
        && visible_landed
        && (result.is_ok()
            || fs::symlink_metadata(&old.path).is_err_and(|e| e.kind() == io::ErrorKind::NotFound))
    {
        return Ok(());
    }
    result.and_then(|()| Err(stale()))
}

pub(super) fn utimens(
    policy: &RedirectPolicy,
    backend: &BackendPath,
    atime: Option<fuser::TimeOrNow>,
    mtime: Option<fuser::TimeOrNow>,
) -> io::Result<()> {
    let view = View::current(policy)?;
    let path = view.path(backend);
    let visible = fs::symlink_metadata(&path)?;
    if let Ok(backend_meta) = fs::symlink_metadata(&backend.path)
        && backend_meta.ino() != visible.ino()
    {
        return Err(stale());
    }
    view.check_visible(&visible)?;
    let times = [
        time_or_now_to_timespec(atime),
        time_or_now_to_timespec(mtime),
    ];
    let c_path = std::ffi::CString::new(path.as_os_str().as_bytes())
        .map_err(|_| io::Error::from_raw_os_error(libc::EINVAL))?;
    // SAFETY: c_path 以 NUL 结尾，times 是长度为 2 的栈上数组，二者在调用期间有效。
    if unsafe { libc::utimensat(libc::AT_FDCWD, c_path.as_ptr(), times.as_ptr(), 0) } == 0 {
        Ok(())
    } else {
        Err(io::Error::from_raw_os_error(last_errno()))
    }
}

fn time_or_now_to_timespec(value: Option<fuser::TimeOrNow>) -> libc::timespec {
    match value {
        Some(fuser::TimeOrNow::SpecificTime(time)) => {
            time.duration_since(std::time::UNIX_EPOCH).map_or(
                libc::timespec {
                    tv_sec: 0,
                    tv_nsec: 0,
                },
                |duration| libc::timespec {
                    tv_sec: duration.as_secs().cast_signed(),
                    tv_nsec: libc::c_long::from(duration.subsec_nanos()),
                },
            )
        }
        Some(fuser::TimeOrNow::Now) => libc::timespec {
            tv_sec: 0,
            tv_nsec: libc::UTIME_NOW as libc::c_long,
        },
        None => libc::timespec {
            tv_sec: 0,
            tv_nsec: libc::UTIME_OMIT as libc::c_long,
        },
    }
}

pub(super) fn truncate(
    policy: &RedirectPolicy,
    backend: &BackendPath,
    size: u64,
) -> io::Result<()> {
    let view = View::current(policy)?;
    let path = view.path(backend);
    let visible = fs::symlink_metadata(&path)?;
    if !visible.is_file() {
        return Err(stale());
    }
    if let Ok(backend_meta) = fs::symlink_metadata(&backend.path)
        && backend_meta.ino() != visible.ino()
    {
        return Err(stale());
    }
    view.check_visible_file(&visible)?;
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)?;
    view.check_file(&file.metadata()?, &visible)?;
    file.set_len(size)
}

pub(super) fn unlink(policy: &RedirectPolicy, backend: &BackendPath) -> io::Result<()> {
    let view = View::current(policy)?;
    let path = view.path(backend);
    let visible = fs::symlink_metadata(&path)?;
    match fs::symlink_metadata(&backend.path) {
        Ok(metadata) if metadata.ino() == visible.ino() => {}
        Ok(_) => return Err(stale()),
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => return Err(error),
    }
    view.check_visible(&visible)?;
    if visible.is_dir() {
        return fs::remove_dir(path);
    }
    fs::remove_file(path)
}

pub(super) fn truncate_fd(file: &File, size: u64) -> io::Result<()> {
    // SAFETY: file 持有有效描述符；ftruncate 只读取该描述符与整型长度参数。
    if unsafe { libc::ftruncate(file.as_raw_fd(), size.cast_signed()) } == 0 {
        Ok(())
    } else {
        Err(io::Error::from_raw_os_error(last_errno()))
    }
}

pub(super) fn utimens_fd(
    file: &File,
    atime: Option<fuser::TimeOrNow>,
    mtime: Option<fuser::TimeOrNow>,
) -> io::Result<()> {
    let times = [
        time_or_now_to_timespec(atime),
        time_or_now_to_timespec(mtime),
    ];
    // SAFETY: times 是本调用栈上长度为 2 的数组，file 持有有效描述符。
    if unsafe { libc::futimens(file.as_raw_fd(), times.as_ptr()) } == 0 {
        Ok(())
    } else {
        Err(io::Error::from_raw_os_error(last_errno()))
    }
}

pub(super) fn chmod_fd(file: &File, mode: u32) -> io::Result<()> {
    // SAFETY: file 持有有效描述符；fchmod 只读取该描述符与整型模式参数。
    if unsafe { libc::fchmod(file.as_raw_fd(), mode as libc::mode_t) } == 0 {
        Ok(())
    } else {
        Err(io::Error::from_raw_os_error(last_errno()))
    }
}

pub(super) fn chown_fd(file: &File, uid: u32, gid: u32) -> io::Result<()> {
    let uid = if uid == u32::MAX { !0 } else { uid };
    let gid = if gid == u32::MAX { !0 } else { gid };
    // SAFETY: file 持有有效描述符；fchown 只读取该描述符与整型属主参数。
    if unsafe { libc::fchown(file.as_raw_fd(), uid, gid) } == 0 {
        Ok(())
    } else {
        Err(io::Error::from_raw_os_error(last_errno()))
    }
}

pub(super) fn metadata(policy: &RedirectPolicy, backend: &BackendPath) -> io::Result<Metadata> {
    let source = match pin(&backend.path, 0) {
        Ok(source) => Some(source),
        Err(error) if error.raw_os_error() == Some(libc::ENOENT) => None,
        Err(error) => return Err(error),
    };
    let view = View::current(policy)?;
    let path = view.path(backend);
    let visible = fs::symlink_metadata(&path)?;
    if let Some(source) = source {
        view.check_entry(&visible, &source.metadata()?)?;
    } else if visible.dev() != view.device {
        return Err(stale());
    }
    Ok(visible)
}

pub(super) fn mkdir(policy: &RedirectPolicy, backend: &BackendPath, mode: u32) -> io::Result<()> {
    let view = View::current(policy)?;
    let path = view.path(backend);
    fs::create_dir(&path)?;
    let visible = fs::symlink_metadata(&path)?;
    if visible.dev() != view.device || !visible.is_dir() {
        let _ = fs::remove_dir(&path);
        return Err(stale());
    }
    let c_path = std::ffi::CString::new(path.as_os_str().as_bytes())
        .map_err(|_| io::Error::from_raw_os_error(libc::EINVAL))?;
    // SAFETY: c_path 以 NUL 结尾并在 chmod 调用期间保持有效，mode 为整型权限位。
    if unsafe { libc::chmod(c_path.as_ptr(), mode as libc::mode_t) } != 0 {
        let error = io::Error::from_raw_os_error(last_errno());
        let _ = fs::remove_dir(&path);
        return Err(error);
    }
    Ok(())
}

pub(super) fn chmod(policy: &RedirectPolicy, backend: &BackendPath, mode: u32) -> io::Result<()> {
    let view = View::current(policy)?;
    let path = view.path(backend);
    let visible = fs::symlink_metadata(&path)?;
    match fs::symlink_metadata(&backend.path) {
        Ok(metadata) => view.check_entry(&visible, &metadata)?,
        Err(error) if error.kind() == io::ErrorKind::NotFound => view.check_visible(&visible)?,
        Err(error) => return Err(error),
    }
    let c_path = std::ffi::CString::new(path.as_os_str().as_bytes())
        .map_err(|_| io::Error::from_raw_os_error(libc::EINVAL))?;
    // SAFETY: c_path 以 NUL 结尾并在 chmod 调用期间保持有效，mode 为整型权限位。
    if unsafe { libc::chmod(c_path.as_ptr(), mode as libc::mode_t) } == 0 {
        Ok(())
    } else {
        Err(io::Error::from_raw_os_error(last_errno()))
    }
}

pub(super) fn chown(
    policy: &RedirectPolicy,
    backend: &BackendPath,
    uid: u32,
    gid: u32,
) -> io::Result<()> {
    let view = View::current(policy)?;
    let path = view.path(backend);
    let visible = fs::symlink_metadata(&path)?;
    match fs::symlink_metadata(&backend.path) {
        Ok(metadata) => view.check_entry(&visible, &metadata)?,
        Err(error) if error.kind() == io::ErrorKind::NotFound => view.check_visible(&visible)?,
        Err(error) => return Err(error),
    }
    let c_path = std::ffi::CString::new(path.as_os_str().as_bytes())
        .map_err(|_| io::Error::from_raw_os_error(libc::EINVAL))?;
    let uid = if uid == u32::MAX { !0 } else { uid };
    let gid = if gid == u32::MAX { !0 } else { gid };
    // SAFETY: c_path 以 NUL 结尾并在 chown 调用期间保持有效，uid 与 gid 为整型属主参数。
    if unsafe { libc::chown(c_path.as_ptr(), uid, gid) } == 0 {
        Ok(())
    } else {
        Err(io::Error::from_raw_os_error(last_errno()))
    }
}
