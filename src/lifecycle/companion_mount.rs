mod diagnostics;
mod mount_state;
mod stats;
mod sys;

use super::companion_request::CompanionMountRequest;
use super::mount_timing;
use crate::config::SettingsHub;
use crate::fuse_redirect::{
    ScopedMountAttempt, ScopedMountReport, conclude_scoped_mount, log_scoped_mount_roots,
};
use crate::fuse_session::{
    FuseMountState, HostSessionSkip, decode_wait_status, recv_result,
    rollback_scoped_fuse_services, send_mount_result, set_recv_timeout,
};
use crate::mount::MountPlanner;
use crate::platform::unique_fd::UniqueFd;
use crate::platform::{self, paths::monotonic_ms};
use diagnostics::log_child_diagnostics;
use libc::{
    AF_UNIX, CLONE_NEWNS, MS_NODEV, MS_NOSUID, MS_RDONLY, O_CLOEXEC, O_RDONLY, SIGKILL, SIGTERM,
    SOCK_DGRAM, c_int, c_ulong, c_void, close, kill, mount, open, read, readlink, setns,
    socketpair, waitpid,
};
use stats::update_redirect_stats;
use std::ffi::{CStr, CString};
use sys::{c_str, errno_text, last_errno};

static DEFERRED_REAP_CHILDREN: std::sync::Mutex<Vec<(i32, u64)>> =
    std::sync::Mutex::new(Vec::new());

// 仅 companion 父进程使用；超时子进程退出后由下一次请求非阻塞回收，不占用应用等待预算。
fn reap_deferred_children() {
    DEFERRED_REAP_CHILDREN
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .retain(|(pid, start_ticks)| {
            platform::process_start_time_ticks(*pid) == Some(*start_ticks)
                && !platform::child_wait::wait_child_exit(*pid, 0).is_settled()
        });
}

fn defer_child_reap(child: i32) {
    let Some(start_ticks) = platform::process_start_time_ticks(child) else {
        let _ = platform::child_wait::wait_child_exit(child, 0);
        return;
    };
    let mut pending = DEFERRED_REAP_CHILDREN
        .lock()
        .unwrap_or_else(|error| error.into_inner());
    if !pending.contains(&(child, start_ticks)) {
        pending.push((child, start_ticks));
    }
}

