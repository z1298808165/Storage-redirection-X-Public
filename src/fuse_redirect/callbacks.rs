// FUSE 回调实现与目录项枚举。
//
// 这里只负责「内核请求进来之后怎么应答」：`Filesystem` trait 的每个回调，以及只服务
// readdir/readdirplus 的目录项收集。Fs 自身的状态、句柄与策略解析留在 mod.rs，
// 回调改动不会碰到状态结构。

use super::attrs::{file_attr_from_metadata, file_type_from_std};
use super::helpers::{
    elapsed_ns, fuse_open_operation_name, fuse_setattr_operation_name, open_flags_create,
    open_flags_write, paths_eq,
};
use super::inode::{add_dir_entry_refs, remap_inode_path, remove_dir_entry_refs};
use super::metadata::{
    STAGING_DIR_PREFIX, StagedEntry, adjust_metadata_mode, apply_create_metadata, chmod_path,
    chown_path, create_metadata, cstring_path, errno_from_code, errno_from_io,
    fix_existing_path_metadata, last_errno, rename_noreplace, truncate_path, utimens_path,
};
use super::perf::DirectoryCacheMissReason;
use super::policy::{OperationKind, RedirectPolicy};
use super::{
    ATTR_TTL, CachedDirCandidates, DIR_CANDIDATE_CACHE_TTL, DirEntry, DirEntryCandidate,
    DirectorySourceSignature, DirectorySourceState, ENTRY_TTL, FUSE_READ_BUFFER, FuseRedirectFs,
    FuseState, MAX_READ_SIZE, MEDIA_RW_GID, MEDIA_RW_UID, NewEntryRoute, OpenFile, ROOT_INO,
    estimate_cached_dir_candidates_bytes,
};
use crate::platform::paths;
use fuser::{
    AccessFlags, CopyFileRangeFlags, Errno, FileHandle, FileType, Filesystem, FopenFlags,
    Generation, INodeNo, InitFlags, KernelConfig, LockOwner, OpenFlags, RenameFlags, ReplyAttr,
    ReplyCreate, ReplyData, ReplyDirectory, ReplyDirectoryPlus, ReplyEmpty, ReplyEntry, ReplyLseek,
    ReplyOpen, ReplyStatfs, ReplyWrite, ReplyXattr, Request, TimeOrNow, WriteFlags,
};
use std::collections::HashMap;
use std::ffi::OsStr;
use std::fs::File;
use std::os::fd::AsRawFd;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::FileExt;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, LazyLock, Mutex};
use std::time::{Instant, SystemTime};

fn dir_candidate_cache_key(policy: &super::policy::RedirectPolicy, rel: &str) -> String {
    format!("{:016x}|{}|{}", policy.fingerprint, policy.uid, rel)
}

/// sqlite `-shm` 边车的最小合法尺寸（一个 wal-index 区域）。
///
/// 与 MediaProvider 侧 hook 的 `SQLITE_SHM_MIN_SIZE`（`hook/media_fuse.rs`）保持同一
/// 取值；本模块被 bin 经 `#[path]` 独立重编译且不包含 hook 模块，因此这里本地定义。
const SQLITE_SHM_MIN_SIZE_BYTES: u64 = 32 * 1024;

/// 处置被毒化的自有 media sqlite `-shm` 边车：删除并重建空文件后返回是否已处置。
///
/// 不变量（2026-11-25 真机实证）：**`-shm` 的名字必须始终可解析**。MediaProvider 只在
/// 自己处理 unlink 时才会让该名称失效；一旦后端文件被绕过视图删掉，MP 会把这个名字记成
/// 「不可创建」——同名 `O_CREAT` 恒 `ENOENT`，同目录换个新名字立刻成功，只有重启 MP 才
/// 恢复（幽灵负节点）。因此删除毒化内容之后必须立即补一个 0 字节同名文件：0 字节是
/// SQLite 认可的合法初生态（会按同级 `-wal` 重建 wal-index），名字不消失，幽灵节点就
/// 无从产生。补文件失败时宁可回退到旧的「只剩缺失」形态，也不能留下一个属主不明的文件。
///
/// `-shm` 的合法尺寸只有 0 与 ≥32KiB 两种；落在两者之间（真机实测：支付宝内
/// XRadiant 的 `XRadiant.db-shm` 变成 3 字节全零）即为毒化态——应用侧的 WAL 能力
/// 探针靠「ftruncate 到小尺寸观察大小是否变化」判定介质可用性，毒化后探针永远
/// 失败并自锁（“共享内存不可用”→降级 TRUNCATE 仍需 checkpoint→IOERR_SHMOPEN），
/// 且该状态无法被应用自己打破。
///
/// **检测必须直读 f2fs 真实路径**：毒化往往由绕过 MediaProvider 视图的写入造成（外部
/// 直写、MP 侧处理路径等），此时 MP 的 fuse 节点缓存仍持有陈旧尺寸，按 backend_path
/// 判定会把毒化误读成健康（真机 18:00 实测）。删除则双管齐下：先经 MediaProvider
/// 视图 unlink（让 MP 在自己的节点簿记里显式失效该名称，供管理器等经 MP FUSE 的读取方
/// 保持一致），再删 f2fs 真实文件兜底（保证毒化数据消失）——与人工删除 shm 的治愈路径
/// 一致。对任何消费方都无损：文件内容本就是无效垃圾，SQLite 下次打开会从 `-wal`
/// 重建 wal-index。
///
/// 满尺寸（≥32KiB）的 `-shm` 也可能毒化：wal-index 头 salt 与同级 `-wal` 文件头
/// 失配（跨 FUSE 视图 inode 分裂、异常会话残留）。SQLite 信任已初始化的 shm 头
/// 而不复查 `-wal` 文件，会把未 checkpoint 的 WAL 数据整体判无效，应用静默回滚到
/// 旧检查点（跨应用共享库掉登录），随后的写入覆写 WAL 造成不可逆数据丢失。此类
/// 毒化按 [`sqlite_shm_wal_index_stale`] 内容级判定，删除同样无损。
fn heal_poisoned_sqlite_shm_backend(user_id: i32, rel: &str, package_name: &str) -> bool {
    // 同一时刻只允许一个自愈在跑：两次并发 LOOKUP 可能各自走到「先删后补」，后到的
    // 那个会把先到者刚补出的 0 字节文件再删掉，反而制造出名字缺失。串行化后，
    // 后来者看到的已是 0 字节合法态，直接返回。`try_lock` 不阻塞 FUSE worker：
    // 抢不到就跳过本轮，下一次 LOOKUP 自然会重试。
    static HEAL_GUARD: std::sync::Mutex<()> = std::sync::Mutex::new(());
    let Ok(_heal_guard) = HEAL_GUARD.try_lock() else {
        return false;
    };

    // f2fs 真实路径直读：/data/media/<user>/<rel> 与 rel 的目录结构一一对应。
    let real_path =
        std::path::PathBuf::from(paths::data_media_user_root_for_current_ns(user_id)).join(rel);
    let Ok(metadata) = std::fs::metadata(&real_path) else {
        return false;
    };
    if !metadata.is_file() {
        return false;
    }
    // 删除前先记住身份：补空文件时必须还原属主与权限位，否则应用侧会被 DAC 挡在门外
    // （补一个 root 属主的 `-shm` 等于把毒化换成 EACCES，仍然打不开库）。
    use std::os::unix::fs::MetadataExt as _;
    let (owner_uid, owner_gid, owner_mode) = (metadata.uid(), metadata.gid(), metadata.mode());
    let size = metadata.len();
    if size == 0 {
        return false;
    }
    let stale_wal_index =
        size >= SQLITE_SHM_MIN_SIZE_BYTES && sqlite_shm_wal_index_stale(&real_path);
    if size >= SQLITE_SHM_MIN_SIZE_BYTES && !stale_wal_index {
        return false;
    }

    // 删除顺序：先经 MediaProvider 视图 unlink——MP 会在自己的节点簿记里正确失效该
    // 名称并删除后端文件；若此步后 f2fs 真实文件仍存在（视图不可用或删除失败），再以
    // root 直删兜底。顺序颠倒会让 MP 的缓存节点指向已消失的文件（幽灵节点），应用
    // 后续 O_CREAT 全部失败（18:36 实测）。
    //
    // 视图侧删除走 `media_view` 的**一次性临时克隆**：本函数运行在 FUSE LOOKUP 回调
    // 里，而视图背后是 MediaProvider 的 FUSE 连接——MP 重启、`vold volume abort_fuse`
    // 或 MP 停摆时，任何经它的 syscall 都会无限期挂在 FUSE 队列里，直接夺走一个
    // worker（16 个全挂即宿主整体停摆 → 看门狗 abort 换代 → 所有已接入应用留死层）。
    // 临时克隆每次都用当前一代的 MP 挂载，且删除跑在一次性子进程内、有界裁决，
    // 因此既不会陈旧，也不会把宿主的线程赔进去。
    let mut removed_real = false;
    let view = super::media_view::unlink_relative(user_id, rel);
    let removed_view = view == super::media_view::ViewUnlink::Removed;
    if std::fs::metadata(&real_path).is_ok()
        && let Ok(c_real) = cstring_path(&real_path)
    {
        // SAFETY: c_real 以 NUL 结尾，unlinkat 调用期间保持有效，仅按路径读取。
        removed_real =
            unsafe { libc::syscall(libc::SYS_unlinkat, libc::AT_FDCWD, c_real.as_ptr(), 0) } == 0;
    }

    if removed_real || removed_view {
        // 删除后立刻补 0 字节同名文件：SQLite 视其为合法初生态并按 `-wal` 重建
        // wal-index，同时该名称在 MediaProvider 眼里始终存在，不会留下幽灵负节点。
        let placeholder = recreate_empty_sqlite_shm(&real_path, owner_uid, owner_gid, owner_mode);
        if !placeholder {
            // 补位失败意味着名字已经缺失，调用方不能再按「已处置」处理：返回 false 让它
            // 走原有失败路径（open 如实回 ENOENT），而不是伪造成功。这里升为 warn，
            // 因为它是幽灵节点的前置条件，必须能被现场发现。
            log::warn!(
                "fuse sqlite shm poisoned placeholder failed real={} view_state={} size={} stale_wal_index={} owner={}:{} pkg={} rel={}",
                removed_real,
                view.as_str(),
                size,
                stale_wal_index,
                owner_uid,
                owner_gid,
                package_name,
                rel
            );
            return false;
        }
        log::info!(
            "fuse sqlite shm poisoned backend removed real={} view={} view_state={} size={} stale_wal_index={} placeholder=true pkg={} rel={}",
            removed_real,
            removed_view,
            view.as_str(),
            size,
            stale_wal_index,
            package_name,
            rel
        );
        return true;
    }
    // 失败分支限频：中毒的 `-shm` 会被应用按 LOOKUP 反复访问，失败时逐次落 warn
    // 会把 running.log 的轮转窗口吃掉（真机实测该日志被应用重试驱动，量可以很大）。
    // 前 16 条全记，之后每 256 条留一条并带累计计数。
    static SHM_UNLINK_FAILED_LOGGED: std::sync::atomic::AtomicU64 =
        std::sync::atomic::AtomicU64::new(0);
    let seen = SHM_UNLINK_FAILED_LOGGED.fetch_add(1, std::sync::atomic::Ordering::Relaxed) + 1;
    if seen > 16 && !seen.is_multiple_of(256) {
        return false;
    }
    let errno = last_errno();
    log::warn!(
        "fuse sqlite shm poisoned backend unlink failed errno={} {} size={} stale_wal_index={} pkg={} rel={} seen={}",
        errno,
        crate::platform::errno::text(errno),
        size,
        stale_wal_index,
        package_name,
        rel,
        seen
    );
    false
}

/// 删除毒化 `-shm` 后补一个空的同名文件（0 字节 = SQLite 合法初生态）。
///
/// 目的不是恢复内容，而是**保住名字**：MediaProvider 对「后端被绕过视图删除」的名称会
/// 记成不可创建，同名 `O_CREAT` 恒 `ENOENT`（2026-11-25 真机 19:01 复现：后端 `rm` 后
/// 同名创建失败、同目录新名字成功，重启 MP 才恢复）。0 字节边车由 SQLite 首次打开时
/// 自行按 `-wal` 初始化，因此补空文件与原「删掉等应用重建」语义等价，但不触发该状态。
///
/// 返回是否补成功。属主或权限还原失败时把刚建出的文件删掉：宁可维持旧的「名称缺失」
/// 形态，也不留下一个应用打不开的错误属主文件。
fn recreate_empty_sqlite_shm(path: &Path, uid: u32, gid: u32, mode: u32) -> bool {
    let Ok(c_path) = cstring_path(path) else {
        return false;
    };
    // SAFETY: c_path 以 NUL 结尾且在调用期间保持有效；O_EXCL 保证不覆盖并发创建者刚建
    // 出的同名文件，O_NOFOLLOW 避免被符号链接带偏。
    let fd = unsafe {
        libc::open(
            c_path.as_ptr(),
            libc::O_CREAT | libc::O_EXCL | libc::O_WRONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
            (mode & 0o777) as libc::mode_t,
        )
    };
    if fd < 0 {
        // EEXIST：应用或另一个 worker 已经补上了同名文件，名字在场即达到目的。
        return last_errno() == libc::EEXIST;
    }
    // SAFETY: fd 是上方 open 得到的合法描述符，本函数独占，随后只关闭一次。
    let restored = unsafe { libc::fchown(fd, uid, gid) } == 0
        && unsafe { libc::fchmod(fd, (mode & 0o7777) as libc::mode_t) } == 0;
    // SAFETY: 同上，fd 由本函数创建并独占。
    unsafe { libc::close(fd) };
    if !restored {
        let _ = std::fs::remove_file(path);
        return false;
    }
    true
}

