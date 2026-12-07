//! FUSE 会话状态与挂载子进程 IPC 的共享定义。
//!
//! daemon 侧（`daemon_mount`）与 companion 侧（`lifecycle::companion_mount`）共用：
//! 两条挂载路径写同一份会话语义、走同一个 socket 协议收发挂载结果。历史上两处
//! 各写一份已发生过行为分叉，因此这里收敛为单一实现，两侧只保留各自的请求建模
//! 与宿主会话发现方式（daemon 进程内持有、companion 经快照发现）。

use crate::platform::errno::{last as last_errno, text as errno_text};
use crate::platform::fs;
use crate::platform::module_paths;
use libc::{
    O_CLOEXEC, O_CREAT, O_TRUNC, O_WRONLY, SO_RCVTIMEO, SOL_SOCKET, c_int, c_void, open, recv,
    send, setsockopt,
};
use std::ffi::CString;
use std::sync::atomic::{AtomicU64, Ordering};

static MOUNT_STATE_TEMP_ID: AtomicU64 = AtomicU64::new(0);

pub(crate) fn mount_state_temp_path(state_path: &str) -> String {
    // daemon 与 companion 可能同时写同一应用的挂载状态。
    let sequence = MOUNT_STATE_TEMP_ID.fetch_add(1, Ordering::Relaxed);
    format!("{state_path}.tmp.{}.{}", std::process::id(), sequence)
}

/// 锁定进程实例的 proc 目录；daemon 和 companion 均在修改视图之前独立取得同一把锁。
pub(crate) fn try_mount_transaction(pid: i32) -> Option<std::fs::File> {
    let proc = std::fs::File::open(format!("/proc/{pid}")).ok()?;
    proc.try_lock().ok()?;
    Some(proc)
}

/// 一次 scoped FUSE 挂载的会话记录。
#[derive(Clone)]
pub(crate) struct FuseMountState {
    pub(crate) target: String,
    /// 服务该挂载的 scoped FUSE 子进程；接入共享宿主会话时为 0（见 `host_session`）。
    pub(crate) child: i32,
    pub(crate) child_start_time_ticks: u64,
    /// 该挂载由共享宿主会话承载时记录 `(pid, start_time_ticks)`。
    ///
    /// 宿主会话是**跨应用共享**的：终止它会打掉所有接入该会话的应用挂载，因此
    /// 状态文件、回滚与清理都必须按这个字段把宿主挂载与 scoped 会话分流。
    pub(crate) host_session: Option<(i32, u64)>,
}

/// 回滚已建立的 scoped FUSE 会话：先卸载挂载点，再按台账字段分流终止子进程。
///
/// 顺序契约：卸载在前、终止在后——先终止子进程会让挂载点进入死挂载状态，卸载
/// 仍可进行但取证信息变少；宿主会话只卸载不终止（见 `host_session` 文档）。
pub(crate) fn rollback_scoped_fuse_services(states: &[FuseMountState]) {
    for state in states.iter().rev() {
        if let Ok(c_target) = std::ffi::CString::new(state.target.as_str()) {
            // SAFETY: c_target 是以 NUL 结尾的合法路径，且在本次调用期间保持存活。
            if unsafe { libc::umount2(c_target.as_ptr(), libc::MNT_DETACH) } != 0 {
                let errno = last_errno();
                if errno != libc::EINVAL && errno != libc::ENOENT {
                    log::warn!(
                        "fuse rollback umount failed target={} errno={} {}",
                        state.target,
                        errno,
                        errno_text(errno)
                    );
                }
            }
        }
        if let Some((host_pid, _)) = state.host_session {
            log::info!(
                "fuse rollback keeps shared host session target={} host={}",
                state.target,
                host_pid
            );
            continue;
        }
        crate::fuse_terminate::terminate_fuse_process(
            state.child,
            (state.child_start_time_ticks != 0).then_some(state.child_start_time_ticks),
        );
    }
}