// 等待目标进程就绪后在子进程中执行挂载
pub fn execute_companion_mount_request(request: &CompanionMountRequest) -> bool {
    reap_deferred_children();
    let started_ms = monotonic_ms();
    if !is_redirect_enabled_for_request(request) {
        crate::mount_intent::mark_state(
            &request.package_name,
            request.pid,
            request.uid,
            request.storage_backend_mode,
            request.config_version,
            "disabled",
        );
        log::warn!(
            "companion mount denied redirect disabled pkg={} uid={} pid={}",
            request.package_name,
            request.uid,
            request.pid
        );
        log_companion_mount_perf(request, false, 0, 0, started_ms);
        return false;
    }
    let wait_started_ms = monotonic_ms();
    let user_id = platform::user_id_from_uid(request.uid);
    let is_ready = wait_for_process_ready(
        request.pid,
        user_id,
        mount_timing::COMPANION_PROCESS_READY_TIMEOUT_MS,
    );
    let wait_ms = monotonic_ms().saturating_sub(wait_started_ms);
    if !is_ready {
        log::warn!("wait proc not ready pid={}", request.pid);
    }
    let Some(start_time_ticks) = platform::process_start_time_ticks(request.pid) else {
        log::warn!(
            "companion mount transaction skipped: process start time unavailable pid={} pkg={}",
            request.pid,
            request.package_name
        );
        return false;
    };
    let deadline = wait_started_ms + i64::from(mount_timing::COMPANION_PROCESS_READY_TIMEOUT_MS);
    let _transaction = loop {
        if let Some(guard) = crate::fuse_session::try_mount_transaction(request.pid) {
            break guard;
        }
        if platform::process_start_time_ticks(request.pid) != Some(start_time_ticks)
            || monotonic_ms() >= deadline
        {
            log::info!(
                "companion mount transaction unavailable pid={} pkg={}",
                request.pid,
                request.package_name
            );
            return false;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    };
    if !platform::is_process_instance_alive(request.pid, start_time_ticks)
        || platform::proc_identity::read_proc_uid(request.pid) != Some(request.uid)
    {
        log::warn!(
            "companion mount transaction identity changed pid={} uid={} start_time={}",
            request.pid,
            request.uid,
            start_time_ticks
        );
        return false;
    }
    // Auto 应用的宿主策略登记只能由 daemon 执行；发一条 register-policy 控制命令
    // 让 daemon 下一轮主循环（≤1s）定点预登记，替代最坏 3s+ 的周期 reconcile 等待。
    if matches!(
        request.storage_backend_mode,
        crate::config::StorageBackendMode::Auto
    ) && crate::logging::send_control_command(&format!(
        "register-policy:{}:{}",
        request.package_name, request.pid
    )) {
        log::debug!(
            "companion register-policy sent pkg={} pid={}",
            request.package_name,
            request.pid
        );
    }
    // 先落 fail-closed 屏障再进入宿主握手/挂载：Zygisk 应用主线程不等待挂载，
    // 宿主握手最坏需要数秒，期间应用会看到未套规则的
    // 原生全景（沙箱/隐藏规则的可见窗口）。屏障把这段窗口内的视图变成只读空
    // 目录，FUSE 落地后压在屏障之上；挂载链路彻底失败时屏障常驻（fail-closed）。
    //
    // 例外：监视专用会话（未配置应用捕获）不得走 fail-closed。这类请求没有任何
    // 沙箱/隐藏规则要保护，屏障只会在 FUSE 链路失败时把应用存储视图永久变成
    // 空只读目录（公开 issue #3：MIUI 14/A13 零配置设备全部应用
    // /storage/emulated/0 为空、写入 EROFS）。监视是辅助能力，失败语义必须是
    // fail-open：清理死宿主层与历史残留屏障后保留原生 MediaProvider FUSE 视图。
    let barrier_roots = crate::fuse_redirect::scoped_fuse_mount_roots_for_request(request);
    let mut barrier_fds: Vec<c_int> = Vec::new();
    if !barrier_roots.is_empty() {
        if request.is_monitor_only {
            recover_storage_view_roots_for_monitor(request, &barrier_roots);
        } else {
            mount_storage_view_barriers(request, &barrier_roots);
            // 屏障刚压上去，此刻它是这些路径的栈顶：抓一份 fd 交给挂载子进程，
            // 由它在接入视图之前摘掉（原因见 open_fail_closed_barrier_fds 上方注释）。
            barrier_fds = open_fail_closed_barrier_fds(request, &barrier_roots);
        }
    }
    let mount_started_ms = monotonic_ms();
    crate::mount_intent::mark_state(
        &request.package_name,
        request.pid,
        request.uid,
        request.storage_backend_mode,
        request.config_version,
        "applying",
    );
    let is_success = run_mount_in_forked_child(request, &barrier_fds);
    close_barrier_fds(&barrier_fds);
    if !is_success && !barrier_roots.is_empty() && !request.is_monitor_only {
        // 子进程在接入视图前已摘掉屏障；接管失败就必须把它压回去，否则应用会带着
        // 未套规则的原生视图继续运行（fail-open）。屏障挂载本身幂等（先卸同根残留再挂）。
        mount_storage_view_barriers(request, &barrier_roots);
    }
    let mount_ms = monotonic_ms().saturating_sub(mount_started_ms);
    crate::mount_intent::mark_state(
        &request.package_name,
        request.pid,
        request.uid,
        request.storage_backend_mode,
        request.config_version,
        if is_success { "mounted" } else { "failed" },
    );
    log_companion_mount_perf(request, is_success, wait_ms, mount_ms, started_ms);
    is_success
}

fn is_redirect_enabled_for_request(request: &CompanionMountRequest) -> bool {
    let config = SettingsHub::instance();
    if !config.init(None) {
        log::warn!(
            "companion mount config init failed pkg={} uid={} pid={}",
            request.package_name,
            request.uid,
            request.pid
        );
        return false;
    }
    config.reload_if_changed();
    config.should_redirect(&request.package_name, request.uid)
        || (request.is_monitor_only
            && crate::config::should_capture_unconfigured_app(
                &request.package_name,
                request.uid,
                config.is_file_monitor_enabled(),
            ))
}

// 应用侧裸视图窗口的 fail-closed 屏障（详见 execute_companion_mount_request 调用点注释）。
// tmpfs 会拒绝未知挂载选项（EINVAL），标记通过可识别的 size 值体现：屏障固定 4m。
const STORAGE_VIEW_BARRIER_DATA: &[u8] = b"size=4m\0";

// 为每个 FUSE 挂载根落一个只读空 tmpfs 屏障。子进程 setns 进入应用命名空间后
// 先整树 MS_PRIVATE，再在根上压一层只读 tmpfs：应用在此期间只能看到空目录，
// 写入得到 EROFS 明确错误。随后的 FUSE 挂载压在屏障之上；既有卸载路径
// （clear_mount_target_stack）逐层摘栈时会把屏障一并清理。
//
// 注意共享宿主坍缩形态（scoped 根收敛成单一视图根、FUSE 只压在视图根上）：此时
// 屏障与 FUSE 是不同挂载点的兄弟挂载，屏障不会被自然压住，成功路径必须在 FUSE
// 就位后显式回收——见 detach_barriers_shadowed_by_view_fuse。
fn mount_storage_view_barriers(request: &CompanionMountRequest, roots: &[String]) {
    for root in roots {
        if mount_one_storage_view_barrier(request, root, true) {
            log::info!(
                "storage view barrier mounted root={} pid={} pkg={}",
                root,
                request.pid,
                request.package_name
            );
        }
    }
}

/// 监视专用会话的 fail-open 恢复：只清理、不落屏障。
///
/// 与重定向应用不同，未配置应用的捕获会话失败后应用必须回到原生存储视图。这里
/// 复用屏障子进程的清理段（死宿主层 + 历史残留屏障——含旧版本 fail-closed 语义
/// 在受损设备上留下的空只读 tmpfs），随后不再压新屏障；宿主握手若仍失败，应用
/// 命名空间里留下的就是原生 MediaProvider FUSE 视图，存储功能不受损。
fn recover_storage_view_roots_for_monitor(request: &CompanionMountRequest, roots: &[String]) {
    for root in roots {
        if mount_one_storage_view_barrier(request, root, false) {
            log::info!(
                "storage view monitor recover cleaned root={} pid={} pkg={}",
                root,
                request.pid,
                request.package_name
            );
        }
    }
}

fn mount_one_storage_view_barrier(
    request: &CompanionMountRequest,
    root: &str,
    install_barrier: bool,
) -> bool {
    let Ok(c_ns) = CString::new(request.mount_namespace_path()) else {
        return false;
    };
    let Ok(c_root) = CString::new(root) else {
        return false;
    };
    // 先在父进程走完私有日志通道初始化，避免子进程继承初始化中的 OnceLock。
    crate::logging::prepare_for_fork();
    // SAFETY: fork 系统调用；子进程只做 setns/mount/_exit，日志通道已完成初始化。
    let child = unsafe { libc::fork() };
    if child < 0 {
        log::warn!(
            "storage view barrier fork failed root={} pkg={} errno={}",
            root,
            request.package_name,
            last_errno()
        );
        return false;
    }
    if child == 0 {
        // SAFETY: c_ns/c_root 均为 NUL 结尾的合法路径，生命周期覆盖本次调用；
        // 子进程随后仅执行 setns/mount/_exit，不再触碰需要安全保证的数据结构。
        unsafe {
            let entered = set_mount_namespace(request.pid, Some(&c_ns));
            if !entered {
                libc::_exit(1);
            }
            // 传播隔离必须与 `MountPlanner` 用同一份最小隔离：只私有化全部 shared 挂载
            // 与存储别名子树。旧的整树 `MS_REC|MS_PRIVATE /` 会把内核既有的 slave 关系
            // 全部切断，应用命名空间的 mountinfo 因此一行传播标签都不剩（真机实测
            // 111 行 → 0 行），是比任何字符串都明显的结构性差异。隔离在这里先做一遍，
            // 是因为屏障挂载早于 `MountPlanner`；复核不通过时才退回整树私有化。
            let user_id = crate::platform::user_id_from_uid(request.uid);
            let isolated = crate::mount::propagation::isolate_storage_mounts(user_id)
                || crate::mount::propagation::make_tree_private_fallback();
            if !isolated {
                log::warn!(
                    "storage view barrier ms-private failed root={} pkg={} errno={}",
                    root,
                    request.package_name,
                    last_errno()
                );
                libc::_exit(1);
            }
            // 死宿主层清理：daemon 重启/宿主换代后，应用命名空间可能残留指向已消亡
            // 宿主进程的本模块 FUSE 层。死层盖在 scoped roots 的祖先路径上，路径解析
            // 穿过死连接会让屏障挂载报 ENOTCONN（真机 2026-10-13 实测 errno=107），也让
            // 后续 FUSE 接入失效。挂屏障前把这类层逐个 MNT_DETACH；当前仍服务的层不动，
            // 交由既有摘栈路径处理。
            //
            // 识别判据是**超级块身份**（账本登记过的 dev），不是挂载源文本：源已原生化成
            // `/dev/fuse`，与系统 MediaProvider 的 FUSE 完全同形，按源匹配既认不出自己的层，
            // 也可能把系统挂载当成自己的。当前会话的 dev 单独排除，避免误摘健康层。
            if let Ok(content) = std::fs::read_to_string("/proc/self/mountinfo") {
                let known = crate::mount_ledger::known_module_fuse_devs();
                let current = crate::fuse_host::current_host_dev();
                // 系统存储根的超级块额外受保护，不能作为旧宿主死层摘除。
                let user_id = crate::platform::user_id_from_uid(request.uid);
                let protected = crate::mount::propagation::system_view_root_devs(user_id);
                let mut stale_layers = Vec::new();
                for line in content.lines().rev() {
                    let Some(entry) = crate::platform::mountinfo::parse_entry(line) else {
                        continue;
                    };
                    let dev = entry.dev;
                    if dev.is_empty() || !known.contains(dev) {
                        continue;
                    }
                    if current.as_deref() == Some(dev) || protected.contains(dev) {
                        continue;
                    }
                    stale_layers.push((
                        crate::platform::mountinfo::unescape_field(entry.target),
                        dev.to_string(),
                    ));
                }
                for (mount_point, dev) in stale_layers {
                    let Ok(c_mount_point) = CString::new(mount_point.as_str()) else {
                        continue;
                    };
                    // SAFETY: c_mount_point 是 NUL 结尾的合法路径；MNT_DETACH 延迟卸载，
                    // 即使仍有引用也不阻塞后续流程。
                    let detached = libc::umount2(c_mount_point.as_ptr(), libc::MNT_DETACH) == 0;
                    log::warn!(
                        "storage view dead layer detached mount_point={} dev={} ok={} pkg={}",
                        mount_point,
                        dev,
                        detached,
                        request.package_name
                    );
                }
            }
            // 残留屏障清理：挂载链路失败时屏障按设计常驻（fail-closed），但下一次挂载
            // 若读到的规则不同（如快照竞态下全零规则走 namespace/bind），残留屏障会把
            // 视图根盖死（空只读 tmpfs → 写入 ENOENT/EROFS，应用重启也无效——同一个
            // namespace）。挂新屏障前把同根上的旧屏障（tmpfs + size=4m 标记）逐层卸掉；
            // 栈顶若已是 srx FUSE 说明有健康会话在服务，跳过清理交由既有摘栈路径。
            if let Ok(mounts) = std::fs::read_to_string("/proc/self/mounts") {
                let root_norm = root.trim_end_matches('/');
                for line in mounts.lines().rev() {
                    let mut fields = line.split_whitespace();
                    let source = fields.next().unwrap_or("");
                    let mount_point = fields
                        .next()
                        .unwrap_or("")
                        .replace("\\040", " ")
                        .trim_end_matches('/')
                        .to_string();
                    if mount_point != root_norm {
                        continue;
                    }
                    let fstype = fields.next().unwrap_or("");
                    if source == "none" && fstype == "tmpfs" {
                        let Ok(c_root) = CString::new(root_norm) else {
                            break;
                        };
                        // SAFETY: c_root 是 NUL 结尾的合法路径；MNT_DETACH 延迟卸载，
                        // 即使屏障仍被引用也不阻塞挂载流程。
                        let detached = libc::umount2(c_root.as_ptr(), libc::MNT_DETACH) == 0;
                        log::warn!("stale view barrier detached root={} ok={}", root, detached);
                    } else {
                        break;
                    }
                }
            }
            if !install_barrier {
                // fail-open 恢复模式：清理完成后立即结束，不压屏障。
                libc::_exit(0);
            }
            let mounted = mount(
                std::ptr::null(),
                c_root.as_ptr(),
                c"tmpfs".as_ptr(),
                (MS_RDONLY | MS_NOSUID | MS_NODEV) as c_ulong,
                STORAGE_VIEW_BARRIER_DATA.as_ptr().cast::<c_void>(),
            ) == 0;
            if !mounted {
                log::warn!(
                    "storage view barrier mount failed root={} pkg={} errno={}",
                    root,
                    request.package_name,
                    last_errno()
                );
                libc::_exit(1);
            }
            libc::_exit(0);
        }
    }
    // 屏障子进程正常在毫秒级完成；阻塞等待会把应用线程永久挂在一个卡死（D 态）的
    // 子进程上。改为有界等待：超时后 SIGKILL 并记录，后续挂载会重新评估屏障；子进程
    // 若处于 D 态无法被杀，也留下可检索的记录而不是让调用线程无限挂起。
    use super::mount_timing::BARRIER_WAIT_TIMEOUT_MS;
    use crate::platform::child_wait::{self, ChildExit};
    match child_wait::wait_child_exit(child, BARRIER_WAIT_TIMEOUT_MS) {
        ChildExit::Exited(code) => code == 0,
        ChildExit::Signaled(_) => false,
        ChildExit::Failed(errno) => {
            log::warn!(
                "storage view barrier wait failed child={} errno={} {}",
                child,
                errno,
                errno_text(errno)
            );
            false
        }
        ChildExit::TimedOut => {
            // SAFETY: child 是本次 fork 的子进程，SIGKILL 只作用于它。
            let _ = unsafe { kill(child, SIGKILL) };
            defer_child_reap(child);
            log::warn!(
                "storage view barrier wait timeout child={} timeout_ms={}",
                child,
                BARRIER_WAIT_TIMEOUT_MS
            );
            false
        }
    }
}

// ===== fail-closed 屏障的生命周期 =====
//
// 屏障（只读空 tmpfs）只覆盖「请求发出 → 视图接管落地」这段窗口。窗口结束必须在
// **视图挂载之前**把屏障摘掉：屏障与视图根是不同挂载点的兄弟挂载，视图根一落，屏障
// 就被遮蔽成按路径不可达；此后无论按路径还是按 `/proc/self/fd/N` 都摘不掉它——内核
// 在解析最后一段时会重新爬到该路径的栈顶，卸掉的会是视图根本身（真机 2026-11-02
// 探针实测：同挂载点两层，fd 明确指向下层，`umount2("/proc/self/fd/N")` 卸掉的仍是
// 栈顶）。留在挂载表里的屏障是正常设备不存在的挂载（`tmpfs none size=4096k`），
// 每一条都是可枚举的痕迹。
//
// 因此：父进程压完屏障后立刻按 `/proc/<pid>/root/<root>` 打开 O_PATH fd（此刻屏障是
// 栈顶，fd 必然指向屏障本身），随 fork 继承给挂载子进程；子进程在 setns 与残留清理
// 之后、接入视图之前逐个 MNT_DETACH。失败的挂载由父进程重新压回屏障，fail-closed
// 不降级，只是窗口末尾少了几毫秒的保护。
const BARRIER_MOUNTINFO_READ_LIMIT: usize = 512 * 1024;

/// 为每个根打开指向当前屏障挂载的 fd（不适用时为 -1）。
///
/// 打开前先用挂载遍历核一遍「该路径的服务挂载确实是屏障」：应用进程热重载时同一
/// 命名空间里可能还留着上一轮的视图根 FUSE，此时 fd 会指向 FUSE，误卸就是摘掉健康
/// 会话的视图根。判据不成立时跳过（该路径上已无屏障可卸）。
fn open_fail_closed_barrier_fds(request: &CompanionMountRequest, roots: &[String]) -> Vec<c_int> {
    let mountinfo = crate::platform::proc_direct::read_proc_file(
        &format!("/proc/{}/mountinfo", request.pid),
        BARRIER_MOUNTINFO_READ_LIMIT,
    )
    .unwrap_or_default();
    let entries: Vec<MountInfoEntry> = mountinfo.lines().filter_map(parse_mountinfo_line).collect();
    let mut fds = Vec::with_capacity(roots.len());
    for root in roots {
        let normalized = root.trim_end_matches('/');
        let serving_is_barrier = traverse_mountinfo(&entries, normalized)
            .serving
            .is_some_and(is_barrier_entry);
        if !serving_is_barrier {
            fds.push(-1);
            continue;
        }
        let proc_path = format!("/proc/{}/root{}", request.pid, normalized);
        let Ok(c_path) = CString::new(proc_path) else {
            fds.push(-1);
            continue;
        };
        // SAFETY: c_path 是本作用域内 NUL 结尾的合法路径；O_PATH 不要求读写权限，
        // 只建立一个指向该挂载的引用。
        let fd = unsafe { libc::open(c_path.as_ptr(), libc::O_PATH | libc::O_DIRECTORY) };
        if fd < 0 {
            log::debug!(
                "fail-closed barrier fd open failed root={} pkg={} pid={} errno={}",
                normalized,
                request.package_name,
                request.pid,
                last_errno()
            );
        }
        fds.push(if fd >= 0 { fd } else { -1 });
    }
    fds
}

/// 在挂载子进程内（已 setns）摘除随 fork 继承下来的屏障。
fn detach_inherited_fail_closed_barriers(
    roots: &[String],
    fds: &[c_int],
    package_name: &str,
    pid: i32,
) {
    let mut detached = 0usize;
    for (index, fd) in fds.iter().enumerate() {
        if *fd < 0 {
            continue;
        }
        let Ok(c_path) = CString::new(format!("/proc/self/fd/{fd}")) else {
            continue;
        };
        // SAFETY: c_path 指向本进程自己的 /proc/self/fd 条目，NUL 结尾且在本作用域内
        // 存活；MNT_DETACH 只解除挂载，不涉及数据指针。
        if unsafe { libc::umount2(c_path.as_ptr(), libc::MNT_DETACH) } == 0 {
            detached += 1;
        } else {
            log::warn!(
                "fail-closed barrier detach failed root={} pkg={} pid={} errno={} {}",
                roots.get(index).map_or("", String::as_str),
                package_name,
                pid,
                last_errno(),
                errno_text(last_errno())
            );
        }
    }
    log::info!(
        "fail-closed barriers released count={} requested={} pkg={} pid={}",
        detached,
        fds.iter().filter(|fd| **fd >= 0).count(),
        package_name,
        pid
    );
}

fn close_barrier_fds(fds: &[c_int]) {
    for fd in fds.iter().filter(|fd| **fd >= 0) {
        // SAFETY: fd 由 open_fail_closed_barrier_fds 创建，只在此处关闭一次。
        unsafe { libc::close(*fd) };
    }
}

// ===== 遍历感知的存储路径覆盖判定 =====
//
// /proc/self/mounts 是扁平列表，表达不了挂载树的父子可达性：共享宿主坍缩后，execute
// 层落在坍缩前目录根上的屏障（父挂载 = 存储视图上一层）与视图根上的 srx FUSE 是
// **兄弟挂载**，对子路径的查找会先进入视图根的 FUSE、不再回到父挂载——屏障整只被
// 遮蔽且按路径不可达（umount2 返回 EINVAL/ENOENT），对应用完全无害。扁平匹配会把
// 这种「被遮蔽的屏障」误判成栈顶裸奔屏障（真机 2026-10-15 误报
// `barrier exposed without fuse cover`，把健康挂载报成失败并污染全局失败预算）。
// 正确判定必须按 /proc/self/mountinfo（含父挂载 ID）从命名空间根模拟内核路径遍历：
//   1) 沿路径前缀逐段前进；若某前缀上存在「父挂载 = 当前所在挂载」的条目，则进入
//      其中文件序最后的一条（同挂载点栈顶）；
//   2) 目标路径的最终服务挂载 = 全路径自身有遍历可达条目则取栈顶，否则为遍历停止
//      时所在的挂载。
// 服务挂载是 srx FUSE 才算覆盖；被遮蔽/被埋住的屏障不构成「未覆盖」。

struct MountInfoEntry {
    id: u64,
    parent: u64,
    mount_point: String,
    fstype: String,
    source: String,
    /// 超级块设备号（`major:minor`）：挂载源原生化之后，它是区分"本模块的会话层"与
    /// "系统 MediaProvider 的层"的唯一内核事实。
    dev: String,
}

// mountinfo 行格式：`id parent major:minor root mountpoint options... - fstype source super...`
fn parse_mountinfo_line(line: &str) -> Option<MountInfoEntry> {
    let (head, tail) = line.split_once(" - ")?;
    let mut head_fields = head.split_whitespace();
    let [id, parent, dev, _, mount_point] = head_fields.next_chunk().ok()?;
    let id = id.parse().ok()?;
    let parent = parent.parse().ok()?;
    let dev = dev.to_owned();
    let mount_point = mount_point
        .replace("\\040", " ")
        .trim_end_matches('/')
        .to_string();
    let mut tail_fields = tail.split_whitespace();
    let fstype = tail_fields.next().unwrap_or("").to_string();
    let source = tail_fields.next().unwrap_or("").to_string();
    Some(MountInfoEntry {
        id,
        parent,
        mount_point,
        fstype,
        source,
        dev,
    })
}

/// 本模块 FUSE 会话的超级块设备号集合。
type ModuleFuseDevs = std::collections::HashSet<String>;

/// 该层是否属于本模块的某个 FUSE 会话（按超级块身份判定）。
///
/// **不能按挂载源判定**：2026-11-02 挂载源原生化之后，本模块的 `FSName` 与系统
/// MediaProvider 同为 `/dev/fuse`，按前缀判定永远为假，于是每一次正常挂载都被判成
/// "屏障裸奔"并返回失败（真机实测：`barrier exposed without fuse cover` 6 次、
/// 被误报的应用挂载直接 `ret=-1`，其中包括被接管的微信）。身份只能靠 `dev`。
fn is_module_fuse_entry(entry: &MountInfoEntry, devs: &ModuleFuseDevs) -> bool {
    !entry.dev.is_empty() && devs.contains(&entry.dev)
}

/// 本轮挂上的 FUSE 视图的超级块设备号集合（按挂载目标现读 mountinfo）。
///
/// 不用账本：账本在本判定**之后**才落盘，用它必然把本轮刚挂上的层判成"不是我们的"。
fn session_fuse_devs(targets: &[String]) -> ModuleFuseDevs {
    targets
        .iter()
        .filter_map(|target| crate::fuse_session::storage_view_top_dev(target))
        .collect()
}

// 屏障形态识别：fail-closed 只读空 tmpfs（source=none + fstype=tmpfs，同既有清扫逻辑）。
fn is_barrier_entry(entry: &MountInfoEntry) -> bool {
    entry.fstype == "tmpfs" && (entry.source == "none" || entry.source.is_empty())
}

// 从 current 出发取 exact_path 上的可达栈顶，含 over-mount 链吸收。
//
// mount(2) 在既有挂载点上再挂一层时，新层的 parent 就是下面那层的 ID（companion
// 先挂屏障、随后 scoped FUSE 压在屏障之上即此形态）。只看 parent == current 的
// 扁平层会把链顶（真正服务的层）漏掉，导致健康会话被误判 not stable / 屏障裸奔。
// 链吸收：从直接压在 current 上的层出发，反复把 parent 指向链内成员的条目并入；
// 栈顶取文件序最后一条（与 /proc/mounts 的既有约定一致）。
fn topmost_reachable_at<'a>(
    entries: &'a [MountInfoEntry],
    current_id: u64,
    exact_path: &str,
) -> Option<&'a MountInfoEntry> {
    let mut stack: Vec<&MountInfoEntry> = entries
        .iter()
        .filter(|entry| entry.parent == current_id && entry.mount_point == exact_path)
        .collect();
    loop {
        let stack_ids: std::collections::HashSet<u64> =
            stack.iter().map(|entry| entry.id).collect();
        let mut grew = false;
        for entry in entries {
            if entry.mount_point != exact_path || stack_ids.contains(&entry.id) {
                continue;
            }
            if stack_ids.contains(&entry.parent) {
                stack.push(entry);
                grew = true;
            }
        }
        if !grew {
            break;
        }
    }
    stack.last().copied()
}