/// 满尺寸 `-shm` 的内容级毒化判定（wal-index 头与同级 `-wal` 头 salt 失配）。
///
/// 判定细节与「两次快照、身份稳定」的复核规则见 [`crate::platform::sqlite_sidecar::wal_index_stale`]。
fn sqlite_shm_wal_index_stale(real_shm_path: &Path) -> bool {
    crate::platform::sqlite_sidecar::wal_index_stale(real_shm_path)
}

/// backend 单次 pwrite 短写后被循环补写观测到的累计次数。
static SHORT_WRITE_RECOVERED: AtomicU64 = AtomicU64::new(0);

/// 自有 media SQLite 走到宿主 FUSE，说明 `Android/media/<pkg>` 的 MP 恢复 bind
/// 当前不在位（在位时请求会被子挂载截走）。这是两层页缓存分裂的前置条件，必须
/// 让现场一眼可见，而不是等应用报 `SQLITE_CORRUPT` 再反推。
fn warn_host_fuse_media_sqlite(policy: &RedirectPolicy, rel: &str, op: &str) {
    static SEEN: AtomicU64 = AtomicU64::new(0);
    let seen = SEEN.fetch_add(1, Ordering::Relaxed) + 1;
    if seen <= 8 || seen.is_multiple_of(256) {
        log::warn!(
            "media sqlite reached host fuse before mp restore pkg={} rel={} op={} seen={}",
            policy.package_name,
            rel,
            op,
            seen
        );
    }
}

/// 同一包 2 秒内只排一次重挂，避免 SQLite 重试风暴把标记目录写爆。
fn should_refresh_media_sqlite_restore(package: &str) -> bool {
    static LAST_REFRESH: LazyLock<Mutex<HashMap<String, i64>>> =
        LazyLock::new(|| Mutex::new(HashMap::new()));
    let now = crate::platform::paths::monotonic_ms();
    let Ok(mut last) = LAST_REFRESH.try_lock() else {
        return false;
    };
    if last
        .get(package)
        .is_some_and(|last_ms| now.saturating_sub(*last_ms) < 2_000)
    {
        return false;
    }
    if last.len() >= 256 {
        last.clear();
    }
    last.insert(package.to_owned(), now);
    true
}

/// 完整存储视图上，自有 media SQLite 走到宿主 FUSE = MP 恢复 bind 不在位。
///
/// 这里必须拒绝而不是继续写 `private_real_root`：另一侧会经 MP 读同一路径，两层
/// inode/页缓存不同，SQLite 会把旧 size 判成损坏。`EAGAIN` 是可重试语义，应用
/// 重开时若 bind 已恢复就会落到正确的 MP 层；同时排一次刷新让 daemon 尽快重挂。
fn refuse_host_fuse_media_sqlite(policy: &RedirectPolicy, rel: &str, op: &str) {
    static SEEN: AtomicU64 = AtomicU64::new(0);
    let seen = SEEN.fetch_add(1, Ordering::Relaxed) + 1;
    if seen <= 8 || seen.is_multiple_of(256) {
        log::warn!(
            "media sqlite refused on host fuse before mp restore pkg={} rel={} op={} errno=EAGAIN seen={}",
            policy.package_name,
            rel,
            op,
            seen
        );
    }
    if should_refresh_media_sqlite_restore(&policy.package_name) {
        crate::mount::own_private_pending::note_refresh(&policy.package_name);
    }
}

/// 把 `data` 完整写入 backend 的 `offset`，返回写入总长度（恒等于 `data.len()`）。
///
/// FUSE WRITE 契约：应答必须恰好等于请求字节数，否则返回错误（fuser 协议解析层
/// 的注释同样如此声明）。backend 文件的单次 pwrite 在信号中断、或 backend 叠在
/// 另一层受限文件系统上时可能返回短写——把短写计数原样应答会让内核把短写透传给
/// 应用且丢失 errno（应用侧表现为诡异短写 + 陈旧 errno，夸克下载引擎视之为致命
/// 错误进入重建文件死循环），writeback 路径则直接判 IO 失败。因此这里循环补写至
/// 请求长度；无法推进（Ok(0)）或底层报错时返回真实 errno。
fn write_full_at(file: &File, mut data: &[u8], mut offset: u64) -> std::io::Result<usize> {
    let total = data.len();
    let mut first_write = 0usize;
    while !data.is_empty() {
        match file.write_at(data, offset) {
            Ok(0) => return Err(std::io::Error::from_raw_os_error(libc::ENOSPC)),
            Ok(n) => {
                if first_write == 0 {
                    first_write = n;
                }
                data = &data[n..];
                offset = offset.saturating_add(n as u64);
            }
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
        }
    }
    if first_write < total {
        let seen = SHORT_WRITE_RECOVERED.fetch_add(1, Ordering::Relaxed) + 1;
        if seen <= 32 || seen.is_multiple_of(1024) {
            log::warn!(
                "fuse write short recovered count={} want={} first_write={} end_offset={offset}",
                seen,
                total,
                first_write
            );
        }
    }
    Ok(total)
}

/// 读满 `buffer` 或直到 backend 真正 EOF。
///
/// 非 writeback 模式下，FUSE 的短 READ 应答会被内核视为 EOF 并更新 inode 的
/// `i_size`；因此这里只把真实 EOF（`Ok(0)`）或读取错误作为结束，不能把 daemon
/// 的固定缓冲上限当成文件结尾（Issue #28：高 readahead 设备上的 mmap 尾页
/// 会因短应答缩尺寸而触发 SIGBUS）。
fn read_full_at(file: &File, buffer: &mut [u8], mut offset: u64) -> std::io::Result<usize> {
    let mut total = 0usize;
    while total < buffer.len() {
        match file.read_at(&mut buffer[total..], offset) {
            Ok(0) => break,
            Ok(n) => {
                total += n;
                offset = offset.saturating_add(n as u64);
            }
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
        }
    }
    Ok(total)
}

/// xattr 首查/取值两段式应答的中间产物：`size==0` 的探测请求回长度，其余回数据。
pub(super) enum XattrOutcome {
    Size(u32),
    Data(Vec<u8>),
}

impl Filesystem for FuseRedirectFs {
    fn init(&mut self, _req: &Request, config: &mut KernelConfig) -> std::io::Result<()> {
        // 三层判定（自动开启，兼容性由端到端探针保障）：
        // 1. 探测状态：broken（本 boot 探针发现内核缺陷）→ 关闭。daemon 在首次
        //    共享宿主挂载后执行探针，发现缺陷会重建宿主，重建后的会话在此读到
        //    broken；ok 或未知（尚未探测）→ 继续；
        // 2. 内核能力协商：FUSE_PASSTHROUGH 不可用自动走纯用户态（不抛错给应用）；
        // 3. `.fuse_passthrough_disabled` 逃生口：紧急排障时无条件关闭。
        let probe_state = crate::config::fuse_passthrough_probe_state();
        let passthrough_supported = config.capabilities().contains(InitFlags::FUSE_PASSTHROUGH);
        let passthrough_enabled = probe_state.unwrap_or(true)
            && passthrough_supported
            && !crate::config::is_fuse_passthrough_disabled();
        let stack_depth_enabled = config.set_max_stack_depth(2).is_ok();
        // 并发额度是**连接级**的，而共享宿主会话只有一条连接。曾据此推测开机风暴时额度
        // 打满导致 fuse_get_req 排队，实测把额度提到 512/384 后该类卡死并未消失
        // （真机 2026-10-16 三轮开机采样均仍有），说明不是队列拥塞，而是挂载子进程解析到
        // 了连接已中止的死 FUSE 层（fc->blocked 常驻，只有 SIGKILL 能打断）。因此额度维持
        // 原值，根因另案处理：子进程不应在 FUSE 路径上做元数据操作。
        let max_background_enabled = config.set_max_background(128).is_ok();
        let congestion_enabled = config.set_congestion_threshold(96).is_ok();
        // 128 KiB 是 Linux FUSE 的默认写入上限：内核不会发出更大的 WRITE，
        // worker 接收缓冲按协商出的 max_write 分配。此前取 4 MiB 时，宿主 16 个
        // worker 各被写满 1 MiB，常驻合计 16.5MB——这是宿主 RES 的主要来源。
        // max_readahead 另在下方收敛到 MAX_READ_SIZE，限制的是 mmap/readahead 应答。
        let max_write_enabled = config.set_max_write(128 * 1024).is_ok();
        // 内核用 max(max_write, max_readahead) 推导 max_pages。若 daemon 只在
        // read 回调里用固定缓冲截断应答，却不把 max_readahead 一起降下来，高
        // readahead 设备会发出大于缓冲的 FUSE_READ；关闭 writeback 后，短应答会被
        // 内核按 EOF 吸收并缩小 i_size，已有 mmap 的尾部访问随即 SIGBUS（Issue #28）。
        // 这里把 INIT 协商上限对齐读缓冲；回调侧仍按请求长度完整应答，避免两端漂移。
        let negotiated_max_readahead = match config.set_max_readahead(MAX_READ_SIZE as u32) {
            Ok(_) => MAX_READ_SIZE as u32,
            Err(kernel_max_readahead) => kernel_max_readahead,
        };
        // 不申请 FUSE_WRITEBACK_CACHE：写回缓存把 i_size 与页缓存钉在内核 inode
        // 上，相机先经后端 fd 写大 `.pending-*`，再经本 FUSE 打开同一文件复制/
        // 改名时，读方命中打开瞬间的旧尺寸即截断出损坏图（Issue #26）。关闭后
        // 写请求同步往返，大块 I/O 吞吐由 passthrough 直通承担。
        // passthrough 必须在 INIT 应答里申请能力位，否则内核拒绝所有 backing 注册，
        // open_backing 首败即触发会话级关闭，数据面永远走 daemon 往返（真机 2026-10-15：
        // 大文件 1.9GB 写期间宿主会话 daemon CPU 124%，487MB/s 封顶；内核直通后大 IO
        // 绕过 daemon，接近原生吞吐）。probe_state ok 只代表内核数据面可用，不代表
        // 本会话协商过能力位。
        let passthrough_negotiated =
            passthrough_enabled && config.add_capabilities(InitFlags::FUSE_PASSTHROUGH).is_ok();
        self.passthrough_enabled
            .store(passthrough_negotiated, Ordering::Relaxed);
        log::info!(
            "fuse init pkg={} kernel_abi={} passthrough_supported={} passthrough_enabled={} passthrough_negotiated={} probe_state={:?} passthrough_disabled_by_marker={} stack_depth={} max_background={} congestion={} max_readahead={} max_write={} writeback=false",
            self.policy.session().package_name,
            config.kernel_abi(),
            passthrough_supported,
            passthrough_enabled,
            passthrough_negotiated,
            probe_state,
            crate::config::is_fuse_passthrough_disabled(),
            stack_depth_enabled,
            max_background_enabled,
            congestion_enabled,
            negotiated_max_readahead,
            max_write_enabled
        );
        Ok(())
    }

    fn lookup(&self, req: &Request, parent: INodeNo, name: &OsStr, reply: ReplyEntry) {
        let _perf = self.perf.observe(&self.perf.lookup_calls);
        let Some(parent_rel) = self.path_for_ino(parent) else {
            self.log_reply_error("lookup", req.uid(), None, Errno::ENOENT);
            reply.error(Errno::ENOENT);
            return;
        };
        match Self::child_rel(&parent_rel, name) {
            Ok(rel) => {
                let policy = self.policy_for_read_request(req, Some(parent), Some(&rel));
                // 毒化 shm 在解析阶段就地处置：删除毒化内容后立即补 0 字节同名文件，
                // 因此本次 LOOKUP 能正常解析到该空边车（不再落 ENOENT 负缓存），应用
                // 随后的 O_CREAT 打开会直接命中它并由 SQLite 初始化 wal-index。
                if policy.should_heal_media_sqlite_shm_rel(&rel) {
                    heal_poisoned_sqlite_shm_backend(policy.user_id, &rel, &policy.package_name);
                }
                self.reply_entry_for_rel(req.uid(), &policy, &rel, reply)
            }
            Err(errno) => {
                Self::log_new_entry_errno(
                    &self.policy_for_read_request(req, Some(parent), None),
                    name,
                    errno,
                );
                reply.error(errno)
            }
        }
    }