/// 失败回滚：摘除本轮在应用命名空间里新建的挂载层，返回成功摘除的数量。
///
/// daemon 与 companion 两条挂载路径共用：状态写不进去时账本也不会登记，这些层
/// 没有归属判据，后续清理与配置替换都无从得知它们存在，只能留到应用退出。
/// 按挂载记录反序摘除（后挂的先摘），`MNT_DETACH` 保证仍有引用的层延迟消失、
/// 不阻塞回滚；路径已不在（EINVAL/ENOENT）视为已摘除，不重复报错。
pub(crate) fn detach_round_mount_targets(targets: &[String]) -> usize {
    let mut detached = 0usize;
    for target in targets.iter().rev() {
        let Ok(c_target) = std::ffi::CString::new(target.as_str()) else {
            continue;
        };
        // SAFETY: c_target 是以 NUL 结尾的合法路径且在本次调用期间保持存活；MNT_DETACH
        // 只影响当前命名空间的挂载视图，不触碰其它命名空间。
        if unsafe { libc::umount2(c_target.as_ptr(), libc::MNT_DETACH) } == 0 {
            detached += 1;
            log::info!("mount rollback detached target={}", target);
            continue;
        }
        let errno = last_errno();
        if errno != libc::EINVAL && errno != libc::ENOENT {
            log::warn!(
                "mount rollback detach failed target={} errno={} {}",
                target,
                errno,
                errno_text(errno)
            );
        }
    }
    detached
}
/// 该挂载点当前可见层的挂载源（`/proc/self/mounts` 里该点的**最后一条**条目）。
///
/// 栈顶才是应用当前看到的层：被残留只读屏障盖住的旧层不能算数（那会把「屏障裸奔」
/// 误判成会话存活）。调用方据此判断是否已有本模块的层在服务该路径。
/// 读取存储视图根上最顶层挂载的超级块设备号。
///
/// 判定"视图根是否已由某个会话服务"必须用超级块身份：挂载源已原生化成 `/dev/fuse`，
/// 用源文本比对会把系统 MediaProvider 的挂载当成"已经挂好了"。
pub(crate) fn storage_view_top_dev(mount_root: &str) -> Option<String> {
    // 必须读 mountinfo：`/proc/self/mounts` 只有源与挂载点，没有超级块设备号，
    // 而源现在与系统 MediaProvider 的 FUSE 同形，无法再用于归属判定。
    let content = std::fs::read_to_string("/proc/self/mountinfo").ok()?;
    let root = mount_root.trim_end_matches('/');
    content
        .lines()
        .rev()
        .filter_map(crate::platform::mountinfo::parse_entry)
        .find(|entry| {
            crate::platform::mountinfo::unescape_field(entry.target).trim_end_matches('/') == root
        })
        .map(|entry| entry.dev.to_string())
}