// 遍历模拟的结果。
struct TraversalOutcome<'a> {
    // 目标路径最终落在哪个挂载里（None = 无法定位到根挂载，判未覆盖）。
    serving: Option<&'a MountInfoEntry>,
    // 目标路径自身栈顶（存在即说明路径自身有遍历可达的挂载条目）及其下面一层。
    top_at_path: Option<&'a MountInfoEntry>,
    beneath_top_at_path: Option<&'a MountInfoEntry>,
}

fn traverse_mountinfo<'a>(entries: &'a [MountInfoEntry], path: &str) -> TraversalOutcome<'a> {
    let normalized = path.trim_end_matches('/');
    // 根挂载：mountinfo 里 "/" 归一后为空串。
    let mut current = entries
        .iter()
        .find(|entry| entry.mount_point.is_empty())
        .map(|entry| entry.id);
    // 逐段前缀前进（不含全路径自身）。
    for (index, byte) in normalized.bytes().enumerate() {
        if index == 0 || byte != b'/' {
            continue;
        }
        let prefix = &normalized[..index];
        if let Some(current_id) = current
            && let Some(next) = topmost_reachable_at(entries, current_id, prefix)
        {
            current = Some(next.id);
        }
    }
    let (top_at_path, beneath_top_at_path, serving) =
        current.map_or((None, None, None), |current_id| {
            // 同挂载点条目可达集合：直接压在 current 上的扁平层，加 over-mount 链吸收。
            let mut stack: Vec<&MountInfoEntry> = entries
                .iter()
                .filter(|entry| entry.parent == current_id && entry.mount_point == normalized)
                .collect();
            loop {
                let stack_ids: std::collections::HashSet<u64> =
                    stack.iter().map(|entry| entry.id).collect();
                let mut grew = false;
                for entry in entries {
                    if entry.mount_point != normalized || stack_ids.contains(&entry.id) {
                        continue;
                    }
                    if stack_ids.contains(&entry.parent) {
                        stack.push(entry);
                        grew = true;
                    }
                }
                if !grew {
                    break;
                }
            }
            if stack.is_empty() {
                let serving = entries.iter().find(|entry| Some(entry.id) == current);
                (None, None, serving)
            } else {
                let top = stack[stack.len() - 1];
                // 链形态下「下面一层」= 链内父成员；扁平叠放退化为文件序前一条。
                let beneath = stack
                    .iter()
                    .rev()
                    .find(|entry| entry.id == top.parent && entry.id != top.id)
                    .copied()
                    .or_else(|| {
                        if stack.len() >= 2 {
                            Some(stack[stack.len() - 2])
                        } else {
                            None
                        }
                    });
                (Some(top), beneath, Some(top))
            }
        });
    TraversalOutcome {
        serving,
        top_at_path,
        beneath_top_at_path,
    }
}

// [`is_storage_path_served_by_module_fuse_traversal`] 的纯逻辑核心，mountinfo 为
// /proc/self/mountinfo 全文，便于无挂载环境单测。
fn is_storage_path_served_by_module_fuse_mountinfo_in(
    mountinfo: &str,
    path: &str,
    devs: &ModuleFuseDevs,
) -> bool {
    let entries: Vec<MountInfoEntry> = mountinfo.lines().filter_map(parse_mountinfo_line).collect();
    let outcome = traverse_mountinfo(&entries, path);
    outcome
        .serving
        .is_some_and(|entry| is_module_fuse_entry(entry, devs))
}

fn is_storage_path_served_by_module_fuse_traversal(path: &str, devs: &ModuleFuseDevs) -> bool {
    std::fs::read_to_string("/proc/self/mountinfo").is_ok_and(|mountinfo| {
        is_storage_path_served_by_module_fuse_mountinfo_in(&mountinfo, path, devs)
    })
}

// 屏障处置决策（纯逻辑，便于单测）。
#[derive(Debug, PartialEq, Eq)]
enum BarrierDispose {
    // 服务挂载已是 srx FUSE：屏障被遮蔽或被埋住，不可达且无害，原样保留。
    Inert,
    // 屏障在遍历栈顶、其下同挂载点直接压着 srx FUSE：拆掉屏障恢复服务。
    Detach,
    // 其余形态保持 fail-closed 原样不动，交给裸奔检测判败。
    KeepFailClosed,
}

fn barrier_dispose_decision(
    outcome: &TraversalOutcome<'_>,
    devs: &ModuleFuseDevs,
) -> BarrierDispose {
    if outcome
        .serving
        .is_some_and(|entry| is_module_fuse_entry(entry, devs))
    {
        return BarrierDispose::Inert;
    }
    if let (Some(top), Some(beneath)) = (outcome.top_at_path, outcome.beneath_top_at_path)
        && is_barrier_entry(top)
        && is_module_fuse_entry(beneath, devs)
    {
        return BarrierDispose::Detach;
    }
    BarrierDispose::KeepFailClosed
}

// 共享宿主坍缩后的屏障处置。
//
// 处置按遍历感知判定（见 is_storage_path_served_by_srx_fuse_traversal 模块注释）：
// 服务挂载已是 srx FUSE 的屏障（坍缩兄弟形态/被埋形态）不可达且无害，原样保留；
// 只有「屏障压在同挂载点 srx FUSE 之上」的残留形态才 MNT_DETACH 恢复服务；其余
// 保持 fail-closed 交给裸奔检测判败。
fn dispose_barriers_after_view_mount(
    barrier_roots: &[String],
    package_name: &str,
    pid: i32,
    devs: &ModuleFuseDevs,
) {
    let Ok(mountinfo) = std::fs::read_to_string("/proc/self/mountinfo") else {
        log::warn!(
            "mountinfo read failed for barrier dispose pkg={}",
            package_name
        );
        return;
    };
    let entries: Vec<MountInfoEntry> = mountinfo.lines().filter_map(parse_mountinfo_line).collect();
    for root in barrier_roots {
        let normalized = root.trim_end_matches('/');
        if normalized.is_empty() {
            continue;
        }
        let outcome = traverse_mountinfo(&entries, normalized);
        match barrier_dispose_decision(&outcome, devs) {
            BarrierDispose::Inert => {
                log::info!(
                    "collapsed view barrier inert root={} pkg={} pid={}",
                    normalized,
                    package_name,
                    pid
                );
            }
            BarrierDispose::Detach => {
                let Ok(c_root) = CString::new(normalized) else {
                    continue;
                };
                // SAFETY: c_root 是 NUL 结尾的合法路径；umount2 只解除挂载，不涉及借用指针。
                let detached = unsafe { libc::umount2(c_root.as_ptr(), libc::MNT_DETACH) } == 0;
                if detached {
                    log::info!(
                        "stale view barrier detached root={} pkg={} pid={}",
                        normalized,
                        package_name,
                        pid
                    );
                } else {
                    let errno = last_errno();
                    log::warn!(
                        "view barrier detach failed root={} pkg={} pid={} errno={} {}",
                        normalized,
                        package_name,
                        pid,
                        errno,
                        errno_text(errno)
                    );
                }
            }
            BarrierDispose::KeepFailClosed => {
                log::info!(
                    "collapsed view barrier kept fail-closed root={} pkg={} pid={}",
                    normalized,
                    package_name,
                    pid
                );
            }
        }
    }
}