    fn forget(&self, _req: &Request, ino: INodeNo, nlookup: u64) {
        if ino.0 == ROOT_INO {
            return;
        }
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        Self::remove_lookup_locked(&mut state, ino, nlookup);
    }

    fn getattr(&self, req: &Request, ino: INodeNo, fh: Option<FileHandle>, reply: ReplyAttr) {
        let _perf = self.perf.observe(&self.perf.metadata_calls);
        if fh.is_some()
            && let Some(open_file) = self.open_file_for_inode(ino, fh)
        {
            match open_file.attr() {
                Ok(attr) => reply.attr(&ATTR_TTL, &attr),
                Err(errno) => reply.error(errno),
            }
            return;
        }
        let mut policy = self.policy_for_read_request(req, Some(ino), None);
        // fstat on open fd：fd 可能已跨进程（binder dup），按请求者 uid 重新路由
        // 会把合法 fstat 打成 ENOENT，回退到 inode 属主策略（文件身份已固定）。
        // 不以 fh 是否存在为门控：内核对 fstat 未必置 FUSE_GETATTR_FH，而非属主
        // 经路径 lookup 根本拿不到属主私有 inode，能引用该 ino 即 fd 途径。
        if let Some(owner_policy) = self.inode_owner_policy_for_fd_stat(ino, req.uid()) {
            policy = owner_policy;
        }
        // 宿主共享会话的系统读取者路径反解：MP 扫描/元数据协商对重定向树的
        if let Some(rel) = self.path_for_ino(ino)
            && let Some(owner_policy) = self.system_reader_policy_on_miss(req.uid(), &policy, &rel)
        {
            policy = owner_policy;
        }
        match self
            .backend_for_ino(&policy, ino, OperationKind::Read)
            .and_then(|backend| self.visible_attr_for_backend(&policy, ino, &backend))
        {
            Ok(attr) => reply.attr(&ATTR_TTL, &attr),
            Err(errno) => {
                if errno.code() == libc::ENOENT
                    && let Some(open_file) = self.open_file_for_inode(ino, None)
                {
                    match open_file.attr() {
                        Ok(attr) => reply.attr(&ATTR_TTL, &attr),
                        Err(errno) => reply.error(errno),
                    }
                    return;
                }
                let rel = self.path_for_ino(ino);
                self.log_reply_error("getattr", req.uid(), rel.as_deref(), errno);
                reply.error(errno)
            }
        }
    }

    fn readlink(&self, req: &Request, ino: INodeNo, reply: ReplyData) {
        let _perf = self.perf.observe(&self.perf.metadata_calls);
        let policy = self.policy_for_read_request(req, Some(ino), None);
        match self
            .backend_for_ino(&policy, ino, OperationKind::Read)
            .and_then(|backend| {
                let _slow =
                    super::slow_probe::SlowFsGuard::start("readlink_backend", &backend.path);
                std::fs::read_link(&backend.path)
                    .map(|path| path.as_os_str().as_bytes().to_vec())
                    .map_err(errno_from_io)
            }) {
            Ok(bytes) => reply.data(&bytes),
            Err(errno) => reply.error(errno),
        }
    }

    fn opendir(&self, req: &Request, ino: INodeNo, _flags: OpenFlags, reply: ReplyOpen) {
        let _perf = self.perf.observe(&self.perf.open_calls);
        let mut policy = self.policy_for_read_request(req, Some(ino), None);
        let track_dir_perf = crate::logging::is_debug_logging_enabled();
        let first_lock_started = track_dir_perf.then(std::time::Instant::now);
        let (mut rel, mut path_version) = {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            let Some(rel) = state.paths_by_inode.get(&ino.0).cloned() else {
                reply.error(Errno::ENOENT);
                return;
            };
            // MP 扫描重定向树目录靠系统读取者重试才能看到条目；rel 在锁内一并取出。
            if let Some(owner_policy) = self.system_reader_policy_on_miss(req.uid(), &policy, &rel)
            {
                policy = owner_policy;
            }
            (
                rel,
                state.inode_path_versions.get(&ino.0).copied().unwrap_or(0),
            )
        };
        let mut lock_wait_ns = elapsed_ns(first_lock_started);
        // P5-c：视图根上提一层后，根 inode 不再是用户根，而是 `…/emulated`。它的条目集合
        // 必须与系统一致（`0`、`999`、`obb`），不能把用户根内容（`Download`/`DCIM`…）
        // 直接列出来。合成必须发生在候选缓存、虚拟目录与重试循环之前，否则空 rel 会去
        // 读后端根（= 用户根），正是"根目录内容错位"。
        if policy.view_lifted && rel.is_empty() {
            // 权限对齐基线：`/storage/emulated` 在原生里是 `0550 media_rw:media_rw`，
            // 普通应用连列目录都会被内核拒（应用域自检实测：基线 `File.list()` 返回 null）。
            // 我们的 FUSE 自己判权限，若不显式拒绝就等于凭空多给一项能力，应用据此即可
            // 判定"这里被改过"。只放行 uid 0 与 media_rw。
            let requester = req.uid();
            if requester != 0 && requester != MEDIA_RW_UID {
                log::debug!(
                    "fuse lifted root readdir denied uid={} pkg={}",
                    requester,
                    policy.package_name
                );
                reply.error(Errno::EACCES);
                return;
            }
            let candidates: Vec<DirEntryCandidate> = lifted_root_names(policy.user_id)
                .into_iter()
                .map(|name| DirEntryCandidate {
                    rel: name.clone(),
                    kind: FileType::Directory,
                    name,
                })
                .collect();
            let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
            let fh = state.next_handle();
            let entries: Arc<[DirEntry]> = materialize_dir_entries(&mut state, candidates).into();
            add_dir_entry_refs(&mut state, &entries);
            let entry_count = entries.len();
            state.dirs.insert(fh, entries);
            drop(state);
            self.perf.record_dir_scan(0, lock_wait_ns, 0, entry_count);
            reply.opened(FileHandle(fh), FopenFlags::FOPEN_CACHE_DIR);
            return;
        }
        if let Some(bare_private) = policy.android_private_denial_kind(&rel) {
            let errno = if bare_private {
                Errno::EACCES
            } else {
                Errno::ENOENT
            };
            log::debug!(
                "fuse android private opendir denied pkg={} uid={} rel={:?} errno={}",
                policy.package_name,
                req.uid(),
                rel,
                errno.code()
            );
            reply.error(errno);
            return;
        }
        let mut scan_ns = 0u64;
        let mut retries = 0u64;
        let (fh, entry_count) = loop {
            let Some(backend) = policy.backend_for_relative(&rel, OperationKind::Read) else {
                reply.error(Errno::ENOENT);
                return;
            };
            if !backend.path.is_dir() && !policy.is_virtual_dir(&rel) {
                reply.error(Errno::ENOTDIR);
                return;
            }
            let cache_lock_started = track_dir_perf.then(Instant::now);
            let cached = {
                let state = self.state.read().unwrap_or_else(|err| err.into_inner());
                state
                    .dir_candidate_cache
                    .get(&dir_candidate_cache_key(&policy, &rel))
                    .map(|cached| {
                        (
                            cached.created_at,
                            cached.candidates.clone(),
                            cached.sources.clone(),
                        )
                    })
            };
            lock_wait_ns = lock_wait_ns.saturating_add(elapsed_ns(cache_lock_started));
            let (cached_candidates, cache_miss_reason) = match cached {
                None => (None, DirectoryCacheMissReason::NotCached),
                Some((created_at, _candidates, _sources))
                    if created_at.elapsed() > DIR_CANDIDATE_CACHE_TTL =>
                {
                    (None, DirectoryCacheMissReason::TtlExpired)
                }
                Some((_, candidates, sources)) => {
                    let reason = sources.iter().find_map(|source| match source.state() {
                        DirectorySourceState::Current => None,
                        DirectorySourceState::Changed => {
                            Some(DirectoryCacheMissReason::SourceChanged)
                        }
                        DirectorySourceState::Missing => {
                            Some(DirectoryCacheMissReason::SourceMissing)
                        }
                    });
                    reason.map_or(
                        (Some(candidates), DirectoryCacheMissReason::NotCached),
                        |reason| (None, reason),
                    )
                }
            };
            let (candidates, sources, from_cache) = if let Some(candidates) = cached_candidates {
                self.perf.record_dir_cache_hit();
                (candidates, Vec::new(), true)
            } else {
                self.perf.record_dir_cache_miss(cache_miss_reason);
                let scan_started = track_dir_perf.then(Instant::now);
                // 直通子树（obb/其它用户号）在 redirect/real 两个策略后端上没有对应目录，
                // 常规收集恒为空；可视性由 backend_for_relative 的直通分支决定，这里直接
                // 枚举直通后端，不做任何策略过滤。
                let (candidates, sources) = if policy.is_foreign_view_rel(&rel) {
                    let mut entries = Vec::new();
                    let mut seen = HashMap::new();
                    let mut sources = Vec::new();
                    append_raw_dir_entries(
                        &rel,
                        &backend.path,
                        &mut entries,
                        &mut seen,
                        &mut sources,
                    );
                    (entries, sources)
                } else {
                    collect_dir_entry_candidates(&policy, &rel)
                };
                scan_ns = scan_ns.saturating_add(elapsed_ns(scan_started));
                (candidates, sources, false)
            };
            let lock_started = track_dir_perf.then(std::time::Instant::now);
            let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
            lock_wait_ns = lock_wait_ns.saturating_add(elapsed_ns(lock_started));
            let Some(current_rel) = state.paths_by_inode.get(&ino.0) else {
                reply.error(Errno::ENOENT);
                return;
            };
            let current_version = state.inode_path_versions.get(&ino.0).copied().unwrap_or(0);
            if current_rel != &rel || current_version != path_version {
                rel.clone_from(current_rel);
                path_version = current_version;
                retries = retries.saturating_add(1);
                continue;
            }
            if !from_cache {
                let estimated_bytes =
                    estimate_cached_dir_candidates_bytes(&rel, &candidates, &sources);
                if let Some(previous) = state
                    .dir_candidate_cache
                    .remove(&dir_candidate_cache_key(&policy, &rel))
                {
                    state.dir_candidate_cache_bytes = state
                        .dir_candidate_cache_bytes
                        .saturating_sub(previous.estimated_bytes);
                }
                if estimated_bytes <= state.dir_candidate_cache_byte_budget {
                    if state.dir_candidate_cache.len() >= state.dir_candidate_cache_capacity
                        && state.dir_candidate_cache_capacity
                            < state.dir_candidate_cache_max_capacity
                    {
                        state.dir_candidate_cache_capacity = state
                            .dir_candidate_cache_capacity
                            .saturating_mul(2)
                            .min(state.dir_candidate_cache_max_capacity);
                        self.perf.record_dir_cache_capacity(
                            state.dir_candidate_cache_capacity,
                            state.dir_candidate_cache_max_capacity,
                        );
                    }
                    while !state.dir_candidate_cache.is_empty()
                        && (state.dir_candidate_cache.len() >= state.dir_candidate_cache_capacity
                            || state
                                .dir_candidate_cache_bytes
                                .saturating_add(estimated_bytes)
                                > state.dir_candidate_cache_byte_budget)
                    {
                        let Some(evicted_key) = state.dir_candidate_cache.keys().next().cloned()
                        else {
                            break;
                        };
                        if let Some(evicted) = state.dir_candidate_cache.remove(&evicted_key) {
                            state.dir_candidate_cache_bytes = state
                                .dir_candidate_cache_bytes
                                .saturating_sub(evicted.estimated_bytes);
                            self.perf.record_dir_cache_eviction();
                        }
                    }
                    state.dir_candidate_cache_bytes = state
                        .dir_candidate_cache_bytes
                        .saturating_add(estimated_bytes);
                    state.dir_candidate_cache.insert(
                        dir_candidate_cache_key(&policy, &rel),
                        CachedDirCandidates {
                            created_at: Instant::now(),
                            estimated_bytes,
                            candidates: candidates.clone(),
                            sources,
                        },
                    );
                } else {
                    self.perf.record_dir_cache_oversize();
                }
                self.perf.record_dir_cache_budget(
                    state.dir_candidate_cache_bytes,
                    state.dir_candidate_cache_byte_budget,
                );
                self.perf
                    .record_dir_cache_peak_entries(state.dir_candidate_cache.len());
            }
            let fh = state.next_handle();
            // 条目数不再额外 +2：readdir 不合成 `.`/`..`（与系统视图一致），统计口径同步。
            let entry_count = candidates.len();
            let entries: Arc<[DirEntry]> = materialize_dir_entries(&mut state, candidates).into();
            add_dir_entry_refs(&mut state, &entries);
            state.dirs.insert(fh, entries);
            break (fh, entry_count);
        };
        self.perf
            .record_dir_scan(scan_ns, lock_wait_ns, retries, entry_count);
        // 不向内核宣告 FOPEN_CACHE_DIR：目录内容会在会话运行中途变化，而内核级目录缓存
        // 没有失效通道。init 侧事后新建覆盖挂载（HyperOS 下载 `.siexternal` 就是这种）时，
        // 早先缓存下来的「bind 出现前的空目录」会让覆盖改写再也回不到视图里——2026-11-18
        // CI 场景 44 实测：改写已命中（`overlay query kind=hit`），应用视图 10 秒仍为空。
        // 用户态仍有 `dir_candidate_cache`（2 秒 TTL + 源签名）承担同一职责，且它随覆盖表
        // 一起失效，语义正确。
        reply.opened(FileHandle(fh), FopenFlags::empty());
    }