/// 把本次挂载写入状态文件（原子写：临时文件 + fsync + rename）。
///
/// 状态行契约：`version=` 与 `fingerprint=`（指纹跨进程可比、version 计数器两侧不同域）、
/// `fuse_child=` 只记可终止的 scoped 会话，共享宿主会话单独写 `fuse_host=`（判活用、
/// 不可终止），`target=` 记挂载目标。写入中途失败保留上一份完整状态，避免清理流程
/// 读到截断文件而永久漏卸挂载点。
// quality-allow(lint-suppression): 参数即两侧共用的状态写入契约，包一层结构体只会增加一次性装配对象。
#[allow(clippy::too_many_arguments)]
pub(crate) fn write_mount_state(
    pid: i32,
    uid: i32,
    package_name: &str,
    config_version: u64,
    policy_fingerprint: u64,
    state_path: &str,
    temp_path: &str,
    targets: &[String],
    fuse_children: &[FuseMountState],
) -> bool {
    use std::fmt::Write as _;

    if pid <= 0 || package_name.is_empty() {
        return false;
    }
    if std::fs::create_dir_all(module_paths::MOUNT_STATE_DIR).is_err() {
        log::warn!(
            "mount state mkdir failed dir={}",
            module_paths::MOUNT_STATE_DIR
        );
        return false;
    }
    // 路径在 fork 之前已由两侧的 ForkPlan 算好，这里直接复用，避免子进程堆分配。
    let Ok(c_temp_path) = CString::new(temp_path) else {
        return false;
    };
    let mut content = String::new();
    let _ = writeln!(content, "version={}", config_version);
    let _ = writeln!(
        content,
        "fingerprint={}",
        crate::config::SettingsHub::instance().config_fingerprint()
    );
    // 包级策略指纹：只随本应用的规则与后端模式变化。幂等判定用它而不是全局目录指纹——
    // 全局指纹覆盖整个配置目录，任何单个应用配置新增/变更都会让**所有**应用的状态失效，
    // 触发全量重挂扫（真机实测：单个新应用被自动启用 → 59 应用全部重挂一轮，反复发生）。
    // 该指纹由 request_policy_fingerprint 按请求内容算出，daemon 与 companion 对同一份
    // 配置得到同一个值，跨进程可比性不变。
    let _ = writeln!(content, "policy_fp={}", policy_fingerprint);
    let _ = writeln!(content, "package={}", package_name);
    let _ = writeln!(content, "uid={}", uid);
    if let Some(start_time_ticks) = crate::platform::process_start_time_ticks(pid) {
        let _ = writeln!(content, "app_start_time={}", start_time_ticks);
    }
    for state in fuse_children {
        if state.host_session.is_some() {
            // 共享宿主会话不能被写进 `fuse_child=`：清理流程会按这一行终止进程，
            // 而宿主会话承载着所有接入应用的挂载。
            continue;
        }
        let _ = writeln!(
            content,
            "fuse_child={}:{}",
            state.child, state.child_start_time_ticks
        );
    }
    // 宿主会话单独记一行：它不参与终止，但会话死亡后本应用的挂载会变成 ENOTCONN 死挂载，
    // 必须让健康判定能据此把这份状态视为失效并重挂。
    if let Some((host_pid, host_start)) = fuse_children.iter().find_map(|state| state.host_session)
    {
        let _ = writeln!(content, "fuse_host={}:{}", host_pid, host_start);
    }
    let mut all_targets = targets.to_vec();
    all_targets.extend(fuse_children.iter().map(|state| state.target.clone()));
    for target in module_paths::normalize_mount_targets(&all_targets) {
        content.push_str("target=");
        content.push_str(&target);
        content.push('\n');
    }
    // SAFETY: c_temp_path 在调用期间保持存活，且是以 NUL 结尾的合法路径。
    let fd = unsafe {
        open(
            c_temp_path.as_ptr(),
            O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC,
            0o600,
        )
    };
    if fd < 0 {
        let errno = last_errno();
        log::warn!(
            "mount state open failed path={} errno={} {}",
            temp_path,
            errno,
            errno_text(errno)
        );
        return false;
    }
    let mut ok = fs::write_all(fd, content.as_bytes());
    // SAFETY: fd 为本函数打开且尚未关闭的有效描述符。
    if ok && unsafe { libc::fsync(fd) } != 0 {
        let errno = last_errno();
        log::warn!(
            "mount state fsync failed path={} errno={} {}",
            temp_path,
            errno,
            errno_text(errno)
        );
        ok = false;
    }
    // SAFETY: 同上，关闭与改权限使用的都是本函数持有的 fd 与存活字符串。
    unsafe {
        libc::close(fd);
        let _ = libc::chmod(c_temp_path.as_ptr(), 0o600);
    }
    if ok {
        match std::fs::rename(temp_path, state_path) {
            Ok(()) => {}
            Err(error) => {
                log::warn!(
                    "mount state rename failed temp={} path={} error={}",
                    temp_path,
                    state_path,
                    error
                );
                ok = false;
            }
        }
    }
    if ok {
        log::info!(
            "mount state saved pid={} targets={} path={}",
            pid,
            targets.len(),
            state_path
        );
    } else {
        let _ = std::fs::remove_file(temp_path);
    }
    ok
}

/// FUSE 视图没能建立起来的**具体原因**，用于现场诊断「为什么这个应用没有 FUSE」。
///
/// 每条原因都对应一个可以独立验证的事实（会话不存在 / 闸门不许 / 策略没登记 /
/// 无规则 / 接入失败），而不是一句笼统的 "unavailable"。用户设备上出现不支持时，
/// 只凭日志就能判断是设备侧、配置侧还是模块侧的问题。
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum HostSessionSkip {
    /// 共享宿主会话不存在或已消失（设备不支持 / 宿主启动失败 / 尚未建立）。
    NoSharedHost,
    /// 宿主会话只服务整个存储视图根，该根不满足接入条件。
    AttachGateClosed,
    /// 策略没有登记进宿主会话（daemon 侧登记失败或 fingerprint 不匹配）。
    PolicyRegistrationFailed,
    /// 请求没有任何策略规则，接入宿主只会得到 deny_all 空视图。
    NoPolicyRules,
    /// 请求是「全隔离」配置（enabled 且非 mapping_mode_only / monitor_only），但
    /// `allowed_real_paths` / `excluded_real_paths` / `path_mappings` /
    /// `sandboxed_paths` / `read_only_paths` 全为空。
    ///
    /// 这是一种**有意义的**策略（整棵存储都应落进沙盒），但当前闸门按「显式规则
    /// 数组是否非空」判定，因此这类应用一律走 namespace bind。单独列出这个原因，
    /// 是为了不再把它混进 `attach_gate_closed`——后者读起来像「挂载根不允许接入」，
    /// 与实际原因完全不同，现场排查会被带偏（真机 2026-11-09 复现）。
    NoExplicitRules,
    /// 登记与闸门都通过，但实际接入失败（超时、errno、后端不可读）。
    AttachFailed,
}