// 卸载应用 namespace 里所有不在本次 roots 白名单内的残留屏障。
//
// 屏障（tmpfs size=4m 标记）在挂载链路失败时按 fail-closed 常驻；后续挂载若读到的
// 规则不同（全零快照走 namespace/bind），不会经过「挂新屏障前清理」的路径，残留屏障
// 就把对应子树盖成空只读目录（写入 ENOENT/EROFS），应用重启无效——同一个 namespace。
// 在 setns 之后、挂载动作之前统一清扫：本次 roots 之内的屏障留给挂载流程处理
// （压上 FUSE 或被新屏障替换），之外的按路径深度倒序逐个 MNT_DETACH（先卸深层，
// 避免父路径卸载后子路径不可达）。
fn detach_stale_barriers_not_in(scoped_fuse_roots: &[String]) {
    let Ok(mounts) = std::fs::read_to_string("/proc/self/mounts") else {
        return;
    };
    let whitelisted = |mount_point: &str| -> bool {
        scoped_fuse_roots
            .iter()
            .any(|root| root.trim_end_matches('/') == mount_point)
    };
    let stale: Vec<String> = mounts
        .lines()
        .filter_map(|line| {
            let mut fields = line.split_whitespace();
            let source = fields.next().unwrap_or("");
            let mount_point = fields
                .next()
                .unwrap_or("")
                .replace("\\040", " ")
                .trim_end_matches('/')
                .to_string();
            let fstype = fields.next().unwrap_or("");
            (source == "none" && fstype == "tmpfs").then_some(mount_point)
        })
        .filter(|mount_point| !whitelisted(mount_point))
        .collect();
    if stale.is_empty() {
        return;
    }
    // 深度倒序：先卸 /a/b 再卸 /a，避免父路径先卸载后子路径解析不可达。
    let mut ordered = stale;
    ordered.sort_by_key(|path| std::cmp::Reverse(path.matches('/').count()));
    for mount_point in ordered {
        let Ok(c_root) = CString::new(mount_point.as_str()) else {
            continue;
        };
        // SAFETY: c_root 是 NUL 结尾的合法路径；MNT_DETACH 延迟卸载不阻塞。
        let detached = unsafe { libc::umount2(c_root.as_ptr(), libc::MNT_DETACH) } == 0;
        log::warn!(
            "stale view barrier detached root={} ok={}",
            mount_point,
            detached
        );
    }
}

fn log_companion_mount_perf(
    request: &CompanionMountRequest,
    is_success: bool,
    wait_ms: i64,
    mount_ms: i64,
    started_ms: i64,
) {
    let total_ms = monotonic_ms().saturating_sub(started_ms);
    if total_ms < mount_timing::COMPANION_MOUNT_SLOW_MS && is_success {
        return;
    }
    log::info!(
        "perf companion mount pkg={} pid={} uid={} ok={} allow={} ro={} map={} map_only={} wait_ms={} mount_ms={} total_ms={}",
        request.package_name,
        request.pid,
        request.uid,
        is_success,
        request.allowed_real_paths.len(),
        request.read_only_paths.len(),
        request.path_mappings.len(),
        request.is_mapping_mode_only,
        wait_ms,
        mount_ms,
        total_ms
    );
}

// 切换到目标进程的挂载命名空间
fn set_mount_namespace(pid: i32, ns_path: Option<&CStr>) -> bool {
    // 路径在 fork 之前就已经转换好，这里只做 open/setns，避免子进程再次堆分配。
    let Some(c_path) = ns_path else {
        log::error!("ns path invalid pid={}", pid);
        return false;
    };
    let fd = unsafe { open(c_path.as_ptr(), O_RDONLY | O_CLOEXEC) };
    if fd < 0 {
        let errno = last_errno();
        log::error!(
            "ns open failed pid={} errno={} {}",
            pid,
            errno,
            errno_text(errno)
        );
        return false;
    }
    let file = UniqueFd::new(fd);

    if unsafe { setns(file.get(), CLONE_NEWNS) } != 0 {
        let errno = last_errno();
        log::error!(
            "setns failed pid={} errno={} {}",
            pid,
            errno,
            errno_text(errno)
        );
        return false;
    }

    log::info!("entered ns pid={}", pid);
    let mut buf = [0u8; 256];
    let Some(self_ns_path) = c_str("/proc/self/ns/mnt") else {
        log::warn!("ns readlink path failed");
        return true;
    };
    let len = unsafe {
        readlink(
            self_ns_path.as_ptr(),
            buf.as_mut_ptr().cast(),
            buf.len() - 1,
        )
    };
    if len > 0 {
        buf[len.cast_unsigned()] = 0;
        let text = String::from_utf8_lossy(&buf[..len.cast_unsigned()]);
        log::info!("ns now={}", text);
    } else {
        let errno = last_errno();
        log::warn!(
            "ns read failed pid={} errno={} {}",
            pid,
            errno,
            errno_text(errno)
        );
    }
    true
}

fn wait_for_process_ready(pid: i32, user_id: i32, timeout_ms: i32) -> bool {
    let poll_interval_us: i32 = 5 * 1000;
    let timeout_us = timeout_ms * 1000;
    let mut elapsed_us = 0;

    while elapsed_us < timeout_us {
        if is_process_context_ready(pid) {
            // storage_mount 只用于调试日志，未开启调试日志时不做整份 mountinfo 的读取与扫描。
            if crate::logging::is_debug_logging_enabled() {
                let is_storage_mount_ready = is_process_storage_mount_ready(pid, user_id);
                log::debug!(
                    "proc ready pid={} wait_us={} storage_mount={}",
                    pid,
                    elapsed_us,
                    is_storage_mount_ready
                );
            }
            return true;
        }

        // SAFETY: 固定的正轮询间隔按微秒传值，调用不借用任何内存。
        unsafe { libc::usleep(poll_interval_us.cast_unsigned()) };
        elapsed_us += poll_interval_us;
    }

    log::warn!(
        "proc ready timeout pid={} ms={} ctx=false storage_mount=false",
        pid,
        timeout_ms
    );
    false
}

// 轮询目标进程 SELinux 上下文，等待脱离 zygote 状态
fn is_process_context_ready(pid: i32) -> bool {
    let attr_path = format!("/proc/{}/attr/current", pid);

    let Ok(c_path) = std::ffi::CString::new(attr_path) else {
        log::warn!("attr path invalid pid={}", pid);
        return false;
    };

    let fd = unsafe { open(c_path.as_ptr(), O_RDONLY | O_CLOEXEC) };
    if fd < 0 {
        let errno = last_errno();
        log::warn!(
            "attr open failed pid={} errno={} {}",
            pid,
            errno,
            errno_text(errno)
        );
        return false;
    }
    let file = UniqueFd::new(fd);
    let mut buf = [0u8; 256];
    // SAFETY: file 在 read 返回前持有描述符，读取上限取自目标缓冲区自身的容量。
    let n = unsafe { read(file.get(), buf.as_mut_ptr().cast::<c_void>(), buf.len() - 1) };
    if n < 0 {
        let errno = last_errno();
        log::warn!(
            "attr read failed pid={} errno={} {}",
            pid,
            errno,
            errno_text(errno)
        );
        return false;
    }
    if n == 0 {
        return false;
    }
    let Ok(text) = std::str::from_utf8(&buf[..n.cast_unsigned()]) else {
        log::warn!("attr not utf8 pid={} bytes={}", pid, n);
        return false;
    };
    let context = text.trim();
    if context.contains("zygote") {
        return false;
    }
    log::debug!("proc ctx ready pid={} ctx={}", pid, context);
    true
}

fn is_process_storage_mount_ready(pid: i32, user_id: i32) -> bool {
    let path = format!("/proc/{}/mountinfo", pid);
    let Ok(content) = std::fs::read_to_string(&path) else {
        let errno = last_errno();
        log::warn!(
            "mountinfo read failed pid={} errno={} {}",
            pid,
            errno,
            errno_text(errno)
        );
        return false;
    };
    let storage_user = format!(" /storage/emulated/{user_id} ");
    let mnt_user = format!(" /mnt/user/{user_id}/emulated/{user_id} ");
    let has_storage = content
        .lines()
        .any(|line| line.contains(" /storage/emulated ") || line.contains(&storage_user));
    let has_mnt_user = content.lines().any(|line| line.contains(&mnt_user));
    if has_storage && has_mnt_user {
        log::debug!("proc storage mount ready pid={} user={}", pid, user_id);
        return true;
    }
    false
}

// 父进程等待子进程挂载结果并回收子进程
fn handle_parent_process(child: i32, sock: c_int, primary_timeout_sec: i64) -> bool {
    set_recv_timeout(sock, child, primary_timeout_sec);

    let mut result: i32 = -1;
    let expected_size = std::mem::size_of::<i32>().cast_signed();
    let mut n = recv_result(sock, &mut result);
    let mut should_reap_nonblocking = false;

    // 主超时未拿到结果时按 SIGTERM -> grace -> SIGKILL 渐进推进，
    // 避免在子进程仍持有 mount writer 时立刻 SIGKILL 损伤 FUSE 状态。
    if n != expected_size {
        log_recv_failure(child, n, expected_size, "primary");
        log_child_diagnostics(child, "primary_timeout");

        if unsafe { kill(child, SIGTERM) } != 0 {
            let errno = last_errno();
            log::warn!(
                "term child failed child={} errno={} {}",
                child,
                errno,
                errno_text(errno)
            );
        }

        set_recv_timeout(
            sock,
            child,
            mount_timing::COMPANION_PARENT_RECV_GRACE_TIMEOUT_SEC,
        );
        n = recv_result(sock, &mut result);
        if n == expected_size {
            log::warn!("child late result child={} ret={}", child, result);
        } else {
            log_recv_failure(child, n, expected_size, "grace");
            log_child_diagnostics(child, "grace_timeout");
            log::warn!("child stuck after term child={} forcing kill", child);
            should_reap_nonblocking = true;
            if unsafe { kill(child, SIGKILL) } != 0 {
                let errno = last_errno();
                log::warn!(
                    "kill child failed child={} errno={} {}",
                    child,
                    errno,
                    errno_text(errno)
                );
            }
        }
    }
    unsafe { close(sock) };

    reap_child(child, should_reap_nonblocking);

    let is_success = result == 0;
    if is_success {
        update_redirect_stats();
    } else {
        log::warn!("mount failed child={} recv={} ret={}", child, n, result);
    }
    is_success
}

fn reap_child(child: i32, nonblocking: bool) {
    use crate::platform::child_wait::{self, ChildExit};
    if nonblocking {
        // 有界等待约 200ms（与改造前 20×10ms 复查同预算），由 pidfd 退出事件唤醒。
        match child_wait::wait_child_exit(child, 200) {
            ChildExit::Exited(code) => {
                log::info!("child reaped child={} status=exit={}", child, code);
            }
            ChildExit::Signaled(signal) => {
                log::info!("child reaped child={} status=sig={}", child, signal);
            }
            ChildExit::Failed(errno) => {
                log::warn!(
                    "waitpid failed child={} errno={} {}",
                    child,
                    errno,
                    errno_text(errno)
                );
            }
            ChildExit::TimedOut => {
                defer_child_reap(child);
                log::warn!(
                    "child not reaped child={} status=still_running reason=nonblocking_timeout",
                    child
                );
            }
        }
        return;
    }
    let mut status: c_int = 0;
    // SAFETY: waitpid 的状态输出指向独立的本地 c_int，系统调用返回前始终可写。
    let wait_ret = unsafe { waitpid(child, &raw mut status, 0) };
    if wait_ret < 0 {
        let errno = last_errno();
        log::warn!(
            "waitpid failed child={} errno={} {}",
            child,
            errno,
            errno_text(errno)
        );
        return;
    }
    log::info!(
        "child reaped child={} status={} raw={}",
        child,
        decode_wait_status(status),
        status
    );
}