    fn readdir(
        &self,
        _req: &Request,
        _ino: INodeNo,
        fh: FileHandle,
        offset: u64,
        mut reply: ReplyDirectory,
    ) {
        let _perf = self.perf.observe(&self.perf.read_calls);
        let handle = fh.into();
        let entries = {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            state.dirs.get(&handle).cloned()
        };
        let Some(entries) = entries else {
            reply.error(Errno::EBADF);
            return;
        };
        for (index, entry) in entries.iter().enumerate().skip(offset as usize) {
            if reply.add(entry.ino, (index + 1) as u64, entry.kind, &entry.name) {
                break;
            }
        }
        reply.ok();
    }

    fn readdirplus(
        &self,
        req: &Request,
        ino: INodeNo,
        fh: FileHandle,
        offset: u64,
        mut reply: ReplyDirectoryPlus,
    ) {
        let _perf = self.perf.observe(&self.perf.read_calls);
        let policy = self.policy_for_read_request(req, Some(ino), None);
        let handle = fh.into();
        let entries = {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            if !state.paths_by_inode.contains_key(&ino.0) {
                reply.error(Errno::ENOENT);
                return;
            }
            let Some(entries) = state.dirs.get(&handle).cloned() else {
                reply.error(Errno::EBADF);
                return;
            };
            entries
        };
        for (index, entry) in entries.iter().enumerate().skip(offset as usize) {
            let Some(backend) = policy.backend_for_relative(&entry.rel, OperationKind::Read) else {
                continue;
            };
            let Ok(attr) = self.visible_attr_for_backend(&policy, entry.ino, &backend) else {
                continue;
            };
            if reply.add(
                entry.ino,
                (index + 1) as u64,
                &entry.name,
                &ENTRY_TTL,
                &attr,
                Generation(0),
            ) {
                break;
            }
        }
        reply.ok();
    }

    fn releasedir(
        &self,
        _req: &Request,
        _ino: INodeNo,
        fh: FileHandle,
        _flags: OpenFlags,
        reply: ReplyEmpty,
    ) {
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        if let Some(entries) = state.dirs.remove(&fh.into()) {
            remove_dir_entry_refs(&mut state, &entries);
        }
        reply.ok();
    }

    fn open(&self, req: &Request, ino: INodeNo, flags: OpenFlags, reply: ReplyOpen) {
        let _perf = self.perf.observe(&self.perf.open_calls);
        let is_create = open_flags_create(flags.0);
        let is_mutation = open_flags_write(flags.0) || is_create;
        let mut policy = if is_mutation {
            self.policy_for_request(req)
        } else {
            self.policy_for_read_request(req, Some(ino), None)
        };
        // 读取类 open 走系统读取者 miss 重试；写入类保持宿主拒绝语义。
        if !is_mutation
            && let Some(rel) = self.path_for_ino(ino)
            && let Some(owner_policy) = self.system_reader_policy_on_miss(req.uid(), &policy, &rel)
        {
            policy = owner_policy;
        }
        // 写入/创建类 open 必须按 Write 解析：Real 直写门控挂在 `OperationKind` 上，
        // 传 Read 会把「读得到的路径」直接开放成可写通道（2026-11-27 issue #21）。
        let operation = if is_mutation {
            OperationKind::Write
        } else {
            OperationKind::Read
        };
        let backend = match self.backend_for_ino(&policy, ino, operation) {
            Ok(backend) => backend,
            Err(errno) => {
                Self::log_unexpected_open_errno(&policy, "", errno);
                reply.error(errno);
                return;
            }
        };
        if backend.is_read_only && is_mutation {
            // policy_fp 是「宿主仍持旧策略」的判定锚点，必须留在非 verbose 日志里；但
            // 只读拒绝由应用重试驱动、量可能很大，且每次都已写入监视记录。前 16 条全记，
            // 之后每 256 条记一条。
            static READ_ONLY_DENY_LOGGED: AtomicU64 = AtomicU64::new(0);
            let seen = READ_ONLY_DENY_LOGGED.fetch_add(1, Ordering::Relaxed) + 1;
            if seen <= 16 || seen.is_multiple_of(256) {
                log::warn!(
                    "fuse open read-only deny pkg={} rel={} policy_fp={:016x} monitor_only={} op={} seen={}",
                    policy.package_name,
                    backend.rel,
                    policy.fingerprint,
                    policy.is_monitor_only,
                    fuse_open_operation_name(flags.0),
                    seen
                );
            }
            policy.emit_monitor_read_only_deny(
                fuse_open_operation_name(flags.0),
                &backend,
                self.requester_attribution(req, &policy).as_ref(),
            );
            reply.error(Errno::EROFS);
            return;
        }
        // 毒化 shm 自愈兜底：内核 dcache 命中时 open 不会先走 lookup，这里补一处
        // 同样的处置。处置成功后仍让本次 open 返回 ENOENT：一来与既有行为一致，
        // 二来强制应用重开一次，重开时命中的是刚补出的 0 字节同名文件。
        // 只读打开不处置（不因读请求删文件）。
        if open_flags_write(flags.0)
            && policy.should_heal_media_sqlite_shm_rel(&backend.rel)
            && heal_poisoned_sqlite_shm_backend(policy.user_id, &backend.rel, &policy.package_name)
        {
            reply.error(Errno::ENOENT);
            return;
        }
        let media_sqlite_userspace_only =
            policy.should_exclude_media_sqlite_passthrough_rel(&backend.rel);
        if media_sqlite_userspace_only {
            if policy.is_full_storage_view() {
                refuse_host_fuse_media_sqlite(policy.as_ref(), &backend.rel, "open");
                reply.error(Errno::EAGAIN);
                return;
            }
            warn_host_fuse_media_sqlite(policy.as_ref(), &backend.rel, "open");
        }
        let mut open_flags = flags.0 | libc::O_CLOEXEC;
        open_flags &= !libc::O_CREAT;
        let (file, public_view) =
            match Self::open_routed_file(&policy, &backend, open_flags, 0, None) {
                Ok(file) => file,
                Err(errno) => {
                    Self::log_unexpected_open_errno(&policy, &backend.rel, errno);
                    reply.error(errno);
                    return;
                }
            };
        let file = Arc::new(file);
        let fh = {
            let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
            let fh = state.next_handle();
            state.files.insert(
                fh,
                OpenFile {
                    ino,
                    public_uid: backend
                        .is_shared_public_backend
                        .then_some(policy.uid.cast_unsigned()),
                    backend: Arc::clone(&backend),
                    file: Arc::clone(&file),
                    backing_key: None,
                },
            );
            fh
        };
        if is_mutation {
            policy.emit_monitor_mutation(
                fuse_open_operation_name(flags.0),
                &backend,
                None,
                self.requester_attribution(req, &policy).as_ref(),
            );
        }
        // SQLite 家族禁止 passthrough：passthrough backing fd 上的 write/ftruncate
        // 绕过宿主直落 f2fs，不更新 FUSE inode 的 size；只排 `-shm` 会让 `.db`/`-wal`
        // 与另一条通道各持一代缓存，SQLite 读到旧 size 后判损坏并删库。
        let passthrough_excluded = public_view
            || media_sqlite_userspace_only
            || policy.should_exclude_passthrough_mmap_log_rel(&backend.rel);
        // 直通 backing 按 (dev, ino) 复用：内核 passthrough 要求同一 FUSE inode
        // 的所有 open 回复复用同一 backing_id，按读写分桶注册第二个 backing 会让
        // open 返回 EIO（Android 17 / kernel 6.12 实测，场景 42 回归）。
        if self.passthrough_enabled.load(Ordering::Relaxed) && !passthrough_excluded {
            match self.backing_for_open_file(fh, &file, || reply.open_backing(&file)) {
                Ok(backing) => {
                    reply.opened_passthrough(FileHandle(fh), FopenFlags::empty(), &backing)
                }
                Err(error) => {
                    self.passthrough_enabled.store(false, Ordering::Relaxed);
                    log::debug!(
                        "fuse passthrough disabled after backing open failure pkg={} rel={} err={}",
                        policy.package_name,
                        backend.rel,
                        error
                    );
                    reply.opened(FileHandle(fh), self.file_open_flags());
                }
            }
        } else {
            reply.opened(FileHandle(fh), self.file_open_flags());
        }
    }

    fn read(
        &self,
        _req: &Request,
        _ino: INodeNo,
        fh: FileHandle,
        offset: u64,
        size: u32,
        _flags: OpenFlags,
        _lock_owner: Option<fuser::LockOwner>,
        reply: ReplyData,
    ) {
        let _perf = self.perf.observe(&self.perf.read_calls);
        let file = {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            let Some(open_file) = state.files.get(&fh.into()) else {
                reply.error(Errno::EBADF);
                return;
            };
            Arc::clone(&open_file.file)
        };
        // 内核只会按协商出的 max_pages 发 READ；不能在这里按内部缓冲上限截断。
        // 关闭 writeback 时，任何短于请求长度的应答都会被内核当作 EOF 并缩小
        // i_size，已有 mmap 之后的页面访问会造成 SIGBUS（Issue #28）。
        let requested = size as usize;
        FUSE_READ_BUFFER.with(|buffer| {
            let mut buffer = buffer.borrow_mut();
            let reused = buffer.capacity() >= requested;
            buffer.resize(requested, 0);
            match read_full_at(&file, &mut buffer, offset) {
                Ok(n) => {
                    self.perf.record_read_buffer(n, reused);
                    reply.data(&buffer[..n]);
                }
                Err(error) => {
                    // 采样错误探针：writeback 模式下内核 write_begin 的读改写失败
                    // 会以「应用侧 pwrite 短写」呈现，这里唯一能看到失败根因。
                    static READ_ERROR_LOGGED: AtomicU64 = AtomicU64::new(0);
                    let seen = READ_ERROR_LOGGED.fetch_add(1, Ordering::Relaxed) + 1;
                    if seen <= 32 || seen.is_multiple_of(1024) {
                        log::warn!(
                            "fuse read error count={} offset={offset} requested={requested} errno={}",
                            seen,
                            error.raw_os_error().unwrap_or(-1)
                        );
                    }
                    reply.error(errno_from_io(error));
                }
            }
        });
    }

    fn write(
        &self,
        req: &Request,
        ino: INodeNo,
        fh: FileHandle,
        offset: u64,
        data: &[u8],
        _write_flags: WriteFlags,
        _flags: OpenFlags,
        _lock_owner: Option<fuser::LockOwner>,
        reply: ReplyWrite,
    ) {
        let _perf = self.perf.observe(&self.perf.write_calls);
        let policy = self.policy_for_request(req);
        let file = {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            let Some(open_file) = state.files.get(&fh.into()) else {
                reply.error(Errno::EBADF);
                return;
            };
            if open_file.backend.is_read_only {
                let rel = open_file.backend.rel.clone();
                drop(state);
                if let Some(backend) = policy.backend_for_relative(&rel, OperationKind::Write) {
                    policy.emit_monitor_read_only_deny(
                        "write",
                        &backend,
                        self.requester_attribution(req, &policy).as_ref(),
                    );
                }
                reply.error(Errno::EROFS);
                return;
            }
            Arc::clone(&open_file.file)
        };
        let write_started = std::time::Instant::now();
        match write_full_at(&file, data, offset) {
            Ok(n) => {
                let elapsed = write_started.elapsed();
                if elapsed.as_millis() >= 2 {
                    // 慢写探针：定位大块回写在 handler 侧的真实耗时（debug 级）。
                    log::debug!(
                        "fuse write slow us={} bytes={offset}+{}",
                        elapsed.as_micros(),
                        data.len()
                    );
                }
                // 监视关闭时跳过 ino→路径解析与规则匹配：这是写入热路径上唯一的
                // 额外查找链，monitor 关闭时 emit_monitor_mutation 必然早退。
                if policy.is_file_monitor_enabled
                    && let Some(backend) = self
                        .path_for_ino(ino)
                        .and_then(|rel| policy.backend_for_relative(&rel, OperationKind::Write))
                {
                    policy.emit_monitor_mutation(
                        "write",
                        &backend,
                        None,
                        self.requester_attribution(req, &policy).as_ref(),
                    );
                }
                reply.written(n as u32);
            }
            Err(error) => reply.error(errno_from_io(error)),
        }
    }