impl HostSessionSkip {
    /// 是否算一次「真的尝试过并失败」。
    ///
    /// 失败预算只该记录真尝试：闸门未放行（该根不满足接入条件）、宿主尚未就绪、
    /// 请求无规则，都属「没试」——把它们计进预算会让开机风暴期的十余次判定把该
    /// 应用整轮开机的重试机会一次烧光（真机 2026-11-05：sau 的沙盒因此永久退回
    /// namespace bind，而 bind 无法表达一个并不存在的请求路径）。
    pub(crate) fn counts_as_attempt_failure(self) -> bool {
        matches!(self, Self::AttachFailed | Self::PolicyRegistrationFailed)
    }

    /// 稳定短名：写进日志与能力快照，供现场与 issue 直接检索。
    pub(crate) fn as_str(self) -> &'static str {
        match self {
            Self::NoSharedHost => "no_shared_host_session",
            Self::AttachGateClosed => "attach_gate_closed",
            Self::PolicyRegistrationFailed => "policy_registration_failed",
            Self::NoPolicyRules => "no_policy_rules",
            Self::NoExplicitRules => "no_explicit_rules",
            Self::AttachFailed => "host_attach_failed",
        }
    }
}

/// 把 waitpid 的状态位解码为可读文本（exit=/stop sig=/sig= core=）。
pub(crate) fn decode_wait_status(status: c_int) -> String {
    let signal = status & 0x7f;
    if signal == 0 {
        let exit_code = (status >> 8) & 0xff;
        return format!("exit={}", exit_code);
    }
    if signal == 0x7f {
        let stop_signal = (status >> 8) & 0xff;
        return format!("stop sig={}", stop_signal);
    }
    let is_core_dump = (status & 0x80) != 0;
    format!("sig={} core={}", signal, is_core_dump)
}

/// 给挂载子进程的结果 socket 设置接收超时；失败记告警（超时不生效会让父进程永久阻塞）。
pub(crate) fn set_recv_timeout(sock: c_int, child: i32, seconds: i64) {
    let tv = libc::timeval {
        tv_sec: seconds,
        tv_usec: 0,
    };
    // SAFETY: tv 是栈上有效的 timeval，选项长度与其类型完全一致。
    let opt_ret = unsafe {
        setsockopt(
            sock,
            SOL_SOCKET,
            SO_RCVTIMEO,
            (&raw const tv).cast::<c_void>(),
            std::mem::size_of::<libc::timeval>() as u32,
        )
    };
    if opt_ret != 0 {
        let errno = last_errno();
        log::warn!(
            "setsockopt failed child={} sec={} errno={} {}",
            child,
            seconds,
            errno,
            errno_text(errno)
        );
    }
}

/// 从结果 socket 读取一个 i32 结果。
pub(crate) fn recv_result(sock: c_int, result: &mut i32) -> isize {
    // SAFETY: result 指向有效的 i32 存储，recv 只写入不借用。
    unsafe {
        recv(
            sock,
            std::ptr::from_mut(result).cast::<c_void>(),
            std::mem::size_of::<i32>(),
            0,
        )
    }
}

/// 把挂载结果写回父进程；失败（errno 或短写）记告警并返回 false，成功记 debug。
pub(crate) fn send_mount_result(sock: c_int, result: i32) -> bool {
    let expected_size = std::mem::size_of::<i32>().cast_signed();
    // SAFETY: send 只接收整型参数与栈上缓冲指针，不涉及借用指针。
    let sent = unsafe {
        send(
            sock,
            (&raw const result).cast::<c_void>(),
            std::mem::size_of::<i32>(),
            0,
        )
    };
    if sent != expected_size {
        if sent < 0 {
            let errno = last_errno();
            log::warn!(
                "send result failed sock={} errno={} {}",
                sock,
                errno,
                errno_text(errno)
            );
        } else {
            log::warn!(
                "send result short sock={} sent={} want={}",
                sock,
                sent,
                expected_size
            );
        }
        return false;
    }
    log::debug!("send result sock={} ret={}", sock, result);
    true
}

#[cfg(test)]
#[path = "../tests/native-unit/mount_state.rs"]
mod tests;