#[cfg(test)]
#[path = "../../tests/native-unit/companion_reaping.rs"]
mod reaping_tests;

#[cfg(test)]
#[path = "../../tests/native-unit/companion_transaction.rs"]
mod transaction_tests;

fn log_recv_failure(child: i32, n: isize, expected: isize, phase: &str) {
    if n < 0 {
        let errno = last_errno();
        log::warn!(
            "recv result failed child={} phase={} errno={} {}",
            child,
            phase,
            errno,
            errno_text(errno)
        );
    } else {
        log::warn!(
            "recv result short child={} phase={} recv={} want={}",
            child,
            phase,
            n,
            expected
        );
    }
}

fn cleanup_previous_companion_mounts(state_path: &str, request: &CompanionMountRequest) {
    let Ok(content) = std::fs::read_to_string(state_path) else {
        return;
    };
    let mut targets = content
        .lines()
        .filter_map(|line| line.strip_prefix("target="))
        .filter(|target| !target.is_empty())
        .map(str::to_owned)
        .collect::<Vec<_>>();
    // path_mappings 形态切换时旧 state 可能只记录子映射目标；把全部存储别名根
    // 纳入清理，避免旧视图根继续压在新映射层上。
    if !request.path_mappings.is_empty() && request.uid >= 0 {
        targets.extend(crate::platform::paths::storage_alias_roots_for_user(
            crate::platform::user_id_from_uid(request.uid),
        ));
    }
    targets.sort_by_key(|target| std::cmp::Reverse(target.len()));
    targets.dedup();
    for target in targets {
        let Ok(c_target) = CString::new(target.as_str()) else {
            continue;
        };
        // SAFETY: c_target 是合法的 NUL 结尾路径，当前子进程已进入目标应用挂载命名空间。
        if unsafe { libc::umount2(c_target.as_ptr(), libc::MNT_DETACH) } == 0 {
            log::info!(
                "companion reload detached previous target={} pid={} pkg={}",
                target,
                request.pid,
                request.package_name
            );
        }
    }
    for line in content.lines() {
        let Some(value) = line.strip_prefix("fuse_child=") else {
            continue;
        };
        let Some((pid_text, start_text)) = value.split_once(':') else {
            continue;
        };
        let (Ok(pid), Ok(start_time_ticks)) = (pid_text.parse::<i32>(), start_text.parse::<u64>())
        else {
            continue;
        };
        if pid > 0 && crate::platform::is_process_instance_alive(pid, start_time_ticks) {
            crate::fuse_terminate::terminate_fuse_process(pid, Some(start_time_ticks));
        }
    }
    let _ = std::fs::remove_file(state_path);
}