    fn release(
        &self,
        _req: &Request,
        _ino: INodeNo,
        fh: FileHandle,
        _flags: OpenFlags,
        _lock_owner: Option<fuser::LockOwner>,
        _flush: bool,
        reply: ReplyEmpty,
    ) {
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        if let Some(open_file) = state.files.remove(&fh.into())
            && let Some(key) = open_file.backing_key
            && let Some(backing) = state.backings.get_mut(&key)
        {
            backing.handles -= 1;
            if backing.handles == 0 {
                state.backings.remove(&key);
            }
        }
        reply.ok();
    }

    fn flush(
        &self,
        _req: &Request,
        _ino: INodeNo,
        fh: FileHandle,
        _lock_owner: LockOwner,
        reply: ReplyEmpty,
    ) {
        let state = self.state.read().unwrap_or_else(|err| err.into_inner());
        if state.files.contains_key(&fh.into()) {
            reply.ok();
        } else {
            reply.error(Errno::EBADF);
        }
    }

    fn fsync(
        &self,
        _req: &Request,
        _ino: INodeNo,
        fh: FileHandle,
        datasync: bool,
        reply: ReplyEmpty,
    ) {
        let file = {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            let Some(open_file) = state.files.get(&fh.into()) else {
                reply.error(Errno::EBADF);
                return;
            };
            Arc::clone(&open_file.file)
        };
        let result = if datasync {
            file.sync_data()
        } else {
            file.sync_all()
        };
        match result {
            Ok(()) => reply.ok(),
            Err(error) => reply.error(errno_from_io(error)),
        }
    }