// 子进程切换命名空间并执行实际挂载
fn handle_child_process(
    request: &CompanionMountRequest,
    plan: &CompanionMountForkPlan,
    barrier_fds: &[c_int],
) -> bool {
    if !set_mount_namespace(request.pid, plan.mount_namespace_path.as_deref()) {
        log::error!(
            "child setns failed pid={} pkg={}",
            request.pid,
            request.package_name
        );
        return false;
    }

    // Companion 也会处理同一 PID 的热重载请求，必须先回收上一轮状态文件中的
    // target/fuse_child。此前只有 daemon 路径执行 clear_previous_mounts，companion
    // 会在旧视图根和新映射层之上继续叠挂，完整场景的前置 MediaStore 场景因此会
    // 让 scenario 29 的旧进程同时命中请求路径与映射目标。
    cleanup_previous_companion_mounts(&plan.state_path, request);

    let mut mount_mgr = MountPlanner::new(
        &request.package_name,
        request.uid,
        &request.app_data_dir,
        &request.redirect_target,
        false,
    );
    mount_mgr.set_file_monitor_enabled(request.is_file_monitor_enabled);
    // FUSE 布局没有映射挂载动作，映射目标目录必须在这里（伴生进程以 root 运行）就建好：
    // 下载提供器等系统代写链路会先判定目标父目录是否存在，缺失即放弃写入，表现为
    // `Failed to create parent for …`（CI 场景 39 在 A14/A17 走 companion 路径时的现场）。
    // 与 daemon 侧同一实现，公共目录目标归 media_rw、已存在则不发任何元数据调用。
    mount_mgr.prepare_mapping_target_dirs(&request.path_mappings, request.uid);

    let scoped_fuse_roots = plan.scoped_fuse_roots.as_slice();
    // 残留屏障清扫（必须在挂载动作之前、setns 之后）：白名单用 barrier 集合（与
    // execute 层挂载同源），不能用收敛后的 scoped_fuse_roots——宿主在位时后者收敛成
    // 存储根，会把 execute 层刚挂好的屏障误判成残留拆掉（应用视图裸奔 → ENOENT）。
    detach_stale_barriers_not_in(&plan.barrier_roots);
    // 必须先摘屏障再接入视图：视图根一旦落到这些路径上方，屏障就再也摘不掉了
    // （见 open_fail_closed_barrier_fds 上方注释）。这里与下面的视图接入只隔几行，
    // 暴露窗口从"秒级"缩到"毫秒级"；失败路径由父进程重新压回屏障。
    detach_inherited_fail_closed_barriers(
        &plan.barrier_roots,
        barrier_fds,
        &request.package_name,
        request.pid,
    );
    // 系统视图克隆必须在这里取：**本模块任何挂载落地之前**。落地之后经任何路径解析
    // `<...>/emulated/<user>` 都会走到我们自己的宿主会话，root 请求没有会话策略
    // （`fallback_deny`）→ lookup ENOENT，自有私有目录的恢复 bind 会稳定失败。
    let user_id = crate::platform::user_id_from_uid(request.uid);
    if let Some(clone) = crate::mount::SystemViewClone::capture(user_id) {
        mount_mgr.set_system_view_clone(clone);
    }

    let cleared_system_view_before_preattach =
        if shared_host_preattach_candidate(request, scoped_fuse_roots)
            && crate::system_fuse_view::should_clear_system_fuse_view_for_platform()
        {
            crate::system_fuse_view::log_view_stack_for_package(
                request.uid,
                &request.package_name,
                "before_shared_host_preattach",
            );
            crate::system_fuse_view::clear_system_fuse_view_for_package(
                request.uid,
                &request.package_name,
            );
            true
        } else {
            false
        };
    // 共享宿主必须先于 namespace 重定向接管存储根，避免 SQLite 在接管前打开
    // 重定向沙盒中的旧副本。
    // 这里是**唯一**的宿主接入点：规划阶段一律 bind，事后再接会在已 bind 的目标上叠一层
    // FUSE，清理时按路径只能摘栈顶，底层 bind 会残留成永久叠挂。
    let preattached_host = preattach_shared_host(request, scoped_fuse_roots);
    // 无规则短路标记必须贯穿整个成功分支：短路只挡住了 planner 完整路径，
    // 若成功分支照常执行，非空的规划根（monitor_only 请求的存储视图根）
    // 仍会驱动宿主接入尝试（2026-10-30 issue #2 报告者
    // test15 实测：监视开启时 90 个未配置应用被接管、MT 写 sdcard 失败——
    // 正是短路要阻止的行为）。
    let no_rules_short_circuit = preattached_host.is_err()
        && !crate::fuse_redirect::config::mount_request_has_policy_rules(request);
    if no_rules_short_circuit {
        // 无规则请求没有挂载需求：前面的旧 state 清理已执行，之后必须直接返回，
        // 不进入 namespace fallback、私有目录恢复或 state/ledger 落账。若 state 缺失
        // 但 ledger 仍登记挂载，当前 companion 清理路径无法按 mount-id/source 安全
        // 摘层。允许从 ledger 恢复清理的前提是当前 namespace 中每个 mount point
        // 的栈顶仍精确匹配 ledger 的 mount_id+source；否则保留账本并 fail-closed。
        if let Some(ledger) = crate::mount_ledger::load(&request.package_name, request.pid) {
            for recorded in &ledger.mounts {
                let Some(top) =
                    crate::mount_ledger::topmost_live_mount(request.pid, &recorded.mount_point)
                else {
                    continue;
                };
                if top.mount_id != recorded.mount_id || top.source != recorded.source {
                    log::warn!(
                        "companion no-rules cleanup refused: ledger mount not topmost-owned pid={} pkg={} target={} recorded_id={} live_id={}",
                        request.pid,
                        request.package_name,
                        recorded.mount_point,
                        recorded.mount_id,
                        top.mount_id
                    );
                    return false;
                }
                let Ok(c_target) = CString::new(recorded.mount_point.as_str()) else {
                    return false;
                };
                // SAFETY: c_target 是当前 setns 命名空间内已校验过的挂载路径。
                if unsafe { libc::umount2(c_target.as_ptr(), libc::MNT_DETACH) } != 0 {
                    log::warn!(
                        "companion no-rules cleanup detach failed pid={} pkg={} target={} errno={}",
                        request.pid,
                        request.package_name,
                        recorded.mount_point,
                        last_errno()
                    );
                    return false;
                }
            }
            let still_live = ledger.mounts.iter().any(|recorded| {
                crate::mount_ledger::live_mounts_at(request.pid, &recorded.mount_point)
                    .iter()
                    .any(|live| {
                        live.mount_id == recorded.mount_id && live.source == recorded.source
                    })
            });
            if still_live {
                return false;
            }
            if !crate::mount_ledger::remove(&request.package_name, request.pid) {
                return false;
            }
        }
        log::debug!(
            "companion no-rules request skipped mount pid={} pkg={}",
            request.pid,
            request.package_name
        );
        return true;
    }
    let is_success = if preattached_host.is_ok() {
        true
    } else if request.is_monitor_only {
        mount_mgr.ensure_mount_namespace_prepared()
    } else if request.is_mapping_mode_only {
        log::info!("map-only mount count={}", request.path_mappings.len());
        mount_mgr.apply_path_mappings_only(
            &request.path_mappings,
            &request.sandboxed_paths,
            &request.read_only_paths,
            // 第四个参数是「由 FUSE 覆盖、规划阶段跳过 bind」的根。scoped 会话已退役，
            // 只剩共享宿主能提供 FUSE；接入成功时不会走到这里，走到这里就是纯 bind，
            // 因此一律传空，不留任何悬空根。
            &[],
        )
    } else {
        mount_mgr.apply_sdcard_redirect(
            &request.allowed_real_paths,
            &request.excluded_real_paths,
            &request.read_only_paths,
            &request.path_mappings,
            &[],
        )
    };

    // 注意：屏障裸奔检测不能放在这里——非 preattach 路径的 FUSE 会话在成功分支内
    // 才接入，此处屏障必然裸奔，在此判定会把每次正常挂载误判为失败。检测位于成功
    // 分支尾部（conclude_scoped_mount 之前、send_mount_result 之前），且只对真的
    // 建立了 FUSE 会话的轮次生效：纯 bind 轮次没有「等 FUSE 压上来」这个前提。
    if !is_success {
        log::warn!(
            "child mount failed pid={} pkg={} map_only={}",
            request.pid,
            request.package_name,
            request.is_mapping_mode_only
        );
    } else {
        let fuse_roots = scoped_fuse_roots;
        log_scoped_mount_roots(
            "hybrid fuse",
            &request.package_name,
            request.pid,
            fuse_roots,
        );
        // 与 daemon 侧同源：闸门判定用同一个函数，只是在这里取出来让 selection_reason 能区分
        // 「能力未放行」与「规则本来不需要 FUSE 根」。
        let gate_allowed = crate::fuse_redirect::config::scoped_mount_allowed_for_scope(
            &request.package_name,
            request.storage_backend_mode,
        );
        // 宿主真的把存储视图根盖住时（本轮新建或既有层已在服务），`Android/data|media|obb`
        // 由 FUSE 数据面自理，不能再叠一层系统视图 bind；纯 bind 轮次则相反，必须恢复
        // 私有目录。
        let host_covers_view = preattached_host.is_ok();
        let view_root_for_private = {
            let user_id = platform::user_id_from_uid(request.uid);
            platform::paths::storage_user_root_for_user(user_id)
        };
        let (fuse_children, attempt, host_skip) = match preattached_host {
            Ok(state) => (vec![state], ScopedMountAttempt::Ready, None),
            Err(reason) => {
                if !fuse_roots.is_empty() && reason.counts_as_attempt_failure() {
                    // 规则本该有 FUSE 视图，而且这次是真的尝试过并失败：计入预算。
                    (Vec::new(), ScopedMountAttempt::Failed, Some(reason))
                } else if !fuse_roots.is_empty() {
                    // 根不满足接入条件 / 宿主尚未就绪：属「没试」，不计失败预算，
                    // 否则一次开机风暴就能把该应用的后续尝试全部锁死。
                    (Vec::new(), ScopedMountAttempt::GateBlocked, Some(reason))
                } else if gate_allowed {
                    (Vec::new(), ScopedMountAttempt::NoRootsNeeded, None)
                } else {
                    (Vec::new(), ScopedMountAttempt::GateBlocked, None)
                }
            }
        };
        if let Some(reason) = host_skip {
            // 与 daemon 侧同一行口径：规则本该走 FUSE，但视图没建起来。附带设备节点、
            // 会话与宿主三段事实，现场一眼区分「设备不支持 / 配置无规则 / 策略没登记 /
            // 接入失败」。
            log::warn!(
                "companion fuse view unavailable reason={} fallback=namespace_bind pid={} pkg={} planned_roots={} fuse_device={} capability={} host_session={}",
                reason.as_str(),
                request.pid,
                request.package_name,
                fuse_roots.len(),
                crate::fuse_redirect::config::fuse_device_present(),
                crate::fuse_redirect::config::fuse_capability_as_str(
                    crate::fuse_redirect::config::fuse_capability()
                ),
                crate::fuse_host::read_host_session_view().is_some()
            );
        }
        // 与 daemon 侧同源、同顺序：挂载完成后按平台需要摘掉系统 MediaProvider 的 app data
        // isolation FUSE 视图，再补回被 MNT_DETACH 级联摘掉的映射子路径 bind。摘除逻辑此前只
        // 写在 daemon 路径里，走 companion 的应用（普通应用正是这条）在 x86_64 Android 13/14
        // 上继续失败。顺序约束见 crate::system_fuse_view 模块文档。
        if !cleared_system_view_before_preattach
            && crate::system_fuse_view::should_clear_system_fuse_view_for_platform()
        {
            crate::system_fuse_view::log_view_stack_for_package(
                request.uid,
                &request.package_name,
                "before_clear",
            );
            crate::system_fuse_view::clear_system_fuse_view_for_package(
                request.uid,
                &request.package_name,
            );
            if !request.path_mappings.is_empty() {
                mount_mgr.reapply_path_mappings_only(&request.path_mappings);
            }
            crate::system_fuse_view::log_view_stack_for_package(
                request.uid,
                &request.package_name,
                "after_clear",
            );
        }
        // 自有媒体目录恢复必须放在**所有存储根挂载动作之后**。此前它写在
        // `apply_sdcard_redirect` 内部（早于宿主接入），随后 srx FUSE
        // 覆盖存储根会把子 bind 整体遮蔽——同一构建时而生效时而丢失（真机 2026-10-25：
        // 支付宝连续几次挂载里只有 preattach 那次留下 bind）。放在这里对
        // preattach / scoped / namespace fallback 三种形态统一生效。
        //
        // 语义：`Android/media/<pkg>` 若留在 srx 宿主 FUSE 内，后端是 f2fs 直连；未接管的
        // 消费方（MediaProvider 自身、跨包管理器、Shizuku/shell）经系统 MediaProvider FUSE
        // 访问同一物理文件时属于另一层内核缓存，SQLite 的 `-shm` mmap 与页内锁跨不过去，
        // WAL 被判无效后回滚到上一次 checkpoint 的主库（真机 XRadiant 主库落到 4096B 空页）。
        // scoped 根透传给 data/obb 的覆盖跳过判据（FUSE 数据面自理自有私有路径）。
        // 走到这里时存储根要么已由宿主覆盖（不会执行到本行），要么就是纯 namespace bind，
        // 没有任何 FUSE 层压着 `Android/data|media|obb`，私有目录恢复按「无覆盖」处理。
        let private_skip_roots: Vec<String> = if host_covers_view {
            vec![view_root_for_private]
        } else {
            Vec::new()
        };
        let restored_own_private = mount_mgr.restore_own_private_system_view(&private_skip_roots);
        log::info!(
            "own private system view restored count={} pkg={} pid={}",
            restored_own_private,
            request.package_name,
            request.pid
        );
        // 锚点用完即摘：它只是映射源与元数据换算的临时真实视图，不承载任何应用可见
        // 路径。留在应用挂载表里就是一条模块私有路径（`tmp/real_storage/<user>`），
        // 也就是 namespace 后端唯一剩下的字符串痕迹。已建立的映射层各自持有超级块与
        // dentry 引用，摘除不影响内容与访问。
        mount_mgr.detach_real_storage_anchor();
        let mounted_targets = mount_mgr.take_mounted_targets();
        // 新进程首次接入存储视图时的属主交接修复（挂载应答前同步执行）：原生
        // FUSE（未映射路径、namespace 回退、未挂载窗口）要求应用私有子树属主是
        // 应用 uid，而 MediaProvider 代写会留下 media_rw 属主条目（真机 2026-10-17
        // 反馈：A17 上仅映射应用探测自有 Telegram 目录、Unity 游戏读存档全部
        // EACCES）。companion 路径绕过 daemon 子进程，必须与 daemon fork 路径
        // 一样在应答前修复——真机 2026-10-18 实测 mapping_mode_only 应用的挂载
        // 普遍走本路径，只挂 daemon fork 会完全漏修。只对「无 mount identity
        if !mount_state::write_mount_state(request, plan, &mounted_targets, &fuse_children) {
            // 状态写失败必须按失败返回：没有账本的层没有任何归属判据，成功回包还会让
            // 应用误判已重定向。先摘本轮 bind 层，再回滚 FUSE 目标（宿主会话跨应用
            // 共享，回滚只卸载目标、不终止宿主进程），最后回包 -1 并结束本次挂载。
            let detached = crate::fuse_session::detach_round_mount_targets(&mounted_targets);
            log::warn!(
                "mount state save failed pid={} pkg={} rollback_mounts={} rollback_targets={}",
                request.pid,
                request.package_name,
                fuse_children.len(),
                detached
            );
            rollback_scoped_fuse_services(&fuse_children);
            return false;
        }
        // 账本与状态文件职责不同：状态文件回答"要摘哪些路径"，账本回答"那些挂载归谁"。
        // 这条路径此前只写状态文件、不写账本，于是走 companion 的应用在恢复流程与 doctor 里
        // 没有任何归属判据，只能退化成"按挂载源判定"这个较弱的判据。两条挂载路径必须都登记，
        // 否则同一件事在两条路径上的结果不一致——这正是本项目反复踩的坑。
        // 落盘失败的告警由 `record_mount_identity` 自己按 `path=companion` 输出，调用点不再
        // 各自拼一份，避免两条路径的失败口径再次分叉。
        let mut identity_targets = mounted_targets;
        identity_targets.extend(fuse_children.iter().map(|state| state.target.clone()));
        crate::mount_ledger::record_mount_identity(
            "companion",
            &request.package_name,
            request.pid,
            &identity_targets,
        );
        // 坍缩形态的屏障处置：按遍历感知判定——被视图根 FUSE 遮蔽的兄弟屏障不可达
        // 且无害（Inert），只有压在同挂载点 srx FUSE 之上的残留屏障才真正回收。
        // 屏障处置无条件执行（不再以「是否存在 FUSE 会话」为前提）：纯 bind 轮次的存储根
        // bind 同样会把屏障压到栈顶之下（Inert），没被压住的残留屏障必须摘除——留着它
        // 应用看到的就是只读空目录。处置本身按 mountinfo 遍历判定，不会误摘活层。
        let session_devs = session_fuse_devs(
            &fuse_children
                .iter()
                .map(|state| state.target.clone())
                .collect::<Vec<_>>(),
        );
        dispose_barriers_after_view_mount(
            &plan.barrier_roots,
            &request.package_name,
            request.pid,
            &session_devs,
        );
        // 屏障裸奔检测：只有本轮真的建立了 FUSE 会话时才做。判据是「每个屏障根的栈顶
        // 已被 srx FUSE 覆盖」——会话建立后又被判失败的形态里，屏障（只读空 tmpfs）会
        // 裸奔在栈顶，应用写入 ENOENT/EROFS 且重启无效（同 namespace）。纯 bind 轮次
        // 没有「等 FUSE 压上来」这个前提，套同一判据必然把每次正常挂载判成失败。
        if !fuse_children.is_empty() {
            // 覆盖判定按屏障根逐个做祖先回退（坍缩后屏障根自身在 mounts 里没有
            // 条目，只按挂载点精确匹配会漏掉子路径上的暴露屏障）。
            let exposed_check_roots: &[String] = if plan.barrier_roots.is_empty() {
                scoped_fuse_roots
            } else {
                &plan.barrier_roots
            };
            for root in exposed_check_roots {
                // 覆盖判定按 mountinfo 遍历模拟（扁平 /proc/mounts 表达不了挂载树
                // 父子可达性，坍缩形态下被视图根遮蔽的兄弟屏障会被误判成裸奔）。
                if !is_storage_path_served_by_module_fuse_traversal(root, &session_devs) {
                    let mounts_at_check = std::fs::read_to_string("/proc/self/mounts").map_or_else(
                        |error| format!("mounts read failed: {}", error),
                        |content| {
                            content
                                .lines()
                                .filter(|line| {
                                    line.contains("/storage/emulated") || line.contains("srx_fuse")
                                })
                                .collect::<Vec<_>>()
                                .join(" | ")
                        },
                    );
                    log::error!(
                        "barrier exposed without fuse cover root={} pkg={} pid={} mounts_at_check={}",
                        root,
                        request.package_name,
                        request.pid,
                        mounts_at_check
                    );
                    return false;
                }
            }
        }
        // 与 daemon 侧同源、同位置：挂载结论（能力快照与 backend_effective 选择日志）紧挨
        // 成功回包产生，不提前登记。写状态失败会把本轮挂载整轮摘除，结论提前写下去等于宣称
        // 一个已经不存在的 backend，现场与能力快照都会被误导；回滚轮次只留回滚告警。
        conclude_scoped_mount(ScopedMountReport {
            package_name: &request.package_name,
            pid: request.pid,
            requested_mode: request.storage_backend_mode,
            log_prefix: "hybrid fuse",
            roots_planned: fuse_roots.len(),
            sessions: fuse_children.len(),
            attempt,
            ready_reason: "companion_scoped_mount_ready",
            failed_reason: "companion_scoped_mount_failed",
            unavailable_reason: host_skip.map(|reason| reason.as_str()),
        });
        return true;
    }
    log::info!(
        "companion mount {} pid={}",
        if is_success { "ok" } else { "fail" },
        request.pid
    );

    is_success
}