    fn copy_file_range(
        &self,
        req: &Request,
        _ino_in: INodeNo,
        fh_in: FileHandle,
        offset_in: u64,
        _ino_out: INodeNo,
        fh_out: FileHandle,
        offset_out: u64,
        len: u64,
        flags: CopyFileRangeFlags,
        reply: ReplyWrite,
    ) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        let policy = self.policy_for_request(req);
        if !flags.is_empty() {
            reply.error(Errno::EINVAL);
            return;
        }
        let Some(mut input_offset) = libc::off_t::try_from(offset_in).ok() else {
            reply.error(Errno::EINVAL);
            return;
        };
        let Some(mut output_offset) = libc::off_t::try_from(offset_out).ok() else {
            reply.error(Errno::EINVAL);
            return;
        };
        let (input, output, output_read_only, output_rel) = {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            let Some(input) = state.files.get(&fh_in.into()) else {
                reply.error(Errno::EBADF);
                return;
            };
            let Some(output) = state.files.get(&fh_out.into()) else {
                reply.error(Errno::EBADF);
                return;
            };
            (
                Arc::clone(&input.file),
                Arc::clone(&output.file),
                output.backend.is_read_only,
                output.backend.rel.clone(),
            )
        };
        if output_read_only {
            if let Some(backend) = policy.backend_for_relative(&output_rel, OperationKind::Write) {
                policy.emit_monitor_read_only_deny(
                    "copy_file_range",
                    &backend,
                    self.requester_attribution(req, &policy).as_ref(),
                );
            }
            reply.error(Errno::EROFS);
            return;
        }
        let copy_len = len.min(usize::MAX as u64) as usize;
        // SAFETY: 两个文件描述符均来自状态表中的活动 Arc<File>，offset 指针指向本地可写值，长度和 flags 已完成边界校验。
        let copied = unsafe {
            libc::syscall(
                libc::SYS_copy_file_range,
                input.as_raw_fd(),
                &raw mut input_offset,
                output.as_raw_fd(),
                &raw mut output_offset,
                copy_len,
                0u32,
            )
        };
        if copied >= 0 {
            reply.written(copied as u32);
        } else {
            reply.error(errno_from_code(last_errno()));
        }
    }

    fn fallocate(
        &self,
        _req: &Request,
        _ino: INodeNo,
        fh: FileHandle,
        offset: u64,
        length: u64,
        mode: i32,
        reply: ReplyEmpty,
    ) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        // 原生 MP FUSE 支持 fallocate（MPEG4Writer 录制预分配依赖它，真机 2026-10-20
        // 实证：缺失时返回 EOPNOTSUPP，写入方降级为无预分配路径）。这里透传到后端
        // fd，与原生语义对齐。
        let file = {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            let Some(open_file) = state.files.get(&fh.into()) else {
                reply.error(Errno::EBADF);
                return;
            };
            if open_file.backend.is_read_only {
                reply.error(Errno::EBADF);
                return;
            }
            Arc::clone(&open_file.file)
        };
        let Some(offset) = libc::off_t::try_from(offset).ok() else {
            reply.error(Errno::EINVAL);
            return;
        };
        let Some(length) = libc::off_t::try_from(length).ok() else {
            reply.error(Errno::EINVAL);
            return;
        };
        // SAFETY: file 的 RawFd 在调用期间有效；fallocate 仅按 (offset, length) 操作空间分配。
        let ret = unsafe { libc::fallocate(file.as_raw_fd(), mode, offset, length) };
        if ret == 0 {
            reply.ok();
        } else {
            reply.error(errno_from_code(last_errno()));
        }
    }

    fn symlink(
        &self,
        req: &Request,
        parent: INodeNo,
        link_name: &OsStr,
        target: &Path,
        reply: ReplyEntry,
    ) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        let NewEntryRoute {
            policy,
            rel,
            backend,
        } = match self.route_new_entry(req, parent, link_name, "symlink") {
            Ok(route) => route,
            Err(errno) => {
                Self::log_new_entry_errno(&self.policy_for_request(req), link_name, errno);
                reply.error(errno);
                return;
            }
        };
        let target_bytes = target.as_os_str().as_bytes();
        let Ok(c_target) = std::ffi::CString::new(target_bytes) else {
            reply.error(Errno::EINVAL);
            return;
        };
        let staged = match StagedEntry::new(&backend.path) {
            Ok(staged) => staged,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        let c_path = match cstring_path(staged.path()) {
            Ok(path) => path,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        // SAFETY: 两个 CString 在调用期间存活且以 NUL 结尾，symlink 只读取不写入。
        let ret = unsafe { libc::symlink(c_target.as_ptr(), c_path.as_ptr()) };
        if ret != 0 {
            reply.error(errno_from_code(last_errno()));
            return;
        }
        let metadata = create_metadata(
            req.uid(),
            req.gid(),
            policy.uid.cast_unsigned(),
            0o777,
            backend.is_shared_public_backend,
            backend.is_app_private_backend,
            false,
        );
        if let Err(errno) = apply_create_metadata(staged.path(), metadata) {
            reply.error(errno);
            return;
        }
        if let Err(errno) = staged.publish(&backend.path) {
            reply.error(errno);
            return;
        }
        self.invalidate_dir_candidate_cache();
        let ino = {
            let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
            let ino = Self::ino_for_path_locked(&mut state, &rel);
            // 同 create：登记属主供跨进程 fstat 回退。
            Self::remember_policy_for_inode_locked(&mut state, ino, &rel, &policy);
            Self::add_lookup_locked(&mut state, ino);
            ino
        };
        match self.visible_attr_for_backend(&policy, ino, &backend) {
            Ok(attr) => reply.entry(&ENTRY_TTL, &attr, Generation(0)),
            Err(errno) => {
                let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
                Self::remove_lookup_locked(&mut state, ino, 1);
                reply.error(errno);
            }
        }
    }

    fn getxattr(&self, req: &Request, ino: INodeNo, name: &OsStr, size: u32, reply: ReplyXattr) {
        let policy = self.policy_for_fd_stat_or_request(req, ino);
        let outcome =
            self.with_backend_for_xattr(&policy, ino, OperationKind::Read, "getxattr", |c_path| {
                let Ok(c_name) = std::ffi::CString::new(name.as_bytes()) else {
                    return Err(Errno::EINVAL);
                };
                // SAFETY: c_path/c_name 在调用期间存活且以 NUL 结尾；首查长度，空缓冲合法。
                let needed = unsafe {
                    libc::lgetxattr(c_path.as_ptr(), c_name.as_ptr(), std::ptr::null_mut(), 0)
                };
                if needed < 0 {
                    return Err(errno_from_code(last_errno()));
                }
                if size == 0 {
                    return Ok(XattrOutcome::Size(needed as u32));
                }
                if (needed as u64) > u64::from(size) {
                    return Err(Errno::ERANGE);
                }
                let mut buffer = vec![0u8; needed.cast_unsigned()];
                // SAFETY: buffer 长度即上面查得的 needed，lgetxattr 只写入 buffer 范围内。
                let written = unsafe {
                    libc::lgetxattr(
                        c_path.as_ptr(),
                        c_name.as_ptr(),
                        buffer.as_mut_ptr().cast::<libc::c_void>(),
                        buffer.len(),
                    )
                };
                if written < 0 {
                    return Err(errno_from_code(last_errno()));
                }
                buffer.truncate(written.cast_unsigned());
                Ok(XattrOutcome::Data(buffer))
            });
        match outcome {
            Ok(XattrOutcome::Size(value)) => reply.size(value),
            Ok(XattrOutcome::Data(bytes)) => reply.data(&bytes),
            Err(errno) => reply.error(errno),
        }
    }

    fn setxattr(
        &self,
        req: &Request,
        ino: INodeNo,
        name: &OsStr,
        value: &[u8],
        flags: i32,
        position: u32,
        reply: ReplyEmpty,
    ) {
        if position != 0 {
            // position 仅 pwritev 风格的 resource fork 语义使用，Linux 上恒为 0。
            reply.error(Errno::EINVAL);
            return;
        }
        let policy = self.policy_for_fd_stat_or_request(req, ino);
        let outcome =
            self.with_backend_for_xattr(&policy, ino, OperationKind::Write, "setxattr", |c_path| {
                let Ok(c_name) = std::ffi::CString::new(name.as_bytes()) else {
                    return Err(Errno::EINVAL);
                };
                // SAFETY: c_path/c_name 存活且以 NUL 结尾；value 为调用方传入的只读缓冲。
                let ret = unsafe {
                    libc::lsetxattr(
                        c_path.as_ptr(),
                        c_name.as_ptr(),
                        value.as_ptr().cast::<libc::c_void>(),
                        value.len(),
                        flags,
                    )
                };
                if ret == 0 {
                    Ok(XattrOutcome::Data(Vec::new()))
                } else {
                    Err(errno_from_code(last_errno()))
                }
            });
        match outcome {
            Ok(_) => reply.ok(),
            Err(errno) => reply.error(errno),
        }
    }

    fn listxattr(&self, req: &Request, ino: INodeNo, size: u32, reply: ReplyXattr) {
        let policy = self.policy_for_fd_stat_or_request(req, ino);
        let outcome =
            self.with_backend_for_xattr(&policy, ino, OperationKind::Read, "listxattr", |c_path| {
                // SAFETY: c_path 存活且以 NUL 结尾；首查长度，空缓冲合法。
                let needed = unsafe { libc::llistxattr(c_path.as_ptr(), std::ptr::null_mut(), 0) };
                if needed < 0 {
                    return Err(errno_from_code(last_errno()));
                }
                if size == 0 {
                    return Ok(XattrOutcome::Size(needed as u32));
                }
                if (needed as u64) > u64::from(size) {
                    return Err(Errno::ERANGE);
                }
                let mut buffer = vec![0u8; needed.cast_unsigned()];
                // SAFETY: buffer 长度即上面查得的 needed，llistxattr 只写入 buffer 范围内。
                let written = unsafe {
                    libc::llistxattr(
                        c_path.as_ptr(),
                        buffer.as_mut_ptr().cast::<libc::c_char>(),
                        buffer.len(),
                    )
                };
                if written < 0 {
                    return Err(errno_from_code(last_errno()));
                }
                buffer.truncate(written.cast_unsigned());
                Ok(XattrOutcome::Data(buffer))
            });
        match outcome {
            Ok(XattrOutcome::Size(value)) => reply.size(value),
            Ok(XattrOutcome::Data(bytes)) => reply.data(&bytes),
            Err(errno) => reply.error(errno),
        }
    }

    fn removexattr(&self, req: &Request, ino: INodeNo, name: &OsStr, reply: ReplyEmpty) {
        let policy = self.policy_for_fd_stat_or_request(req, ino);
        let outcome = self.with_backend_for_xattr(
            &policy,
            ino,
            OperationKind::Write,
            "removexattr",
            |c_path| {
                let Ok(c_name) = std::ffi::CString::new(name.as_bytes()) else {
                    return Err(Errno::EINVAL);
                };
                // SAFETY: c_path/c_name 存活且以 NUL 结尾，lremovexattr 只读取。
                let ret = unsafe { libc::lremovexattr(c_path.as_ptr(), c_name.as_ptr()) };
                if ret == 0 {
                    Ok(XattrOutcome::Data(Vec::new()))
                } else {
                    Err(errno_from_code(last_errno()))
                }
            },
        );
        match outcome {
            Ok(_) => reply.ok(),
            Err(errno) => reply.error(errno),
        }
    }

    fn lseek(
        &self,
        _req: &Request,
        _ino: INodeNo,
        fh: FileHandle,
        offset: i64,
        whence: i32,
        reply: ReplyLseek,
    ) {
        let file = {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            if let Some(file) = state.files.get(&fh.into()) {
                Arc::clone(&file.file)
            } else {
                reply.error(Errno::EBADF);
                return;
            }
        };
        // 内核仅对 SEEK_HOLE/SEEK_DATA 下发 FUSE lseek（普通定位在页缓存层完成）。
        // 后端文件非稀疏语义：DATA 返回起始偏移，HOLE 返回文件尾（EOF 处的洞）。
        let size = match file.metadata() {
            Ok(metadata) => metadata.len().cast_signed(),
            Err(error) => {
                reply.error(errno_from_io(error));
                return;
            }
        };
        match whence {
            libc::SEEK_DATA => {
                if offset >= size {
                    reply.error(Errno::ENXIO);
                } else {
                    reply.offset(offset.max(0));
                }
            }
            libc::SEEK_HOLE => {
                if offset >= size {
                    reply.error(Errno::ENXIO);
                } else {
                    reply.offset(size);
                }
            }
            _ => reply.error(Errno::EINVAL),
        }
    }

    fn create(
        &self,
        req: &Request,
        parent: INodeNo,
        name: &OsStr,
        mode: u32,
        umask: u32,
        flags: i32,
        reply: ReplyCreate,
    ) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        let NewEntryRoute {
            policy,
            rel,
            backend,
        } = match self.route_new_entry(req, parent, name, "create") {
            Ok(route) => route,
            Err(errno) => {
                Self::log_new_entry_errno(&self.policy_for_request(req), name, errno);
                reply.error(errno);
                return;
            }
        };
        let create_mode = mode & !umask;
        let metadata = create_metadata(
            req.uid(),
            req.gid(),
            policy.uid.cast_unsigned(),
            create_mode,
            backend.is_shared_public_backend,
            backend.is_app_private_backend,
            false,
        );
        let media_sqlite_userspace_only =
            policy.should_exclude_media_sqlite_passthrough_rel(&backend.rel);
        if media_sqlite_userspace_only {
            if policy.is_full_storage_view() {
                refuse_host_fuse_media_sqlite(policy.as_ref(), &backend.rel, "create");
                reply.error(Errno::EAGAIN);
                return;
            }
            warn_host_fuse_media_sqlite(policy.as_ref(), &backend.rel, "create");
        }
        let (file, public_view) = match Self::open_routed_file(
            &policy,
            &backend,
            flags | libc::O_CREAT | libc::O_CLOEXEC,
            create_mode,
            Some(metadata),
        ) {
            Ok(file) => file,
            Err(errno) => {
                // O_EXCL 撞已有文件、父目录缺失、权限拒绝都是应用可预期的结果，只在
                // verbose 下留痕；其余错误罕见且有排查价值，按「前 16 条 + 每 256 条」采样。
                let errno_value = i32::from(errno);
                if matches!(errno_value, libc::EEXIST | libc::ENOENT | libc::EACCES) {
                    log::debug!(
                        "fuse create backend open failed rel={} backend={} errno={:?}",
                        rel,
                        backend.path.display(),
                        errno
                    );
                } else {
                    static CREATE_OPEN_FAILED_LOGGED: AtomicU64 = AtomicU64::new(0);
                    let seen = CREATE_OPEN_FAILED_LOGGED.fetch_add(1, Ordering::Relaxed) + 1;
                    if seen <= 16 || seen.is_multiple_of(256) {
                        log::warn!(
                            "fuse create backend open failed rel={} backend={} errno={:?} seen={}",
                            rel,
                            backend.path.display(),
                            errno,
                            seen
                        );
                    }
                }
                reply.error(errno);
                return;
            }
        };
        self.invalidate_dir_candidate_cache();
        let ino = {
            let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
            let ino = Self::ino_for_path_locked(&mut state, &rel);
            // 登记属主：该文件 fd 经 binder 跨进程后，fstat（GETATTR 带 fh）
            // 需要回退到创建者策略而不是按请求者 uid 重路由。
            Self::remember_policy_for_inode_locked(&mut state, ino, &rel, &policy);
            Self::add_lookup_locked(&mut state, ino);
            ino
        };
        let attr = match if public_view {
            super::public_view::metadata(&policy, &backend)
                .map(|metadata| {
                    let mut attr = file_attr_from_metadata(ino, metadata);
                    // 公共后端对外展示属主按策略 uid 归一（与 `attr_for_backend` /
                    // `OpenFile::attr` 同口径）；create 响应直接取系统视图 metadata，
                    // 不归一会出现 create 返回 MP uid、后续 stat 返回应用 uid 的分裂。
                    if backend.is_shared_public_backend {
                        attr.uid = policy.uid.cast_unsigned();
                        attr.gid = MEDIA_RW_GID;
                    }
                    attr
                })
                .map_err(errno_from_io)
        } else {
            self.attr_for_backend(&policy, ino, &backend)
        } {
            Ok(attr) => attr,
            Err(errno) => {
                let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
                Self::remove_lookup_locked(&mut state, ino, 1);
                reply.error(errno);
                return;
            }
        };
        let backend = Arc::new(backend);
        let file = Arc::new(file);
        let fh = {
            let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
            let fh = state.next_handle();
            state.files.insert(
                fh,
                OpenFile {
                    ino,
                    public_uid: backend
                        .is_shared_public_backend
                        .then_some(policy.uid.cast_unsigned()),
                    backend: Arc::clone(&backend),
                    file: Arc::clone(&file),
                    backing_key: None,
                },
            );
            state.clear_dir_candidate_cache();
            fh
        };
        policy.emit_monitor_create(&backend, self.requester_attribution(req, &policy).as_ref());
        // 与 open 同理：新建的 SQLite 主库/边车也不得给 passthrough backing，否则
        // 首个写操作就把 inode 交回内核直通，另一条通道再次读到旧 size。
        let passthrough_excluded = public_view
            || media_sqlite_userspace_only
            || policy.should_exclude_passthrough_mmap_log_rel(&backend.rel);
        // 与 open 同理：backing 按 (dev, ino) 复用，不能按读写意图分桶注册第二个
        // backing——内核 passthrough 对同一 inode 多 backing 直接回 EIO。
        if self.passthrough_enabled.load(Ordering::Relaxed) && !passthrough_excluded {
            match self.backing_for_open_file(fh, &file, || reply.open_backing(&file)) {
                Ok(backing) => {
                    reply.created_passthrough(
                        &ATTR_TTL,
                        &attr,
                        Generation(0),
                        FileHandle(fh),
                        self.file_open_flags(),
                        &backing,
                    );
                }
                Err(error) => {
                    self.passthrough_enabled.store(false, Ordering::Relaxed);
                    log::debug!(
                        "fuse passthrough disabled after backing create failure pkg={} rel={} err={}",
                        policy.package_name,
                        backend.rel,
                        error
                    );
                    reply.created(
                        &ATTR_TTL,
                        &attr,
                        Generation(0),
                        FileHandle(fh),
                        self.file_open_flags(),
                    );
                }
            }
        } else {
            reply.created(
                &ATTR_TTL,
                &attr,
                Generation(0),
                FileHandle(fh),
                self.file_open_flags(),
            );
        }
    }

    fn mknod(
        &self,
        req: &Request,
        parent: INodeNo,
        name: &OsStr,
        mode: u32,
        umask: u32,
        _rdev: u32,
        reply: ReplyEntry,
    ) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        let file_type = mode & libc::S_IFMT;
        if file_type != 0 && file_type != libc::S_IFREG {
            reply.error(Errno::EPERM);
            return;
        }
        let NewEntryRoute {
            policy,
            rel,
            backend,
        } = match self.route_new_entry(req, parent, name, "mknod") {
            Ok(route) => route,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        let create_mode = mode & !libc::S_IFMT & !umask;
        if policy.uses_public_view(&backend) {
            // 同一系统视图语义：普通文件 mknod 也由系统 FUSE 落盘并派生属主/mode。
            if let Err(error) = super::public_view::open(
                &policy,
                &backend,
                libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL | libc::O_CLOEXEC,
                create_mode,
            ) {
                let errno = errno_from_io(error);
                Self::log_unexpected_open_errno(&policy, &backend.rel, errno);
                reply.error(errno);
                return;
            }
            self.invalidate_dir_candidate_cache();
            policy.emit_monitor_create(&backend, self.requester_attribution(req, &policy).as_ref());
            self.reply_entry_for_rel(req.uid(), &policy, &rel, reply);
            return;
        }
        let staged = match StagedEntry::new(&backend.path) {
            Ok(staged) => staged,
            Err(errno) => {
                Self::log_unexpected_open_errno(&policy, &backend.rel, errno);
                reply.error(errno);
                return;
            }
        };
        let file = match Self::open_backend_file(
            staged.path(),
            libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL,
            create_mode,
        ) {
            Ok(file) => file,
            Err(errno) => {
                Self::log_unexpected_open_errno(&policy, &backend.rel, errno);
                reply.error(errno);
                return;
            }
        };
        let metadata = create_metadata(
            req.uid(),
            req.gid(),
            policy.uid.cast_unsigned(),
            create_mode,
            backend.is_shared_public_backend,
            backend.is_app_private_backend,
            false,
        );
        if let Err(errno) = apply_create_metadata(staged.path(), metadata) {
            reply.error(errno);
            return;
        }
        drop(file);
        if let Err(errno) = staged.publish(&backend.path) {
            reply.error(errno);
            return;
        }
        self.invalidate_dir_candidate_cache();
        let ino = {
            let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
            let ino = Self::ino_for_path_locked(&mut state, &rel);
            // 同 create：登记属主供跨进程 fstat 回退。
            Self::remember_policy_for_inode_locked(&mut state, ino, &rel, &policy);
            Self::add_lookup_locked(&mut state, ino);
            ino
        };
        match self.attr_for_backend(&policy, ino, &backend) {
            Ok(attr) => {
                policy.emit_monitor_create(
                    &backend,
                    self.requester_attribution(req, &policy).as_ref(),
                );
                reply.entry(&ENTRY_TTL, &attr, Generation(0));
            }
            Err(errno) => {
                let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
                Self::remove_lookup_locked(&mut state, ino, 1);
                reply.error(errno);
            }
        }
    }

    fn mkdir(
        &self,
        req: &Request,
        parent: INodeNo,
        name: &OsStr,
        mode: u32,
        umask: u32,
        reply: ReplyEntry,
    ) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        let NewEntryRoute {
            policy,
            rel,
            backend,
        } = match self.route_new_entry(req, parent, name, "mkdir") {
            Ok(route) => route,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        let mode = mode & !umask;
        if policy.uses_public_view(&backend) {
            let public_mode = adjust_metadata_mode(
                mode,
                backend.is_shared_public_backend,
                backend.is_app_private_backend,
                true,
            );
            if let Err(error) = super::public_view::mkdir(&policy, &backend, public_mode) {
                reply.error(errno_from_io(error));
                return;
            }
            self.invalidate_dir_candidate_cache();
            policy.emit_monitor_create(&backend, self.requester_attribution(req, &policy).as_ref());
            self.reply_entry_for_rel(req.uid(), &policy, &rel, reply);
            return;
        }
        let staged = match StagedEntry::new(&backend.path) {
            Ok(staged) => staged,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        if let Err(error) = std::fs::create_dir(staged.path()) {
            reply.error(errno_from_io(error));
            return;
        }
        let metadata = create_metadata(
            req.uid(),
            req.gid(),
            policy.uid.cast_unsigned(),
            mode,
            backend.is_shared_public_backend,
            backend.is_app_private_backend,
            true,
        );
        if let Err(errno) = apply_create_metadata(staged.path(), metadata) {
            reply.error(errno);
            return;
        }
        if let Err(errno) = staged.publish(&backend.path) {
            reply.error(errno);
            return;
        }
        self.invalidate_dir_candidate_cache();
        policy.emit_monitor_create(&backend, self.requester_attribution(req, &policy).as_ref());
        self.reply_entry_for_rel(req.uid(), &policy, &rel, reply);
    }

    fn unlink(&self, req: &Request, parent: INodeNo, name: &OsStr, reply: ReplyEmpty) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        let policy = self.policy_for_request(req);
        self.remove_child(
            &policy,
            parent,
            name,
            false,
            self.requester_attribution(req, &policy).as_ref(),
            reply,
        );
    }

    fn rmdir(&self, req: &Request, parent: INodeNo, name: &OsStr, reply: ReplyEmpty) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        let policy = self.policy_for_request(req);
        self.remove_child(
            &policy,
            parent,
            name,
            true,
            self.requester_attribution(req, &policy).as_ref(),
            reply,
        );
    }

    fn rename(
        &self,
        req: &Request,
        parent: INodeNo,
        name: &OsStr,
        newparent: INodeNo,
        newname: &OsStr,
        flags: RenameFlags,
        reply: ReplyEmpty,
    ) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        let policy = self.policy_for_request(req);
        let rename_flags = flags.bits();
        let rename_noreplace_flag = libc::RENAME_NOREPLACE as u32;
        if rename_flags & !rename_noreplace_flag != 0 {
            reply.error(Errno::EINVAL);
            return;
        }
        let Some(parent_rel) = self.path_for_ino(parent) else {
            reply.error(Errno::ENOENT);
            return;
        };
        let Some(new_parent_rel) = self.path_for_ino(newparent) else {
            reply.error(Errno::ENOENT);
            return;
        };
        let old_rel = match Self::child_rel(&parent_rel, name) {
            Ok(rel) => rel,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        let new_rel = match Self::child_rel(&new_parent_rel, newname) {
            Ok(rel) => rel,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        let old_backend = match self.backend_for_relative(&policy, &old_rel, OperationKind::Write) {
            Ok(backend) => backend,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        let new_backend = match self.backend_for_relative(&policy, &new_rel, OperationKind::Write) {
            Ok(backend) => backend,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        if old_backend.is_read_only || new_backend.is_read_only {
            let record_backend = if new_backend.is_read_only {
                &new_backend
            } else {
                &old_backend
            };
            policy.emit_monitor_read_only_deny_with_from(
                "rename",
                record_backend,
                Some(&old_backend),
                libc::EROFS,
                self.requester_attribution(req, &policy).as_ref(),
            );
            reply.error(Errno::EROFS);
            return;
        }
        if let Err(errno) = self.ensure_parent_for_backend(&policy, &new_backend) {
            reply.error(errno);
            return;
        }
        // 重命名既可能把临时文件首次落到目标路径，也可能覆盖已有目标。即使用户过滤了
        // `rename*`，目标文件本身仍应留下可检索的创建/更新记录；否则下载器常见的
        // “临时文件 -> 最终文件”提交动作会让最终文件在监视页完全消失。
        let destination_existed = std::fs::symlink_metadata(&new_backend.path).is_ok();
        let public = policy.uses_public_view(&old_backend) && policy.uses_public_view(&new_backend);
        let result = if public {
            super::public_view::rename(
                &policy,
                &old_backend,
                &new_backend,
                rename_flags & rename_noreplace_flag != 0,
            )
            .map_err(errno_from_io)
        } else if rename_flags & rename_noreplace_flag != 0 {
            rename_noreplace(&old_backend.path, &new_backend.path)
        } else {
            std::fs::rename(&old_backend.path, &new_backend.path).map_err(errno_from_io)
        };
        match result {
            Ok(()) => {
                // 系统创建的文件必须保留原属主，改成 media_rw 后 MP 截断时无法更新时间戳。
                if !public {
                    fix_existing_path_metadata(
                        &new_backend.path,
                        policy.uid,
                        new_backend.is_shared_public_backend,
                    );
                }
                let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
                remap_inode_path(&mut state, &old_rel, &new_rel);
                state.clear_dir_candidate_cache();
                drop(state);
                policy.emit_monitor_mutation(
                    if destination_existed {
                        "write"
                    } else {
                        "create"
                    },
                    &new_backend,
                    Some(&old_backend),
                    self.requester_attribution(req, &policy).as_ref(),
                );
                policy.emit_monitor_mutation(
                    "rename",
                    &new_backend,
                    Some(&old_backend),
                    self.requester_attribution(req, &policy).as_ref(),
                );
                reply.ok();
            }
            Err(errno) => reply.error(errno),
        }
    }

    fn setattr(
        &self,
        req: &Request,
        ino: INodeNo,
        mode: Option<u32>,
        uid: Option<u32>,
        gid: Option<u32>,
        size: Option<u64>,
        atime: Option<TimeOrNow>,
        mtime: Option<TimeOrNow>,
        _ctime: Option<SystemTime>,
        fh: Option<FileHandle>,
        _crtime: Option<SystemTime>,
        _chgtime: Option<SystemTime>,
        _bkuptime: Option<SystemTime>,
        _flags: Option<fuser::BsdFileFlags>,
        reply: ReplyAttr,
    ) {
        let _perf = self.perf.observe(&self.perf.mutation_calls);
        let mut policy = self.policy_for_request(req);
        // ftruncate/fchmod 等经跨进程 fd 到达时同样不能按请求者 uid 重路由
        // （fstat 同理，见 getattr 的属主回退注释）。
        if let Some(owner_policy) = self.inode_owner_policy_for_fd_stat(ino, req.uid()) {
            policy = owner_policy;
        }
        let open_file = if fh.is_some() || self.path_for_ino(ino).is_none() {
            self.open_file_for_inode(ino, fh)
        } else {
            None
        };
        // setattr 全是变更语义（chmod/chown/truncate/utimens），按 Write 解析以让 Real
        // 直写门控生效：以 Read 解析会让「读得到的真实路径」获得改属性能力。
        let backend = match self
            .backend_for_ino(&policy, ino, OperationKind::Write)
            .or_else(|errno| {
                if errno.code() == libc::ENOENT {
                    open_file
                        .as_ref()
                        .map(|file| Arc::clone(&file.backend))
                        .ok_or(errno)
                } else {
                    Err(errno)
                }
            }) {
            Ok(backend) => backend,
            Err(errno) => {
                let rel = self.path_for_ino(ino);
                self.log_reply_error("setattr", req.uid(), rel.as_deref(), errno);
                reply.error(errno);
                return;
            }
        };
        if backend.is_read_only
            && (mode.is_some()
                || uid.is_some()
                || gid.is_some()
                || size.is_some()
                || atime.is_some()
                || mtime.is_some())
        {
            policy.emit_monitor_read_only_deny(
                fuse_setattr_operation_name(
                    mode.is_some(),
                    uid.is_some(),
                    gid.is_some(),
                    size.is_some(),
                    atime.is_some(),
                    mtime.is_some(),
                ),
                &backend,
                self.requester_attribution(req, &policy).as_ref(),
            );
            reply.error(Errno::EROFS);
            return;
        }
        let public_view = policy.uses_public_view(&backend);

        // 经 proc fd 跟随已打开的 inode，避免覆盖/删除后误改同名新文件。
        let fd_path = open_file.as_ref().map(|file| {
            std::path::PathBuf::from(format!("/proc/self/fd/{}", file.file.as_raw_fd()))
        });
        let path = fd_path.as_deref().unwrap_or(&backend.path);
        if let Some(mode) = mode {
            let mode = adjust_metadata_mode(
                mode,
                backend.is_shared_public_backend,
                backend.is_app_private_backend,
                path.is_dir(),
            );
            let result = match (public_view, open_file.as_ref()) {
                (true, Some(open)) => {
                    super::public_view::chmod_fd(&open.file, mode).map_err(errno_from_io)
                }
                (true, None) => {
                    super::public_view::chmod(&policy, &backend, mode).map_err(errno_from_io)
                }
                (false, _) => chmod_path(path, mode),
            };
            if let Err(errno) = result {
                reply.error(errno);
                return;
            }
        }
        if uid.is_some() || gid.is_some() {
            let uid = if backend.is_shared_public_backend {
                MEDIA_RW_UID
            } else {
                uid.unwrap_or(u32::MAX)
            };
            let gid = if backend.is_shared_public_backend {
                MEDIA_RW_GID
            } else {
                gid.unwrap_or(u32::MAX)
            };
            let result = match (public_view, open_file.as_ref()) {
                (true, Some(open)) => {
                    super::public_view::chown_fd(&open.file, uid, gid).map_err(errno_from_io)
                }
                (true, None) => {
                    super::public_view::chown(&policy, &backend, uid, gid).map_err(errno_from_io)
                }
                (false, _) => chown_path(path, uid, gid),
            };
            if let Err(errno) = result {
                reply.error(errno);
                return;
            }
        }
        let size = size.map(|requested| {
            let file_name = backend.rel.rsplit('/').next().unwrap_or(&backend.rel);
            let is_sqlite_shm = file_name.len() > "-shm".len()
                && file_name.to_ascii_lowercase().ends_with("-shm")
                && paths::is_sqlite_database_or_sidecar_path(&backend.rel);
            if is_sqlite_shm && requested > 0 && requested < SQLITE_SHM_MIN_SIZE_BYTES {
                SQLITE_SHM_MIN_SIZE_BYTES
            } else {
                requested
            }
        });
        if let Some(size) = size {
            let truncate_result = match (public_view, open_file.as_ref()) {
                (true, Some(open)) => {
                    super::public_view::truncate_fd(&open.file, size).map_err(errno_from_io)
                }
                (true, None) => {
                    super::public_view::truncate(&policy, &backend, size).map_err(errno_from_io)
                }
                (false, _) => truncate_path(path, size),
            };
            if let Err(errno) = truncate_result {
                reply.error(errno);
                return;
            }
        }
        if atime.is_some() || mtime.is_some() {
            let result = match (public_view, open_file.as_ref()) {
                (true, Some(open)) => {
                    super::public_view::utimens_fd(&open.file, atime, mtime).map_err(errno_from_io)
                }
                (true, None) => super::public_view::utimens(&policy, &backend, atime, mtime)
                    .map_err(errno_from_io),
                (false, _) => utimens_path(path, atime, mtime),
            };
            if let Err(errno) = result {
                reply.error(errno);
                return;
            }
        }

        match open_file.as_ref().map_or_else(
            || self.attr_for_backend(&policy, ino, &backend),
            OpenFile::attr,
        ) {
            Ok(attr) => reply.attr(&ATTR_TTL, &attr),
            Err(errno) => reply.error(errno),
        }
    }

    fn access(&self, req: &Request, ino: INodeNo, mask: AccessFlags, reply: ReplyEmpty) {
        let mut policy = if mask.contains(AccessFlags::W_OK) {
            self.policy_for_request(req)
        } else {
            self.policy_for_read_request(req, Some(ino), None)
        };
        if let Some(rel) = self.path_for_ino(ino)
            && let Some(owner_policy) = self.system_reader_policy_on_miss(req.uid(), &policy, &rel)
        {
            policy = owner_policy;
        }
        // Android/data|obb 私有目录在 monitor-only/mapping-only 宿主视图上必须
        // 保持原生可见性：裸目录节点可 stat、access(F_OK|X_OK) 放行，列目录与
        // R_OK/W_OK 探测回 EACCES；他包目录整体回 ENOENT。
        if let Some(rel) = self.path_for_ino(ino)
            && let Some(bare_private) = policy.android_private_denial_kind(&rel)
            && (!bare_private
                || mask.contains(AccessFlags::R_OK)
                || mask.contains(AccessFlags::W_OK))
        {
            let errno = if bare_private {
                Errno::EACCES
            } else {
                Errno::ENOENT
            };
            log::debug!(
                "fuse android private access denied pkg={} uid={} rel={:?} errno={}",
                policy.package_name,
                req.uid(),
                rel,
                errno.code()
            );
            reply.error(errno);
            return;
        }
        // W_OK 探测与真正的写入同一口径：按 Write 解析，让 Real 直写门控参与判定。
        let operation = if mask.contains(AccessFlags::W_OK) {
            OperationKind::Write
        } else {
            OperationKind::Read
        };
        let backend = match self.backend_for_ino(&policy, ino, operation) {
            Ok(backend) => backend,
            Err(errno) => {
                let rel = self.path_for_ino(ino);
                self.log_reply_error("access", req.uid(), rel.as_deref(), errno);
                // 写口径被门控拒绝、但读口径可达：原生对「存在但不可写」返回 EACCES。
                // 直接回 ENOENT 会让 `access(W_OK)` 的调用方把文件当成不存在（先删后建
                // 的临时文件流程会误判成「没有旧文件可覆盖」）。
                if operation == OperationKind::Write
                    && errno.code() == libc::ENOENT
                    && self
                        .backend_for_ino(&policy, ino, OperationKind::Read)
                        .is_ok()
                {
                    reply.error(Errno::EACCES);
                    return;
                }
                reply.error(errno);
                return;
            }
        };
        if backend.is_read_only && mask.contains(AccessFlags::W_OK) {
            policy.emit_monitor_read_only_deny_with_errno(
                "access:write",
                &backend,
                libc::EACCES,
                self.requester_attribution(req, &policy).as_ref(),
            );
            reply.error(Errno::EACCES);
            return;
        }
        let c_path = match cstring_path(&backend.path) {
            Ok(path) => path,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        // SAFETY: c_path 在本作用域内存活且以 NUL 结尾，access 只读取路径不写入任何缓冲。
        let ret = unsafe { libc::access(c_path.as_ptr(), mask.bits()) };
        if ret == 0 {
            reply.ok();
        } else {
            reply.error(errno_from_code(last_errno()));
        }
    }

    fn statfs(&self, _req: &Request, _ino: INodeNo, reply: ReplyStatfs) {
        // 文件系统容量是会话级语义，与调用方身份无关，固定用会话绑定策略的真实根。
        let path = self.policy.session().real_root.as_path();
        let c_path = match cstring_path(path) {
            Ok(path) => path,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        let mut stat = std::mem::MaybeUninit::<libc::statvfs>::uninit();
        // SAFETY: stat 为本作用域独占的 MaybeUninit，statvfs 成功时才会初始化它。
        let ret = unsafe { libc::statvfs(c_path.as_ptr(), stat.as_mut_ptr()) };
        if ret != 0 {
            reply.error(errno_from_code(last_errno()));
            return;
        }
        // SAFETY: 上面 statvfs 返回 0，stat 已被完整初始化。
        let stat = unsafe { stat.assume_init() };
        reply.statfs(
            stat.f_blocks,
            stat.f_bfree,
            stat.f_bavail,
            stat.f_files,
            stat.f_ffree,
            stat.f_bsize as u32,
            255,
            stat.f_frsize as u32,
        );
    }

    fn fsyncdir(
        &self,
        req: &Request,
        ino: INodeNo,
        fh: FileHandle,
        _datasync: bool,
        reply: ReplyEmpty,
    ) {
        let policy = self.policy_for_request(req);
        {
            let state = self.state.read().unwrap_or_else(|err| err.into_inner());
            if !state.dirs.contains_key(&fh.into()) {
                reply.error(Errno::EBADF);
                return;
            }
        }
        let backend = match self.backend_for_ino(&policy, ino, OperationKind::Read) {
            Ok(backend) => backend,
            Err(errno) => {
                reply.error(errno);
                return;
            }
        };
        match File::open(&backend.path).and_then(|file| file.sync_all()) {
            Ok(()) => reply.ok(),
            Err(error) => reply.error(errno_from_io(error)),
        }
    }
}

fn collect_dir_entry_candidates(
    policy: &super::policy::RedirectPolicy,
    rel: &str,
) -> (Vec<DirEntryCandidate>, Vec<DirectorySourceSignature>) {
    let mut entries = Vec::new();
    let mut seen = HashMap::<String, usize>::new();
    let mut sources = Vec::new();
    // 目录级短路：子项路由结果与「父后端 join 子项名」一致时，免去每条目一次
    // 完整路由（对齐原生 FuseDaemon 单次枚举 + 轻过滤的形态）。父后端解析失败
    // 与非短路路径同样按 None 处理，退回逐条目路由。
    let uniform_backend = if policy.children_route_uniformly(rel) {
        policy.backend_for_relative(rel, OperationKind::Read)
    } else {
        None
    };
    append_backend_dir_entries(
        policy,
        rel,
        &policy.redirect_backend_for_rel(rel),
        uniform_backend.as_ref(),
        &mut entries,
        &mut seen,
        &mut sources,
    );
    append_backend_dir_entries(
        policy,
        rel,
        &policy.real_backend_for_rel(rel),
        uniform_backend.as_ref(),
        &mut entries,
        &mut seen,
        &mut sources,
    );
    // 枚举最终路由目录，保留映射子目录的后缀及连续映射结果。
    if let Some(backend) = policy.backend_for_relative(rel, OperationKind::Read)
        && !sources
            .iter()
            .any(|source| paths_eq(&source.path, &backend.path))
    {
        append_backend_dir_entries(
            policy,
            rel,
            &backend.path,
            uniform_backend.as_ref(),
            &mut entries,
            &mut seen,
            &mut sources,
        );
    }
    append_rule_prefix_entries(policy, rel, &mut entries, &mut seen);
    (entries, sources)
}

fn append_directory_source(path: &Path, sources: &mut Vec<DirectorySourceSignature>) {
    if sources.iter().any(|source| source.path == path) {
        return;
    }
    sources.push(DirectorySourceSignature::capture(path));
}

/// 直通子树的原始目录枚举：不做任何策略过滤，条目原样进入候选。
fn append_raw_dir_entries(
    parent_rel: &str,
    backend: &Path,
    entries: &mut Vec<DirEntryCandidate>,
    seen: &mut HashMap<String, usize>,
    sources: &mut Vec<DirectorySourceSignature>,
) {
    use crate::platform::paths;
    append_directory_source(backend, sources);
    let Ok(read_dir) = std::fs::read_dir(backend) else {
        return;
    };
    for item in read_dir.flatten() {
        let name = item.file_name().to_string_lossy().to_string();
        if name.is_empty() {
            continue;
        }
        let child_rel = paths::join(parent_rel, &name);
        if seen.insert(child_rel.clone(), entries.len()).is_none() {
            let directory = match item.file_type() {
                Ok(ty) if !ty.is_symlink() => ty.is_dir(),
                _ => item.path().is_dir(),
            };
            let kind = if directory {
                FileType::Directory
            } else {
                FileType::RegularFile
            };
            entries.push(DirEntryCandidate {
                rel: child_rel,
                kind,
                name,
            });
        }
    }
}

fn append_backend_dir_entries(
    policy: &super::policy::RedirectPolicy,
    parent_rel: &str,
    backend: &Path,
    uniform_backend: Option<&super::policy::BackendPath>,
    entries: &mut Vec<DirEntryCandidate>,
    seen: &mut HashMap<String, usize>,
    sources: &mut Vec<DirectorySourceSignature>,
) {
    use crate::platform::paths;
    append_directory_source(backend, sources);
    let _slow = super::slow_probe::SlowFsGuard::start("readdir_backend", backend);
    let Ok(read_dir) = std::fs::read_dir(backend) else {
        return;
    };
    // 根级判定只与 parent_rel 有关，循环外算一次：归一化要拼字符串，逐条目重算会让
    // 大目录枚举多出 O(entries) 次分配。
    let is_storage_root = policy.is_storage_root_view_rel(parent_rel);
    for item in read_dir.flatten() {
        let name = item.file_name().to_string_lossy().to_string();
        if name.is_empty() {
            continue;
        }
        // 对齐原生 FuseDaemon 的内部目录隐藏语义：.transforms 与 .picker_transcoded
        // 是 MediaProvider 的工作目录，原生 FUSE 在存储根级对应用隐藏。后端根即
        // /data/media/0，裸枚举会把这两个名字暴露到应用视图（例：接入共享宿主但
        // 未配置任何规则的 MT 管理器在 /storage/emulated/0 直接可见），因此仅在
        // 视图根级枚举时按文件名跳过（注意 is_filtered_media_provider_path 匹配
        // 的是带斜杠的完整路径形态，裸文件名必须直接比对），不触碰深层同名用户
        // 目录。本改动只恢复枚举可见性；按已知路径的 lookup/open 不受限，这是
        // 刻意收窄——宿主自身与 media 视图会话仍需按路径访问这些目录。
        // 旧版本在真实根写入的 .srx_passthrough_probe 仍按原规则隐藏，不删除同名文件。
        // 判据必须按归一后的存储相对路径判空（`is_storage_root_view_rel`）：视图根上提后
        // 用户根在视图里是 `<user>` 这一级，`parent_rel.is_empty()` 只在未上提会话成立，
        // 上提会话会整条跳过隐藏、把这两个目录暴露回根列表（2026-11-14 实测）。
        if name.starts_with(STAGING_DIR_PREFIX)
            || (is_storage_root
                && (crate::platform::paths_safety::MEDIA_PROVIDER_INTERNAL_DIR_NAMES
                    .contains(&name.as_str())
                    || name == ".srx_passthrough_probe"))
        {
            continue;
        }
        let child_rel = if parent_rel.is_empty() {
            name.clone()
        } else {
            paths::join(parent_rel, &name)
        };
        // 目录级短路：children_route_uniformly 成立时，子项路由结果必然是
        // 「父后端 join 子项名」，用一次 join 代替整条策略路由；期望后端与
        // 枚举源不一致的条目仍按既有语义丢弃（或按虚拟目录保留）。
        let is_expected_backend = if let Some(parent_backend) = uniform_backend {
            paths_eq(&item.path(), &parent_backend.path.join(&name))
        } else {
            let Some(child_backend) = policy.backend_for_relative(&child_rel, OperationKind::Read)
            else {
                continue;
            };
            // 该子项按策略解析出的后端必须就是当前枚举源这一侧，否则跳过，避免真实侧与
            // 重定向侧互相收录对方的条目。真实后端根按私有子树分流后，同一父目录下的子项
            // 可能落在两个真实根之一，故真实侧改用按 rel 判定而非单一路径相等比较。
            // 重定向根虽然位于 private_real_root 之下，但枚举项形如
            // <redirect_root>/<rel>，与真实侧的 <真实根>/<rel> 只有在 rel 自我嵌套时才
            // 可能相等，因此这条放宽不会让重定向侧条目被误判为真实侧后端。
            paths_eq(&item.path(), &child_backend.path)
                || policy.is_real_backend_path_for_storage_rel(
                    &policy.normalized_full_storage_rel(&child_rel),
                    &item.path(),
                )
        };
        if !is_expected_backend && !policy.is_virtual_dir(&child_rel) {
            continue;
        }
        let kind = item
            .file_type()
            .map_or(FileType::RegularFile, file_type_from_std);
        insert_dir_entry_candidate(entries, seen, child_rel, name, kind);
    }
}

fn append_rule_prefix_entries(
    policy: &super::policy::RedirectPolicy,
    parent_rel: &str,
    entries: &mut Vec<DirEntryCandidate>,
    seen: &mut HashMap<String, usize>,
) {
    use crate::platform::paths;
    for prefix in policy.rule_prefixes.iter() {
        let Some(child_name) = super::policy::visible_prefix_child(parent_rel, prefix) else {
            continue;
        };
        let child_rel = if parent_rel.is_empty() {
            child_name.clone()
        } else {
            paths::join(parent_rel, &child_name)
        };
        insert_dir_entry_candidate(entries, seen, child_rel, child_name, FileType::Directory);
    }
}

fn insert_dir_entry_candidate(
    entries: &mut Vec<DirEntryCandidate>,
    seen: &mut HashMap<String, usize>,
    child_rel: String,
    name: String,
    kind: FileType,
) {
    let key = name.to_ascii_lowercase();
    if let Some(index) = seen.get(&key).copied() {
        if entries[index].kind != FileType::Directory && kind == FileType::Directory {
            entries[index].kind = kind;
        }
        return;
    }
    let index = entries.len();
    entries.push(DirEntryCandidate {
        rel: child_rel,
        kind,
        name,
    });
    seen.insert(key, index);
}

/// 上提视图根的条目名：直接照抄系统视图根的目录项（`0`、`999`、`obb`…）。
///
/// 不能用 `/data/media` 的目录名代替：那是 f2fs 后端，多用户目录在系统视图里可能是独立
/// 挂载而不在 `/data/media` 下（真机 2026-11-02 实测 `/data/media/999` 不存在，但基线
/// `/storage/emulated` 里能看到 `999`）。隐藏的前提是"与基线逐项一致"，条目集合只能来自
/// 基线本身。
///
/// 读取发生在会话进程自己的命名空间：那里 `/storage/emulated` 仍是系统 MediaProvider
/// FUSE，不会回到本会话（自环）。
fn lifted_root_names(user_id: i32) -> Vec<String> {
    let system_root = paths::parent(&paths::storage_user_root_for_user(user_id));
    let mut names: Vec<String> = Vec::new();
    if let Ok(entries) = std::fs::read_dir(&system_root) {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if name.is_empty() || names.contains(&name) {
                continue;
            }
            let is_user_dir = name.chars().all(|ch| ch.is_ascii_digit());
            if is_user_dir || name == "obb" {
                names.push(name);
            }
        }
    }
    // 读不到系统视图时至少保证本用户存在：宁可少列兄弟用户，也不能把用户根内容错列成
    // 视图根条目。
    let self_name = user_id.to_string();
    if !names.iter().any(|name| name == &self_name) {
        names.insert(0, self_name);
    }
    if !names.iter().any(|name| name == "obb") {
        names.push("obb".to_string());
    }
    names
}

/// 把候选条目物化为带 inode 的目录项列表。
///
/// 不合成 `.` 与 `..`：系统 MediaProvider 的 FUSE 视图在 readdir 里不返回这两个条目
/// （真机/A17 模拟器 `ls -a` 实测：基线根与子目录都没有点条目），模块视图若返回，
/// 应用只要比对 `getdents` 结果就能分辨存储被接管。VFS 的路径解析自行处理 `.`/`..`，
/// 不依赖文件系统在 readdir 里给出它们。
fn materialize_dir_entries(
    state: &mut FuseState,
    candidates: Vec<DirEntryCandidate>,
) -> Vec<DirEntry> {
    candidates
        .into_iter()
        .map(|candidate| {
            let ino = FuseRedirectFs::ino_for_path_locked(state, &candidate.rel);
            DirEntry {
                ino,
                kind: candidate.kind,
                name: candidate.name,
                rel: candidate.rel,
            }
        })
        .collect()
}