/// 在任何 namespace 重定向前接入共享宿主，避免应用先打开重定向沙盒中的文件。
/// 只有 Auto 模式且规划根已经收敛为整棵用户存储视图时才提前接管；预接管仅尝试
/// 共享宿主，失败后由后续挂载流程启动 scoped 会话。
fn preattach_shared_host(
    request: &CompanionMountRequest,
    scoped_fuse_roots: &[String],
) -> Result<FuseMountState, HostSessionSkip> {
    if !shared_host_preattach_candidate(request, scoped_fuse_roots) {
        return Err(preattach_skip_reason(request));
    }
    let user_id = platform::user_id_from_uid(request.uid);
    // 与 daemon 侧同源：接入目标取视图根，用户根只用于私有目录恢复与状态判定。
    let attach_root = crate::fuse_redirect::config::host_attach_root_for_user(user_id);

    let Some(view) = crate::fuse_host::read_host_session_view() else {
        return Err(HostSessionSkip::NoSharedHost);
    };
    if !crate::fuse_host::can_attach_app(request.uid, &attach_root) {
        return Err(HostSessionSkip::AttachGateClosed);
    }
    if view.policy_fingerprints.get(&request.uid.cast_unsigned())
        != Some(&request.policy_fingerprint)
    {
        return Err(HostSessionSkip::PolicyRegistrationFailed);
    }
    // 视图根已被**当前**宿主会话服务（daemon reconcile 抢先挂好或上一轮保留）：本轮不再
    // 叠层，但仍按宿主挂载记账，否则状态文件里没有这条目标、下一轮清理会漏摘。
    if crate::fuse_host::host_storage_aliases_current(
        &attach_root,
        crate::platform::user_id_from_uid(request.uid),
        &view.dev,
    ) {
        log::info!(
            "shared host preattach skipped, current host layer already serving pid={} pkg={} target={}",
            request.pid,
            request.package_name,
            attach_root
        );
        return Ok(FuseMountState {
            target: attach_root,
            child: 0,
            child_start_time_ticks: 0,
            host_session: Some((view.child_pid, view.child_start_time_ticks)),
        });
    }
    let Some(state) = try_bind_to_fuse_host(&view, request, &attach_root) else {
        return Err(HostSessionSkip::AttachFailed);
    };
    log::info!(
        "companion shared host preattached pid={} pkg={} target={}",
        request.pid,
        request.package_name,
        attach_root
    );
    Ok(state)
}

fn scoped_fuse_mount_roots(request: &CompanionMountRequest) -> Vec<String> {
    let roots = crate::fuse_redirect::scoped_fuse_mount_roots_for_request(request);
    // 规划根只用于「这次本来需要 FUSE 覆盖的路径有哪些」这一诊断结论，以及宿主接入
    // 候选判定（候选要求规划根恰好是整棵存储视图根）。真正承载数据面的是共享宿主会话，
    // 不再是 per-app scoped 会话。
    //
    // Auto 模式下把按目录根收敛成存储视图根：宿主会话按 uid 持有同一份规则，一个整根
    // 会话即可表达相同语义。区别只在发现方式——companion 与 daemon 无共享内存，靠快照
    // 等待「宿主在位 + 本 uid 已被 daemon 预登记」，等待发生在挂载应答返回之前，一次挂载
    // 到位；快照缺失或处于失败冷却期时保持按目录规划，此时不会接入，最终按 bind 表达。
    //
    // 存在私有 fs 侧映射时保持按目录规划（与 daemon 侧同源判定）：宿主策略层只覆盖
    // 存储视图，target 在视图外的映射会被宿主忽略，写入穿透到默认重定向根（真机实证：
    // scenario 35 的 Download/X → /data/user/0/<pkg>/no_backup 在收敛路径下落到
    // sdcard 沙盒）。这类映射只能靠 namespace bind 完整表达。
    if crate::domain::mappings_need_namespace_mount(
        request.uid,
        &request.app_data_dir,
        &request.redirect_target,
        &request.path_mappings,
    ) {
        return roots;
    }
    if roots.is_empty()
        || !matches!(
            request.storage_backend_mode,
            crate::config::StorageBackendMode::Auto
        )
    {
        return roots;
    }
    let Some(_view) =
        crate::fuse_host::wait_for_host_session_view(request.uid, request.policy_fingerprint)
    else {
        log::info!(
            "fuse host wait not ready roots={} mode={} pid={} pkg={}",
            roots.len(),
            request.storage_backend_mode.as_str(),
            request.pid,
            request.package_name
        );
        return roots;
    };
    let user_id = crate::platform::user_id_from_uid(request.uid);
    let view_root = platform::paths::storage_user_root_for_user(user_id);
    if roots.len() == 1
        && platform::paths::normalize_syntax(&roots[0])
            == platform::paths::normalize_syntax(&view_root)
    {
        return roots;
    }
    log::info!(
        "fuse host preferred collapse roots={} -> view root pid={} pkg={}",
        roots.len(),
        request.pid,
        request.package_name
    );
    vec![view_root]
}

/// 预接入闸门未放行时的原因归类（只用于日志与能力快照，不参与任何行为分支）。
///
/// 三个原因的区分很关键，否则现场只能看到一句 `attach_gate_closed`：
/// - `no_policy_rules`：请求本身没有任何策略（mapping_mode_only / monitor_only 且无规则）；
/// - `no_explicit_rules`：全隔离配置（deny-all + 沙盒），是**有意义的策略**，但当前闸门不放行；
/// - `attach_gate_closed`：有显式规则却仍不是候选——规划根不是整棵存储视图根，
///   或含必须靠 namespace bind 才能表达的私有 fs 侧映射。
fn preattach_skip_reason(request: &CompanionMountRequest) -> HostSessionSkip {
    if !crate::fuse_redirect::config::mount_request_has_policy_rules(request) {
        return HostSessionSkip::NoPolicyRules;
    }
    if !crate::fuse_redirect::config::mount_request_has_explicit_rules(request) {
        return HostSessionSkip::NoExplicitRules;
    }
    HostSessionSkip::AttachGateClosed
}

fn shared_host_preattach_candidate(
    request: &CompanionMountRequest,
    scoped_fuse_roots: &[String],
) -> bool {
    // 无任何策略规则的请求不预接宿主视图：与 daemon 侧
    // （daemon_mount::shared_host_preattach_candidate）同源的闸门。未配置应用/
    // 无规则系统链路接入后宿主策略 deny_all，应用视图变空目录、写入全被拒
    // （2026-10-30 issue #2 报告者 test14 实测：未配置任何应用仍有 5 个进程
    // 被覆盖，MT 管理器写 sdcard 失败）。监视专用请求由显式监视策略放行并保持真实后端。
    if !crate::fuse_redirect::config::mount_request_has_explicit_rules(request) {
        return false;
    }
    // 与 daemon 侧同源的策略规则闸门：无规则的请求不预接宿主视图（接入后
    // 宿主对无规则 uid deny_all，未配置应用空目录/写入全拒）。
    if !crate::fuse_redirect::config::mount_request_has_policy_rules(request) {
        return false;
    }
    let is_auto = matches!(
        request.storage_backend_mode,
        crate::config::StorageBackendMode::Auto
    );
    let is_monitor_only = request.is_monitor_only && request.is_file_monitor_enabled;
    if !is_auto && !is_monitor_only {
        return false;
    }
    // 与 daemon 侧同源（crate::daemon_mount::shared_host_preattach_candidate）：存在
    // 私有 fs 侧映射时 preattach 成功会短路 planner，私有映射的命名空间 bind 挂载
    // 会被整体丢弃（真机实证：scenario 35 映射矩阵全失效）。命中时必须回落
    // planner 流程，由 planner 一边宿主接入一边物化私有映射。
    if crate::domain::mappings_need_namespace_mount(
        request.uid,
        &request.app_data_dir,
        &request.redirect_target,
        &request.path_mappings,
    ) {
        return false;
    }
    let user_id = platform::user_id_from_uid(request.uid);
    let storage_root = platform::paths::storage_user_root_for_user(user_id);
    scoped_fuse_roots.len() == 1
        && platform::paths::normalize_syntax(&scoped_fuse_roots[0])
            == platform::paths::normalize_syntax(&storage_root)
}

/// B2-b：把应用接入共享宿主 FUSE 会话（companion 路径）。
///
/// 跨命名空间的取句柄与 bind 都在 [`crate::fuse_host::attach_app_to_host`] 里，daemon 与
/// companion 共用同一份实现：这条路径上"bind 落在哪个命名空间"是唯一的关键点，两处各写
/// 一份最大的风险就是只有一处改对，而症状（应用静默失去重定向）不会报错。
///
/// 记账上必须与 scoped 会话区分：宿主会话跨应用共享，`child` 不能填宿主 pid，
/// 否则回滚会把它当本应用的子进程终止掉。
fn try_bind_to_fuse_host(
    view: &crate::fuse_host::HostSessionView,
    request: &CompanionMountRequest,
    mount_root: &str,
) -> Option<FuseMountState> {
    // companion 挂载子进程同样受父进程固定预算约束（primary 5s + 4s×根数，另有 1s 宽限）。
    // 接入平时亚秒完成；开机风暴期 FUSE 路径遍历可能远慢于平时，等待上限必须为 scoped
    // 回退留出完整的 FUSE_READY 周期，否则接入超时会顶穿父进程预算，子进程被 SIGKILL，
    // 这一轮挂载作废。按单根最坏预算取值（根数增加时预算同步增长，单根值始终安全）。
    let attach_timeout_sec = mount_timing::companion_parent_recv_budget_sec(1)
        .saturating_sub(mount_timing::FUSE_READY_TIMEOUT_SEC)
        .saturating_sub(1)
        .clamp(1, crate::fuse_host::HOST_ATTACH_TIMEOUT_SEC);
    let attached = crate::fuse_host::attach_app_to_host(
        view,
        mount_root,
        crate::platform::user_id_from_uid(request.uid),
        request.uid,
        attach_timeout_sec,
    )?;
    log::info!(
        "fuse host attach ok pid={} pkg={} target={} host={}",
        request.pid,
        request.package_name,
        attached.target,
        attached.host_pid
    );
    Some(FuseMountState {
        target: attached.target,
        child: 0,
        child_start_time_ticks: 0,
        host_session: Some((attached.host_pid, attached.host_start_time_ticks)),
    })
}

/// fork 之前在父进程算好的挂载计划。
///
/// 子进程只保留调用线程，不能依赖其它父线程在 fork 瞬间持有的 malloc arena 或全局锁，
/// 所以所有可以提前得到的路径字符串都放在这里，子进程直接复用已分配好的内容。
struct CompanionMountForkPlan {
    /// 需要交给 FUSE 服务接管的挂载根，父子进程共用同一份结果。
    scoped_fuse_roots: Vec<String>,
    /// execute 层 barrier 的挂载集合（scoped_fuse_mount_roots_for_request 原始结果）。
    /// 残留清扫的白名单以此为准：只清不在其中的屏障。
    barrier_roots: Vec<String>,
    /// 挂载状态文件路径。
    state_path: String,
    /// 挂载状态文件的临时写入路径。
    temp_state_path: String,
    /// 目标进程的 mount namespace 路径，已提前转换为 C 字符串。
    mount_namespace_path: Option<CString>,
}

impl CompanionMountForkPlan {
    fn build(request: &CompanionMountRequest) -> Self {
        let state_path = mount_state::state_file_path(request);
        let temp_state_path = crate::fuse_session::mount_state_temp_path(&state_path);
        // barrier 集合必须与 execute 层 mount_storage_view_barriers 的挂载集合同源
        // （scoped_fuse_mount_roots_for_request 的原始按目录结果），而不是本结构体的
        // scoped_fuse_roots——后者在 Auto+宿主在位时会收敛成存储视图根，白名单若用它，
        // 残留清扫会把 execute 层刚挂好的屏障拆掉（应用视图裸奔 → ENOENT）。
        let barrier_roots = crate::fuse_redirect::scoped_fuse_mount_roots_for_request(request);
        Self {
            scoped_fuse_roots: scoped_fuse_mount_roots(request),
            barrier_roots,
            state_path,
            temp_state_path,
            mount_namespace_path: CString::new(request.mount_namespace_path()).ok(),
        }
    }
}

// 通过 socketpair 创建子进程执行挂载操作
fn run_mount_in_forked_child(request: &CompanionMountRequest, barrier_fds: &[c_int]) -> bool {
    // fork 之后的子进程只保留调用线程。此时若再做堆分配、首次初始化或获取全局锁，
    // 可能因为其它父线程在 fork 瞬间持有 malloc arena 或全局锁而永久阻塞。
    // 因此把可以提前算出的字符串与路径列表全部在父进程算好，子进程只做 setns/mount/write。
    let plan = CompanionMountForkPlan::build(request);
    let scoped_fuse_root_count = plan.scoped_fuse_roots.len();
    let parent_timeout_sec =
        mount_timing::companion_parent_recv_primary_timeout_sec(scoped_fuse_root_count);
    log::info!(
        "mount prep pid={} uid={} pkg={} allow={} ro={} map={} map_only={} parent_recv_budget_sec={}",
        request.pid,
        request.uid,
        request.package_name,
        request.allowed_real_paths.len(),
        request.read_only_paths.len(),
        request.path_mappings.len(),
        request.is_mapping_mode_only,
        mount_timing::companion_parent_recv_budget_sec(scoped_fuse_root_count)
    );

    let mut sockets = [0; 2];
    let ret = unsafe { socketpair(AF_UNIX, SOCK_DGRAM, 0, sockets.as_mut_ptr()) };
    if ret != 0 {
        let errno = last_errno();
        log::error!(
            "socketpair failed pid={} pkg={} errno={} {}",
            request.pid,
            request.package_name,
            errno,
            errno_text(errno)
        );
        return false;
    }

    // 先在父进程走完私有日志通道初始化，避免子进程继承处于初始化中的 OnceLock 而永久阻塞。
    crate::logging::prepare_for_fork();
    let child = unsafe { libc::fork() };
    if child < 0 {
        let errno = last_errno();
        log::error!(
            "fork failed pid={} pkg={} errno={} {}",
            request.pid,
            request.package_name,
            errno,
            errno_text(errno)
        );
        unsafe {
            close(sockets[0]);
            close(sockets[1]);
        }
        return false;
    }

    if child > 0 {
        log::debug!("parent wait child={}", child);
        unsafe { close(sockets[1]) };
        return handle_parent_process(child, sockets[0], parent_timeout_sec);
    }

    log::debug!(
        "child start pid={} pkg={}",
        request.pid,
        request.package_name
    );
    unsafe { close(sockets[0]) };
    let sock = sockets[1];
    let is_success = handle_child_process(request, &plan, barrier_fds);
    // 所有早退共用一次回执和关闭，避免无规则等分支让父进程空等到超时。
    let replied = send_mount_result(sock, if is_success { 0 } else { -1 });
    // SAFETY: sock 仅属于当前 fork 子进程，发送结论后不再使用。
    unsafe { close(sock) };
    if !replied {
        log::warn!(
            "child send result failed pid={} pkg={}",
            request.pid,
            request.package_name
        );
    }
    // SAFETY: 当前分支运行在 fork 的子进程中，_exit 仅传回整数状态并跳过父进程的退出处理。
    unsafe { libc::_exit(i32::from(!is_success)) };
}

#[cfg(test)]
mod tests {
    use super::{
        BarrierDispose, ModuleFuseDevs, barrier_dispose_decision,
        is_storage_path_served_by_module_fuse_mountinfo_in, traverse_mountinfo,
    };

    /// 用例里的"本模块会话超级块"：`0:154` 是各 fixture 里会话层的 dev，`0:225` 是
    /// 系统 MediaProvider 的层——两者同名同源，只能靠 dev 区分。
    fn test_devs(list: &[&str]) -> ModuleFuseDevs {
        list.iter().map(|dev| (*dev).to_string()).collect()
    }

    // mountinfo 行构造辅助：id parent 前缀随机但要真实成对。
    // 33493=ns 根挂载；33494=系统 MediaProvider FUSE /storage/emulated；
    // 33513=共享宿主 srx FUSE /storage/emulated/0；33509-33512=execute 屏障。
    const COLLAPSED_MOUNTINFO: &str = concat!(
        "33493 1 259:40 / / rw,... - ext2 /dev/block/dm-40 rw,...\n",
        "33494 33493 0:225 / /storage/emulated rw,nosuid,nodev,noexec,noatime - fuse /dev/fuse rw,...\n",
        "33509 33494 0:726 / /storage/emulated/0/DCIM ro,nosuid,nodev,relatime - tmpfs none ro,seclabel,size=4096k\n",
        "33510 33494 0:727 / /storage/emulated/0/Android ro,nosuid,nodev,relatime - tmpfs none ro,seclabel,size=4096k\n",
        "33511 33494 0:728 / /storage/emulated/0/Download ro,nosuid,nodev,relatime - tmpfs none ro,seclabel,size=4096k\n",
        "33512 33494 0:729 / /storage/emulated/0/Pictures ro,nosuid,nodev,relatime - tmpfs none ro,seclabel,size=4096k\n",
        "33513 33494 0:154 / /storage/emulated/0 rw,nosuid,nodev,noatime - fuse /dev/fuse rw,nosuid,nodev,noexec,noatime,lazytime,user_id=0,group_id=0,allow_other\n",
    );

    // 真机 2026-10-15 误报回归：坍缩形态下屏障（33509-33512）与视图根 srx FUSE
    // （33513）是同一父挂载下的兄弟，路径遍历先进视图根 FUSE，屏障整只被遮蔽且
    // 按路径不可达（umount2 EINVAL/ENOENT），必须判「已覆盖」。
    #[test]
    fn collapsed_sibling_barriers_are_shadowed_and_served() {
        assert!(is_storage_path_served_by_module_fuse_mountinfo_in(
            COLLAPSED_MOUNTINFO,
            "/storage/emulated/0/DCIM",
            &test_devs(&["0:154"])
        ));
        assert!(is_storage_path_served_by_module_fuse_mountinfo_in(
            COLLAPSED_MOUNTINFO,
            "/storage/emulated/0/Android",
            &test_devs(&["0:154"])
        ));
        assert!(is_storage_path_served_by_module_fuse_mountinfo_in(
            COLLAPSED_MOUNTINFO,
            "/storage/emulated/0/Android/media/com.eg.android.AlipayGphone/XRadiant/log/",
            &test_devs(&["0:154"])
        ));
    }

    // 坍缩形态下被遮蔽屏障的处置必须是 Inert：不可达（umount2 必 EINVAL），保留无害。
    #[test]
    fn collapsed_sibling_barriers_dispose_inert() {
        let entries: Vec<_> = COLLAPSED_MOUNTINFO
            .lines()
            .filter_map(super::parse_mountinfo_line)
            .collect();
        let outcome = traverse_mountinfo(&entries, "/storage/emulated/0/DCIM");
        assert_eq!(
            barrier_dispose_decision(&outcome, &test_devs(&["0:154"])),
            BarrierDispose::Inert
        );
    }

    // 屏障裸奔形态：子路径遍历栈顶是只读 tmpfs 屏障，即便视图根有 srx FUSE 也必须
    // 判未覆盖——屏障真实可达并遮蔽其子树（这是 fail-closed 要拦的真形态）。
    // 与坍缩兄弟形态的区别：此处屏障的父挂载是 0 下的 FUSE（33513），遍历会穿过
    // FUSE 到达屏障。
    #[test]
    fn reachable_barrier_on_top_is_not_served() {
        let mountinfo = concat!(
            "33493 1 259:40 / / rw,... - ext2 /dev/block/dm-40 rw,...\n",
            "33494 33493 0:225 / /storage/emulated rw,... - fuse /dev/fuse rw,...\n",
            "33513 33494 0:154 / /storage/emulated/0 rw,... - fuse /dev/fuse rw,nosuid,nodev,noexec,noatime,lazytime,user_id=0,group_id=0,allow_other\n",
            "33599 33513 0:726 / /storage/emulated/0/Android ro,nosuid,nodev,relatime - tmpfs none ro,seclabel,size=4096k\n",
        );
        assert!(!is_storage_path_served_by_module_fuse_mountinfo_in(
            mountinfo,
            "/storage/emulated/0/Android",
            &test_devs(&["0:154"])
        ));
        assert!(!is_storage_path_served_by_module_fuse_mountinfo_in(
            mountinfo,
            "/storage/emulated/0/Android/media",
            &test_devs(&["0:154"])
        ));
    }

    // 同挂载点叠放：FUSE 压在屏障之上（文件序在后的为栈顶），判已覆盖。
    #[test]
    fn stacked_fuse_on_top_of_barrier_is_served() {
        let mountinfo = concat!(
            "33493 1 259:40 / / rw,... - ext2 /dev/block/dm-40 rw,...\n",
            "33510 33493 0:727 / /storage/emulated/0/Android ro,... - tmpfs none ro,...\n",
            "33513 33493 0:154 / /storage/emulated/0/Android rw,... - fuse /dev/fuse rw,nosuid,nodev,noexec,noatime,lazytime,user_id=0,group_id=0,allow_other\n",
        );
        assert!(is_storage_path_served_by_module_fuse_mountinfo_in(
            mountinfo,
            "/storage/emulated/0/Android",
            &test_devs(&["0:154"])
        ));
    }

    // 残留形态：屏障压在同挂载点 srx FUSE 之上（屏障文件序在后），判未覆盖且处置
    // 为 Detach——拆掉屏障即可恢复 FUSE 服务。
    #[test]
    fn barrier_on_top_of_fuse_requires_detach() {
        let mountinfo = concat!(
            "33493 1 259:40 / / rw,... - ext2 /dev/block/dm-40 rw,...\n",
            "33513 33493 0:154 / /storage/emulated/0/Android rw,... - fuse /dev/fuse rw,nosuid,nodev,noexec,noatime,lazytime,user_id=0,group_id=0,allow_other\n",
            "33510 33493 0:727 / /storage/emulated/0/Android ro,... - tmpfs none ro,...\n",
        );
        assert!(!is_storage_path_served_by_module_fuse_mountinfo_in(
            mountinfo,
            "/storage/emulated/0/Android",
            &test_devs(&["0:154"])
        ));
        let entries: Vec<_> = mountinfo
            .lines()
            .filter_map(super::parse_mountinfo_line)
            .collect();
        let outcome = traverse_mountinfo(&entries, "/storage/emulated/0/Android");
        assert_eq!(
            barrier_dispose_decision(&outcome, &test_devs(&["0:154"])),
            BarrierDispose::Detach
        );
    }

    // 无任何 srx FUSE（连祖先都没有）时判未覆盖，保持 fail-closed 语义。
    #[test]
    fn path_without_any_srx_fuse_is_not_served() {
        let mountinfo = concat!(
            "33493 1 259:40 / / rw,... - ext2 /dev/block/dm-40 rw,...\n",
            "33494 33493 0:225 / /storage/emulated rw,... - fuse /dev/fuse rw,...\n",
        );
        assert!(!is_storage_path_served_by_module_fuse_mountinfo_in(
            mountinfo,
            "/storage/emulated/0/Android",
            &test_devs(&["0:154"])
        ));
    }

    // 健康坍缩、无屏障：视图根 srx FUSE 直接服务子路径。
    #[test]
    fn healthy_collapsed_view_root_serves_subpaths() {
        let mountinfo = concat!(
            "33493 1 259:40 / / rw,... - ext2 /dev/block/dm-40 rw,...\n",
            "33494 33493 0:225 / /storage/emulated rw,... - fuse /dev/fuse rw,...\n",
            "33513 33494 0:154 / /storage/emulated/0 rw,... - fuse /dev/fuse rw,nosuid,nodev,noexec,noatime,lazytime,user_id=0,group_id=0,allow_other\n",
        );
        assert!(is_storage_path_served_by_module_fuse_mountinfo_in(
            mountinfo,
            "/storage/emulated/0/Android/media",
            &test_devs(&["0:154"])
        ));
    }

    // 转义空格归一：挂载点带 \040 时仍能匹配。
    #[test]
    fn escaped_space_is_normalized() {
        let mountinfo = concat!(
            "33493 1 259:40 / / rw,... - ext2 /dev/block/dm-40 rw,...\n",
            "33513 33493 0:154 / /storage/emulated/0/my\\040dir rw,... - fuse /dev/fuse rw,nosuid,nodev,noexec,noatime,lazytime,user_id=0,group_id=0,allow_other\n",
        );
        assert!(is_storage_path_served_by_module_fuse_mountinfo_in(
            mountinfo,
            "/storage/emulated/0/my dir/",
            &test_devs(&["0:154"])
        ));
    }
}
