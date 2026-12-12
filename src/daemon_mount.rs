pub use crate::daemon_mount_diag::doctor_report;
use crate::daemon_mount_diag::{
    log_child_diagnostics, log_mounted_target_view, log_reload_view_root_stack,
    read_proc_status_summary,
};
pub use crate::daemon_mount_reclaim::{cleanup_all_mount_states, prune_stale_mount_states};
use crate::daemon_mount_reclaim::{
    has_dead_fuse_child, reap_child, remember_stuck_mount_child, should_skip_for_stuck_children,
    state_value,
};
use crate::domain::PathMapping;
use crate::fuse_redirect::{
    FuseRedirectConfig, ScopedMountAttempt, ScopedMountReport, conclude_scoped_mount,
    log_scoped_mount_roots,
};
use crate::fuse_session::{
    FuseMountState, HostSessionSkip, recv_result, rollback_scoped_fuse_services, send_mount_result,
    set_recv_timeout,
};
use crate::fuse_supervisor::{self, EndpointHealth, RecoveryAction};
use crate::mount::MountPlanner;
use crate::mount_identity::{self, MountLedger, MountVerdict};
use crate::platform::errno::{last as last_errno, text as errno_text};
use crate::platform::paths::monotonic_ms;
use crate::platform::unique_fd::UniqueFd;
use crate::platform::{module_paths, mountinfo, paths};
use libc::{
    AF_UNIX, CLONE_NEWNS, MNT_DETACH, O_CLOEXEC, O_RDONLY, SIGKILL, SIGTERM, SOCK_DGRAM, c_int,
    close, open, setns, socketpair, umount2,
};
use std::collections::{HashMap, HashSet};
use std::ffi::{CStr, CString};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{LazyLock, Mutex};

const PARENT_RECV_TIMEOUT_SEC: i64 = 5;
const PARENT_RECV_GRACE_TIMEOUT_SEC: i64 = 1;
const FUSE_READY_TIMEOUT_SEC: i64 = 4;
const DAEMON_MOUNT_SLOW_MS: i64 = 20;
const MAX_UNMOUNT_PASSES_PER_TARGET: usize = 32;
/// 摘除预算的硬上限：越过软上限（32）后继续摘本模块可归属的层，达到该值才放弃。
/// 深栈来自失败轮次的累积，软上限继续 fail-closed 会把残留钉到应用退出。
const MAX_UNMOUNT_PASSES_HARD_LIMIT: usize = MAX_UNMOUNT_PASSES_PER_TARGET * 4;
static ACTIVE_MOUNT_PIDS: LazyLock<Mutex<HashSet<i32>>> =
    LazyLock::new(|| Mutex::new(HashSet::new()));
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MountOperation {
    Reload,
    Disable,
}

pub struct MountRequest {
    pub operation: MountOperation,
    pub pid: i32,
    pub uid: i32,
    pub package_name: String,
    pub app_data_dir: String,
    pub redirect_target: String,
    pub allowed_real_paths: Vec<String>,
    pub excluded_real_paths: Vec<String>,
    pub path_mappings: Vec<PathMapping>,
    pub sandboxed_paths: Vec<String>,
    pub read_only_paths: Vec<String>,
    pub is_mapping_mode_only: bool,
    pub is_monitor_only: bool,
    pub storage_backend_mode: crate::config::StorageBackendMode,
    pub is_file_monitor_enabled: bool,
    pub config_version: u64,
    pub policy_fingerprint: u64,
}

impl crate::fuse_redirect::MountRequestFields for MountRequest {
    fn package_name(&self) -> &str {
        &self.package_name
    }
    fn pid(&self) -> i32 {
        self.pid
    }
    fn uid(&self) -> i32 {
        self.uid
    }
    fn app_data_dir(&self) -> &str {
        &self.app_data_dir
    }
    fn redirect_target(&self) -> &str {
        &self.redirect_target
    }
    fn is_file_monitor_enabled(&self) -> bool {
        self.is_file_monitor_enabled
    }
    fn storage_backend_mode(&self) -> crate::config::StorageBackendMode {
        self.storage_backend_mode
    }
    fn allowed_real_paths(&self) -> &[String] {
        &self.allowed_real_paths
    }
    fn excluded_real_paths(&self) -> &[String] {
        &self.excluded_real_paths
    }
    fn sandboxed_paths(&self) -> &[String] {
        &self.sandboxed_paths
    }
    fn read_only_paths(&self) -> &[String] {
        &self.read_only_paths
    }
    fn path_mappings(&self) -> &[crate::domain::PathMapping] {
        &self.path_mappings
    }
    fn is_mapping_mode_only(&self) -> bool {
        self.is_mapping_mode_only
    }
    fn is_monitor_only(&self) -> bool {
        self.is_monitor_only
    }
}

pub fn has_mount_state(request: &MountRequest) -> bool {
    !matches!(
        has_mount_state_internal(request, false),
        MountStateCheck::StateMissing
    )
}

/// 周期 reconcile 使用更严格的状态判定，额外确认记录的目标仍存在于应用 namespace。
pub fn has_healthy_mount_state(request: &MountRequest) -> bool {
    !matches!(
        has_mount_state_internal(request, true),
        MountStateCheck::StateMissing
            | MountStateCheck::FuseChildDead
            | MountStateCheck::TargetsMissing
            | MountStateCheck::OwnershipChanged
            | MountStateCheck::BackendUnresponsive
    )
}

/// 判定「该应用的挂载已按**当前配置**建立，重挂只会叠加挂载层」。
///
/// 这是重挂的幂等判据：状态健康（目标仍在应用 namespace 内、FUSE 子进程存活）**且**记录下来的
/// 配置指纹与当前配置一致。
///
/// 为什么需要它：重挂不会先摘除旧挂载栈，而对同一个进程重复挂载会在其命名空间里叠出多层。
/// 应用自己 specialize 时挂一次，守护进程启动轮次里 Prewarm 与随后两轮 Full 又会各挂一次，
/// 于是一个进程的顶层目录上会压着 2~3 层模块挂载。叠加后每层的 `root` 解析基准不同，应用
/// 读到的目录内容随层数变化（虚增或丢失），层数也没有上限——真机上表现为微信
/// `Android/media/com.tencent.mm/Lumenchat/plugins` 时而读到真实目录、时而读到空壳。
///
/// 为什么用指纹而不是 `version=`：`config_version` 是进程内自增计数器，应用侧 payload 与
/// 守护进程各自维护一份，写进同一个状态文件时会互相跳变，据此比对必然误判。
pub fn has_current_mount_state(request: &MountRequest) -> bool {
    if request.operation != MountOperation::Reload {
        return false;
    }
    let check = has_mount_state_internal(request, true);
    if check != MountStateCheck::Current {
        log_remount_reason(request, check, None);
        return false;
    }
    // 幂等判定用包级策略指纹（policy_fp）：只随本应用的规则与后端模式变化。
    // 全局目录指纹的耦合粒度是错的——任何单个应用配置新增/变更都会让所有应用的
    // 状态失效，触发全量重挂扫（真机实测单应用自动启用 → 59 应用全部重挂）。
    // 旧格式状态文件没有 policy_fp 字段：回退全局指纹比较，升级后首轮按需收敛。
    mount_state_policy_fingerprint(request).map_or_else(
        || {
            let current = crate::config::SettingsHub::instance().config_fingerprint();
            match mount_state_fingerprint(request) {
                Some(recorded) if recorded == current => true,
                Some(recorded) => {
                    log_remount_reason(
                        request,
                        MountStateCheck::FingerprintMismatch,
                        Some((recorded, current)),
                    );
                    false
                }
                // 旧版本模块写下的状态文件没有指纹字段：无法证明它对应当前配置，按需要重挂处理。
                None => {
                    log_remount_reason(request, MountStateCheck::FingerprintMissing, None);
                    false
                }
            }
        },
        |recorded| {
            let current = request.policy_fingerprint;
            if recorded == current {
                true
            } else {
                log_remount_reason(
                    request,
                    MountStateCheck::FingerprintMismatch,
                    Some((recorded, current)),
                );
                false
            }
        },
    )
}

/// 挂载状态判定的结论分类。
///
/// 布尔语义之外携带原因，用于诊断「同一进程被反复重挂」的循环：真机实测曾出现
/// 70 分钟的静默重挂轮转（单 pid 挂载代际累计 597+），无法从现有日志定位是
/// 哪个子判定失效，本分类让幂等判据的失败可观测。
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum MountStateCheck {
    /// 状态健康且指纹一致（或判定路径不要求指纹）。
    Current,
    /// 状态文件不存在。
    StateMissing,
    /// 记录的 FUSE 子进程/宿主会话已死。
    FuseChildDead,
    /// 状态记录的挂载目标已不在应用 namespace。
    TargetsMissing,
    /// 进程、命名空间或已登记入口的栈顶身份发生变化。
    OwnershipChanged,
    /// 后端挂载点探测为断连。
    BackendUnresponsive,
    /// 状态健康但记录的配置指纹与当前不一致。
    FingerprintMismatch,
    /// 状态文件没有指纹字段（旧版本写入）。
    FingerprintMissing,
}

/// 非当前判定的限频日志：首次 8 条全量采样，之后每 64 条采样一次，避免重挂循环
/// 期间形成新日志风暴（该判定每个 reconcile 轮次对每个计划都会执行一次）。
fn log_remount_reason(
    request: &MountRequest,
    reason: MountStateCheck,
    fingerprints: Option<(u64, u64)>,
) {
    const SAMPLE_HEAD: u64 = 8;
    const SAMPLE_INTERVAL: u64 = 64;
    let count = REMOUNT_REASON_LOG_COUNT.fetch_add(1, Ordering::Relaxed) + 1;
    if count > SAMPLE_HEAD && !(count - SAMPLE_HEAD).is_multiple_of(SAMPLE_INTERVAL) {
        return;
    }
    match fingerprints {
        Some((recorded, current)) => log::warn!(
            "daemon remount non-current reason={:?} pid={} pkg={} recorded_fp={:x} current_fp={:x} sample={}",
            reason,
            request.pid,
            request.package_name,
            recorded,
            current,
            count
        ),
        None => log::warn!(
            "daemon remount non-current reason={:?} pid={} pkg={} sample={}",
            reason,
            request.pid,
            request.package_name,
            count
        ),
    }
}

static REMOUNT_REASON_LOG_COUNT: AtomicU64 = AtomicU64::new(0);

/// 读取挂载状态文件里记录的配置指纹。
fn mount_state_fingerprint(request: &MountRequest) -> Option<u64> {
    let content = std::fs::read_to_string(state_file_path(request)).ok()?;
    state_value(&content, "fingerprint=").and_then(|value| value.parse::<u64>().ok())
}

/// 读取挂载状态文件里记录的包级策略指纹（policy_fp，新格式）。
///
/// 旧格式状态文件没有该字段，返回 None，调用方回退全局指纹比较。
fn mount_state_policy_fingerprint(request: &MountRequest) -> Option<u64> {
    let content = std::fs::read_to_string(state_file_path(request)).ok()?;
    state_value(&content, "policy_fp=").and_then(|value| value.parse::<u64>().ok())
}

fn has_mount_state_internal(request: &MountRequest, check_mount_targets: bool) -> MountStateCheck {
    let state_path = state_file_path(request);
    if std::fs::metadata(&state_path).is_err() {
        return MountStateCheck::StateMissing;
    }
    // Disable 的目标是清理残留，不能因为 FUSE 子进程或 mountinfo 已经不健康
    // 就把状态视为不存在，否则坏挂载会永久跳过卸载。
    if request.operation == MountOperation::Disable {
        return MountStateCheck::Current;
    }
    // 记录过 FUSE 服务却已经死掉时，挂载点会留在目标 namespace 里变成 ENOTCONN 死挂载，
    // 应用访问会直接失败。此时把挂载状态视为无效，让周期 reconcile 重新执行挂载；
    // 若 FUSE 再次启动失败，启动阶段的 mount namespace 降级会接管。
    if has_dead_fuse_child(&state_path, request) {
        return MountStateCheck::FuseChildDead;
    }

    // 状态文件只代表 daemon 曾经成功执行过挂载，进程的 mount namespace 可能随后被
    // 系统回收或替换。周期 reconcile 需要把这种状态视为缺失，否则应用会一直保留
    // 一份看似有效、实际访问已经失败的重定向。
    let targets = read_mount_targets(&state_path);
    if check_mount_targets {
        if !targets.is_empty() && !mount_targets_present(request.pid, &targets, request) {
            return MountStateCheck::TargetsMissing;
        }
        if !targets.is_empty()
            && !mount_identity::load(&request.package_name, request.pid)
                .is_some_and(|ledger| mount_identity::recorded_mounts_current(&ledger))
        {
            return MountStateCheck::OwnershipChanged;
        }
        if !backend_mount_targets_responsive(request) {
            return MountStateCheck::BackendUnresponsive;
        }
    }
    MountStateCheck::Current
}

fn mount_targets_present(pid: i32, targets: &[String], request: &MountRequest) -> bool {
    let path = format!("/proc/{}/mountinfo", pid);
    let Ok(content) = std::fs::read_to_string(&path) else {
        log::warn!(
            "daemon mountinfo unavailable pid={} pkg={} path={}, remount pending",
            pid,
            request.package_name,
            path
        );
        return false;
    };
    mount_targets_present_with(&content, targets, request)
}

/// 在给定 mountinfo 文本上判定状态文件记录的目标是否都还在场。
///
/// 拆出纯判定便于离线验证：守护进程实际调用走 [`mount_targets_present`]，它只负责读取
/// `/proc/<pid>/mountinfo` 后转交到这里。
fn mount_targets_present_with(content: &str, targets: &[String], request: &MountRequest) -> bool {
    let user_id = crate::platform::user_id_from_uid(request.uid);
    let storage_root = paths::storage_user_root_for_user(user_id);
    let alias_roots = paths::storage_alias_roots_for_user(user_id);
    // 同一存储路径存在多个内核视图（`/storage/emulated/<user>`、`/data/media/<user>`、
    // `/mnt/*/<user>/emulated/<user>`、`/storage/self/primary`、`/sdcard`）。它们是同一份
    // 挂载在不同 namespace 里的别名，状态文件记录哪个别名取决于挂载当时的遍历路径，因此
    // 必须按"别名组"判定：组内任一别名在场即视为该逻辑目标仍挂载。
    //
    // 若改成每个别名各自成组，就会把正常的视图差异判成整份挂载失效，每约三秒触发一次
    // `remount pending`，反复打断正在进行的文件写入。
    let expected_groups = targets
        .iter()
        .map(|target| canonical_health_target(target, &storage_root, &alias_roots))
        .collect::<HashSet<_>>();
    let present_groups = targets
        .iter()
        .filter(|target| {
            mount_target_count_from_mountinfo(content, target, &storage_root, &alias_roots) > 0
        })
        .map(|target| canonical_health_target(target, &storage_root, &alias_roots))
        .collect::<HashSet<_>>();
    let missing = expected_groups.difference(&present_groups).count();
    if missing == 0 {
        return true;
    }

    log::warn!(
        "daemon mount target group missing pid={} pkg={} missing={} total={}, remount pending",
        request.pid,
        request.package_name,
        missing,
        expected_groups.len()
    );
    false
}

/// 把一条挂载目标折算到它所属的"存储别名组"代表路径。
///
/// 代表路径统一取 `/storage/emulated/<user>` 视图；`/data/media/<user>`、`/sdcard`、
/// `/storage/self/primary`、`/storage/emulated/legacy` 以及各 `/mnt/<view>/.../emulated/<user>`
/// 都经 [`paths::storage_alias_roots_for_user`] 折算到同一代表。
/// 私有数据目录的 bind 别名分别计数，避免漏判入口丢失或卸载另一入口的挂载。
///
/// 只在"组内任一别名在场即健康"的口径下使用：别名之间的差异属于正常 namespace 视图差异，
/// 不能当作挂载失效。这与 [`mount_target_count_from_mountinfo`] 共用同一折算，保证
/// "期望分组"与"在场分组"口径一致。
fn canonical_health_target(target: &str, storage_root: &str, alias_roots: &[String]) -> String {
    let target = paths::normalize_syntax(target);
    // `/sdcard` 是对 `/storage/emulated/<user>` 的对称链接（`paths::normalize` 同样会折叠它），
    // 但别名根清单里没有这一项：这里显式折算，避免记录到的 `/sdcard/...` 目标自成一组。
    if target == "/sdcard" {
        return storage_root.to_string();
    }
    if let Some(suffix) = target.strip_prefix("/sdcard/") {
        return format!("{}/{}", storage_root, suffix);
    }

    for alias_root in alias_roots {
        if target == *alias_root {
            return storage_root.to_string();
        }
        let Some(suffix) = target.strip_prefix(alias_root.as_str()) else {
            continue;
        };
        if suffix.starts_with('/') {
            return format!("{}{}", storage_root, suffix);
        }
    }
    target
}

/// 检查应用 namespace 内真实存储后端是否仍能响应目录访问。
///
/// `/proc/<pid>/mountinfo` 只能证明挂载记录还在，MediaProvider 的 FUSE 服务退出后，
/// 记录仍可能保留但访问返回 ENOTCONN。端点探测统一由 [`fuse_supervisor::probe_endpoint`]
/// 提供：它沿用目标进程的 mount namespace 解析路径，不需要切换 daemon 自身的 namespace，
/// 也不会修改目录元数据。
fn backend_mount_targets_responsive(request: &MountRequest) -> bool {
    for target in allowed_real_backend_targets(request) {
        let health = fuse_supervisor::probe_endpoint(request.pid, &target);
        // 只有断连类 errno 才说明挂载不可用。探测本身失败（例如路径被 SELinux 拒绝）不构成
        // 摘除重挂的理由，否则会把一次权限波动升级成整轮重挂。
        if !health.is_dead_connection() {
            continue;
        }
        log::warn!(
            "daemon backend mount endpoint unhealthy pid={} pkg={} target={} state={} errno={} {}",
            request.pid,
            request.package_name,
            target,
            health.as_str(),
            health.error_no(),
            errno_text(health.error_no())
        );
        return false;
    }
    true
}

/// 生成本次请求对应的监督快照。
///
/// 把"账本记录的归属"与"端点实时健康"合起来看：归属给出该摘谁，健康给出该不该恢复。
/// 任何一个挂载点判定为不允许注入，整个命名空间就都不注入，避免同一轮里一部分路径被清理、
/// 一部分继续叠加。
///
/// 账本不存在时返回 None：没有身份记录说明本模块从未在这个命名空间里成功挂载过，
/// 此时不存在"自己的残留"，不需要监督介入。
pub fn supervise_mount_request(
    request: &MountRequest,
) -> Option<fuse_supervisor::NamespaceSupervision> {
    let ledger = mount_identity::load(&request.package_name, request.pid)?;
    let current_namespace = mount_identity::namespace_identity(request.pid);
    let target_is_current = ledger.target_is_current();
    let poisoned = ledger.is_poisoned();
    let mut actions = Vec::new();
    let mut worst_health = EndpointHealth::Healthy;
    let user_id = crate::platform::user_id_from_uid(request.uid);
    let system_view = mount_identity::system_storage_view_anchor(user_id);
    let host_dev = crate::fuse_host::current_host_dev();

    for mount in &ledger.mounts {
        let visible = match mount_identity::try_visible_mount_at(request.pid, &mount.mount_point) {
            Ok(visible) => visible,
            Err(error) => {
                log::warn!(
                    "daemon mount observation failed pid={} target={} err={}",
                    request.pid,
                    mount.mount_point,
                    error
                );
                actions.push(RecoveryAction::SkipSuperseded);
                continue;
            }
        };
        let visible_is_target = visible.as_ref().is_some_and(|(point, _)| {
            paths::normalize_syntax(point) == paths::normalize_syntax(&mount.mount_point)
        });
        let system_replacement = visible.as_ref().is_some_and(|(_, live)| {
            mount_identity::is_system_storage_view(
                &mount.mount_point,
                live,
                user_id,
                system_view.as_ref(),
            )
        });
        // 部分接入失败时账本可能仍指向旧层；已验证的当前宿主根允许下一轮继续收敛。
        let host_replacement = visible_is_target
            && visible.as_ref().is_some_and(|(point, live)| {
                host_dev.as_deref() == Some(live.dev.as_str())
                    && live.fs_type == "fuse"
                    && live.source == "/dev/fuse"
                    && live.root == "/"
                    && crate::fuse_host::host_storage_alias_roots("/storage/emulated", user_id)
                        .contains(point)
            });
        // 缺失目标会露出 init 或当前 SRX 宿主的原父挂载；其它祖先仍按未知接管阻止重注入。
        let inherited_backing = !visible_is_target
            && !system_replacement
            && visible.as_ref().is_some_and(|(point, live)| {
                let target = paths::normalize_syntax(&mount.mount_point);
                let suffix = target
                    .strip_prefix(point)
                    .unwrap_or("")
                    .trim_start_matches('/');
                mount_identity::topmost_live_mount(1, point).is_some_and(|init| {
                    // Android 为每个用户 bind 同一 tmpfs 的 /user/<id> 到 /storage。
                    let backing_root = if point == "/storage"
                        && init.fs_type == "tmpfs"
                        && suffix.split('/').next() == Some("emulated")
                        && init
                            .root
                            .strip_prefix("/user/")
                            .is_some_and(|id| id.parse::<u32>().is_ok())
                    {
                        format!("/user/{user_id}")
                    } else {
                        init.root
                    };
                    // live.root 已换算到目标路径，父挂载也要补上同一后缀再比较。
                    let init_root = if suffix.is_empty() {
                        backing_root
                    } else {
                        format!("{}/{suffix}", backing_root.trim_end_matches('/'))
                    };
                    live.dev == init.dev
                        && live.fs_type == init.fs_type
                        && live.source == init.source
                        && live.root == init_root
                }) || (host_dev.as_deref() == Some(live.dev.as_str())
                    && live.fs_type == "fuse"
                    && live.source == "/dev/fuse"
                    && live.root == format!("/{suffix}"))
            });
        let verdict_live = visible
            .as_ref()
            .map(|(_, live)| live)
            .filter(|_| !inherited_backing);
        let verdict = mount_identity::classify_mount(
            &ledger,
            &mount.mount_point,
            verdict_live,
            current_namespace,
            target_is_current,
        );
        // 归属已变时只按身份决策，避免访问其它服务的端点而阻塞监督循环。
        let health = if matches!(
            verdict,
            MountVerdict::Superseded(_) | MountVerdict::StaleNamespace
        ) {
            EndpointHealth::Unprobed(0)
        } else {
            fuse_supervisor::probe_endpoint(request.pid, &mount.mount_point)
        };
        if health.is_dead_connection() {
            worst_health = health;
        }
        let known_storage_view = matches!(&verdict, MountVerdict::Superseded(_))
            && (system_replacement || host_replacement);
        // 旧账本耗尽预算后，只有当前进程和命名空间中精确匹配的系统替代层可重新核验。
        let replaced_by_system = target_is_current
            && current_namespace == Some(ledger.namespace)
            && visible_is_target
            && system_replacement
            && known_storage_view;
        let action = fuse_supervisor::plan_recovery(
            &verdict,
            health,
            poisoned && !replaced_by_system,
            known_storage_view,
        );
        actions.push(action);
    }

    if actions.is_empty() {
        // 账本还没有挂载明细（首次挂载后登记失败）：只能按命名空间身份判定。
        // 无策略规则的请求（未配置应用/无规则系统链路）不得判 Detached 触发
        // 重放注入：否则未配置应用的空账本会被 reconcile 当成"挂载丢失"重新
        // 接入宿主视图，绕过 preattach 闸门（2026-10-30 issue #2 报告者
        // test14 实测）。无规则且账本为空 → 按过期账清理，不注入。
        //
        // 规则判定必须锚定"当前该 uid 是否仍应被宿主接管"（配置生效且启用），
        // 而不是账本快照里的规则：旧版接管时代的账本残留即使配置早已删除/停用
        // 仍带着规则字段，supervise 据此判 Detached 反复重放，把宿主 FUSE 一层层
        // 叠挂进应用命名空间（2026-10-31 真机复现：MT 管理器的 ns 叠了 6 层
        // srx_fuse_redirect、写 /storage/emulated/0 全部 EACCES，且 mount_state
        // 因短路跳过而缺失，间歇性"有时能写"正是叠挂前后窗口的差异）。
        let has_policy_rules =
            crate::fuse_redirect::config::mount_request_has_policy_rules(request)
                && crate::config::SettingsHub::instance()
                    .has_effective_enabled_redirect_apps_for_user(request.uid);
        let verdict = if !has_policy_rules {
            MountVerdict::StaleNamespace
        } else if target_is_current && current_namespace == Some(ledger.namespace) {
            MountVerdict::Detached
        } else {
            MountVerdict::StaleNamespace
        };
        actions.push(fuse_supervisor::plan_recovery(
            &verdict,
            EndpointHealth::Missing,
            poisoned,
            false,
        ));
    }

    let action = fuse_supervisor::aggregate_actions(actions);
    if action == RecoveryAction::DropStale {
        // 命名空间已经替换：账本记录的挂载随旧命名空间一起销毁，记录本身已经没有意义。
        // 这里顺手删除，避免后续每一轮都重复判定为过期。
        if mount_identity::remove(&request.package_name, request.pid) {
            log::info!(
                "daemon mount identity dropped stale pid={} pkg={} recorded_ns={}:{}",
                request.pid,
                request.package_name,
                ledger.namespace.dev,
                ledger.namespace.ino
            );
        }
    }
    fuse_supervisor::record_action(action, worst_health);
    Some(fuse_supervisor::NamespaceSupervision::from_ledger(
        &ledger,
        worst_health,
        action,
    ))
}

/// 输出挂载身份与监督状态的诊断报告。
///
/// 读取文件并去掉首尾空白；失败返回 None。
pub(crate) fn read_trimmed(path: &str) -> Option<String> {
    std::fs::read_to_string(path)
        .ok()
        .map(|value| value.trim().to_string())
}

/// 判断挂载点是否覆盖给定路径。
///
/// 刻意不复用 `paths::starts_with`：那个实现是裸字符串前缀比较，`/a/Download` 会把
/// `/a/Downloads` 也算作覆盖。诊断输出必须按路径分量判断，否则会给出错误的「已覆盖」结论。
pub(crate) fn mount_point_covers(mount_point: &str, path: &str) -> bool {
    let mount_point = mount_point.trim_end_matches('/');
    path == mount_point || path.starts_with(&format!("{mount_point}/"))
}

/// 列出以该包名运行（或它的子进程）的进程。
///
/// Android 上进程名等于包名，子进程写作 `包名:后缀`，因此按 `cmdline` 首段匹配即可。
pub(crate) fn package_processes(package_name: &str) -> Vec<(i32, String)> {
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return Vec::new();
    };
    let child_prefix = format!("{package_name}:");
    let mut found = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Ok(pid) = i32::from_ascii_bytes(name.as_encoded_bytes()) else {
            continue;
        };
        let Ok(raw) = std::fs::read(format!("/proc/{pid}/cmdline")) else {
            continue;
        };
        let cmdline = raw.split(|byte| *byte == 0).next().unwrap_or_default();
        let Ok(cmdline) = std::str::from_utf8(cmdline) else {
            continue;
        };
        if cmdline == package_name || cmdline.starts_with(child_prefix.as_str()) {
            found.push((pid, cmdline.to_string()));
        }
    }
    found.sort_by_key(|(pid, _)| *pid);
    found
}

/// 该进程当前是否映射着本模块的库；`None` 表示读不到 maps。
pub(crate) fn module_mapped_into(pid: i32) -> Option<bool> {
    let maps = std::fs::read_to_string(format!("/proc/{pid}/maps")).ok()?;
    Some(maps.contains("storage.redirect.x"))
}
/// 在共享宿主挂载仍健康时，只更新按 UID 的宿主策略，不拆卸应用 namespace 挂载层。
///
/// 这是配置热重载的快速路径：宿主 FUSE 的策略是动态查表，规则变化不需要重新 fork
/// scoped FUSE 或清理/重建整棵挂载栈。任何身份、端点或挂载源不匹配都返回 false，调用方
/// 随后继续走完整的清理与回退流程。
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum HostUpdate {
    NotApplicable,
    Applied,
    Reconcile,
}

pub(crate) fn try_fast_update_shared_host(
    request: &MountRequest,
    expected_start: Option<u64>,
) -> HostUpdate {
    use HostUpdate::*;
    if request.operation != MountOperation::Reload {
        return NotApplicable;
    }
    let path = state_file_path(request);
    let Some(_transaction) = crate::fuse_session::try_mount_transaction(request.pid) else {
        return Reconcile;
    };
    let Some(recorded_host) = read_fuse_host_session(&path) else {
        // 旧版本或中断发布缺少宿主标记时，实际宿主层仍须完整核验。
        let user = crate::platform::user_id_from_uid(request.uid);
        let target = crate::fuse_redirect::config::host_attach_root_for_user(user);
        return match mount_identity::try_topmost_live_mount(request.pid, &target) {
            Ok(Some(live)) if crate::fuse_host::is_module_fuse_mount(&live) => Reconcile,
            Err(_) => Reconcile,
            _ => NotApplicable,
        };
    };
    let Some(host) = crate::fuse_host::get_fuse_host() else {
        return Reconcile;
    };
    let host_identity = (host.child_pid, host.child_start_time_ticks);
    let current_host = || crate::fuse_host::current_identity() == Some(host_identity);
    if !matches!(
        request.storage_backend_mode,
        crate::config::StorageBackendMode::Auto
    ) || !request.path_mappings.is_empty()
        || !shared_host_preattach_candidate(request, &scoped_fuse_mount_roots(request))
        || !crate::fuse_redirect::config::mount_request_has_explicit_rules(request)
        || (recorded_host.pid, recorded_host.start_time_ticks)
            != (host.child_pid, Some(host.child_start_time_ticks))
    {
        return Reconcile;
    }
    let user = crate::platform::user_id_from_uid(request.uid);
    let target = crate::fuse_redirect::config::host_attach_root_for_user(user);
    let user_root = paths::storage_user_root_for_user(user);
    let Ok(content) = std::fs::read_to_string(&path) else {
        return Reconcile;
    };
    let Some(ledger) = mount_identity::load(&request.package_name, request.pid) else {
        return Reconcile;
    };
    let aliases = crate::fuse_host::host_storage_alias_roots(&target, user);
    let view_current = || {
        if !current_host()
            || expected_start != Some(ledger.target_start_time)
            || ledger.is_poisoned()
            || !mount_identity::recorded_mounts_current(&ledger)
            || ledger
                .mounts
                .iter()
                .any(|m| m.dev != host.dev || !aliases.contains(&m.mount_point))
        {
            return false;
        }
        aliases.iter().all(|alias| {
            let Some(recorded) = ledger.mounts.iter().find(|m| &m.mount_point == alias) else {
                return alias != &target && matches!(std::fs::symlink_metadata(format!("/proc/{}/root{alias}", request.pid)),
                    Err(err) if err.kind() == std::io::ErrorKind::NotFound);
            };
            let (visible_path, expected_root) = if target == user_root {
                (alias.clone(), "/".to_string())
            } else {
                (format!("{alias}/{user}"), format!("/{user}"))
            };
            mount_identity::try_visible_mount_at(request.pid, &visible_path).is_ok_and(|entry|
                entry.is_some_and(|(point, live)| point == *alias && live.mount_id == recorded.mount_id
                    && live.dev == host.dev && live.root == expected_root))
        })
    };
    if !view_current()
        || state_value(&content, "app_start_time=").and_then(|s| s.parse::<u64>().ok())
            != expected_start
        || state_value(&content, "uid=").and_then(|s| s.parse::<i32>().ok()) != Some(request.uid)
        || state_value(&content, "package=") != Some(request.package_name.as_str())
        || !matches!(
            crate::fuse_supervisor::probe_endpoint(request.pid, &user_root),
            EndpointHealth::Healthy
        )
    {
        return Reconcile;
    }
    let config = fuse_config_from_request(request, None, None);
    if !crate::fuse_host::register_app_policy(
        &config,
        request.policy_fingerprint,
        crate::fuse_host_control::HOST_POLICY_ACK_BUDGET_MAX_MS,
    ) || !view_current()
        || !refresh_mount_state_fingerprint(request, &path, &content)
    {
        return Reconcile;
    }
    log::info!(
        "daemon shared host policy hot-updated pid={} pkg={} dev={} fingerprint={:016x}",
        request.pid,
        request.package_name,
        host.dev,
        request.policy_fingerprint
    );
    Applied
}

fn refresh_mount_state_fingerprint(request: &MountRequest, path: &str, content: &str) -> bool {
    let fingerprint = crate::config::SettingsHub::instance().config_fingerprint();
    let policy_fingerprint = request.policy_fingerprint;
    let mut replaced = false;
    let mut policy_replaced = false;
    let mut lines: Vec<String> = content
        .lines()
        .map(|line| {
            if line.starts_with("fingerprint=") {
                replaced = true;
                format!("fingerprint={fingerprint}")
            } else if line.starts_with("policy_fp=") {
                policy_replaced = true;
                format!("policy_fp={policy_fingerprint}")
            } else {
                line.to_string()
            }
        })
        .collect();
    if policy_replaced && !replaced {
        return false;
    }
    if !policy_replaced {
        // 旧格式状态文件没有 policy_fp 行：插到 fingerprint= 行之后，保持字段序稳定。
        let position = lines
            .iter()
            .position(|line| line.starts_with("fingerprint="))
            .map_or(0, |index| index + 1);
        lines.insert(position, format!("policy_fp={policy_fingerprint}"));
    }
    if !replaced {
        return false;
    }
    let updated = lines.join("\n");
    let temp = crate::fuse_session::mount_state_temp_path(path);
    if std::fs::write(&temp, format!("{updated}\n")).is_err()
        || std::fs::rename(&temp, path).is_err()
    {
        let _ = std::fs::remove_file(&temp);
        return false;
    }
    true
}

/// 以 daemon 身份（root）预建本次请求里每条路径映射的目标目录。
///
/// 口径与 companion 路径共用（`MountPlanner::prepare_mapping_target_dirs`）：公共目录目标
/// 归 media_rw、私有目标归应用 uid，已存在则一个元数据调用都不发。
///
/// 两条挂载路径都必须做：daemon 负责自己执行的挂载，companion 负责应用侧接入——只补一边
/// 会让走另一边的平台继续失败（CI 场景 39 在 A14/A17 走 companion、A13/15/16 走 daemon）。
fn prepare_mapping_target_dirs(request: &MountRequest) {
    if request.path_mappings.is_empty() {
        return;
    }
    let planner = crate::mount::MountPlanner::new(
        &request.package_name,
        request.uid,
        &request.app_data_dir,
        &request.redirect_target,
        false,
    );
    planner.prepare_mapping_target_dirs(&request.path_mappings, request.uid);
}

fn request_process_matches(request: &MountRequest, start: Option<u64>) -> bool {
    start.is_some_and(|ticks| crate::platform::is_process_instance_alive(request.pid, ticks))
        && crate::platform::proc_identity::read_proc_uid(request.pid) == Some(request.uid)
}

fn queued_reload_is_current(request: &MountRequest, start: Option<u64>) -> bool {
    has_current_mount_state(request)
        && !shared_host_ready_for_fallback(request)
        && mount_identity::load(&request.package_name, request.pid).is_some_and(|ledger| {
            ledger.target_pid == request.pid
                && ledger.package_name == request.package_name
                && Some(ledger.target_start_time) == start
                && !ledger.is_poisoned()
                && mount_identity::recorded_mounts_current(&ledger)
        })
}

pub(crate) fn shared_host_ready_for_fallback(request: &MountRequest) -> bool {
    if request.operation != MountOperation::Reload
        || request.storage_backend_mode != crate::config::StorageBackendMode::Auto
        || !crate::fuse_redirect::config::mount_request_has_explicit_rules(request)
        || !shared_host_preattach_candidate(request, &scoped_fuse_mount_roots(request))
        || read_fuse_host_session(&state_file_path(request)).is_some()
    {
        return false;
    }
    let user = crate::platform::user_id_from_uid(request.uid);
    let target = crate::fuse_redirect::config::host_attach_root_for_user(user);
    crate::fuse_host::can_attach_app(request.uid, &target)
        && crate::fuse_host::read_host_session_view().is_some_and(|host| {
            host.policy_fingerprints.get(&request.uid.cast_unsigned())
                == Some(&request.policy_fingerprint)
        })
}

pub fn execute_mount_request(
    request: &MountRequest,
    start: Option<u64>,
    recheck_current: bool,
) -> bool {
    let Some(_transaction) = crate::fuse_session::try_mount_transaction(request.pid) else {
        return false;
    };
    if !request_process_matches(request, start) {
        return false;
    }
    // companion 可能已在排队期间完成接入；持同一把锁核验后再决定是否摘除。
    if recheck_current
        && !crate::mount::own_private_pending::is_pending(&request.package_name)
        && queued_reload_is_current(request, start)
        && !crate::mount::own_private_media_restore_is_stale(
            request.pid,
            request.uid,
            &request.package_name,
        )
    {
        return true;
    }
    let started_ms = monotonic_ms();
    let initial_state = if request.operation == MountOperation::Disable {
        "disabled"
    } else {
        "applying"
    };
    crate::mount_intent::mark_state(
        &request.package_name,
        request.pid,
        request.uid,
        request.storage_backend_mode,
        request.config_version,
        initial_state,
    );
    if should_skip_for_stuck_children(request) {
        crate::mount_intent::mark_state(
            &request.package_name,
            request.pid,
            request.uid,
            request.storage_backend_mode,
            request.config_version,
            "failed",
        );
        return false;
    }
    let Some(_guard) = MountPidGuard::try_acquire(request) else {
        crate::mount_intent::mark_state(
            &request.package_name,
            request.pid,
            request.uid,
            request.storage_backend_mode,
            request.config_version,
            "duplicate",
        );
        return false;
    };
    // 映射目标目录必须在接入与策略生效前落到真实存储。bind 布局由规划器在挂载时顺带建好，
    // FUSE 布局没有对应的挂载动作承担这一步；而下载提供器等系统代写链路会先用 isDirectory
    // 判定目标父目录，缺失即放弃写入（CI 场景 39：`Failed to create parent for …`）。
    // 必须在父进程做：fork 之后的子进程禁止堆分配与全局锁等待。
    prepare_mapping_target_dirs(request);
    let is_success =
        run_mount_in_forked_child(request, start) && request_process_matches(request, start);
    let final_state = if !is_success {
        "failed"
    } else if request.operation == MountOperation::Disable {
        "disabled"
    } else {
        "mounted"
    };
    crate::mount_intent::mark_state(
        &request.package_name,
        request.pid,
        request.uid,
        request.storage_backend_mode,
        request.config_version,
        final_state,
    );
    if is_success && request.operation == MountOperation::Reload {
        maybe_probe_passthrough(request);
    }
    let total_ms = monotonic_ms().saturating_sub(started_ms);
    if total_ms >= DAEMON_MOUNT_SLOW_MS || !is_success {
        log::info!(
            "daemon mount pkg={} pid={} op={:?} ok={} allow={} excl={} sandbox={} ro={} map={} map_only={} ms={}",
            request.package_name,
            request.pid,
            request.operation,
            is_success,
            request.allowed_real_paths.len(),
            request.excluded_real_paths.len(),
            request.sandboxed_paths.len(),
            request.read_only_paths.len(),
            request.path_mappings.len(),
            request.is_mapping_mode_only,
            total_ms
        );
    }
    is_success
}

struct MountPidGuard {
    pid: i32,
}

impl MountPidGuard {
    fn try_acquire(request: &MountRequest) -> Option<Self> {
        let mut active = ACTIVE_MOUNT_PIDS
            .lock()
            .unwrap_or_else(|err| err.into_inner());
        if active.insert(request.pid) {
            return Some(Self { pid: request.pid });
        }

        log::warn!(
            "daemon mount duplicate pid={} pkg={} op={:?}",
            request.pid,
            request.package_name,
            request.operation
        );
        None
    }
}

impl Drop for MountPidGuard {
    fn drop(&mut self) {
        let mut active = ACTIVE_MOUNT_PIDS
            .lock()
            .unwrap_or_else(|err| err.into_inner());
        active.remove(&self.pid);
    }
}

/// fork 之前在父进程算好的挂载计划。
///
/// 子进程只保留调用线程，不能依赖其它父线程在 fork 瞬间持有的 malloc arena 或全局锁，
/// 所以所有可以提前得到的路径字符串都放在这里，子进程直接复用已分配好的内容。
struct MountForkPlan {
    /// 需要交给 FUSE 服务接管的挂载根，父子进程共用同一份结果。
    scoped_fuse_roots: Vec<String>,
    /// 挂载状态文件路径。
    state_path: String,
    /// 挂载状态文件的临时写入路径。
    temp_state_path: String,
    /// 本次请求按规则推导出的重叠挂载点，用于清理上一轮残留。
    overlay_targets: Vec<String>,
    /// 目标进程的 mount namespace 路径，已提前转换为 C 字符串。
    mount_namespace_path: Option<CString>,
    /// 父进程等待本次挂载结果的预算（秒），子进程据此给宿主策略登记的应答等待设上限。
    parent_timeout_sec: i64,
}

impl MountForkPlan {
    fn build(request: &MountRequest, parent_timeout_sec: i64) -> Self {
        let state_path = state_file_path(request);
        let temp_state_path = crate::fuse_session::mount_state_temp_path(&state_path);
        Self {
            scoped_fuse_roots: scoped_fuse_mount_roots(request),
            state_path,
            temp_state_path,
            overlay_targets: request_overlay_targets(request),
            mount_namespace_path: CString::new(format!("/proc/{}/ns/mnt", request.pid)).ok(),
            parent_timeout_sec,
        }
    }
}

/// 预接入共享宿主所需的最小剩余时间（毫秒）；不足则跳过预接入走 scoped。
const PREATTACH_MIN_REMAINING_MS: i64 = 1_500;

/// 预接入时给「拿到策略应答之后」预留的时间（毫秒）：接入本身、状态落账与结果回包。
///
/// 历史上这里扣的是一整个 `FUSE_READY_TIMEOUT_SEC`，理由是失败后要回退 scoped 会话、
/// 而 scoped 会话要等一个 FUSE_READY 周期。per-app scoped 会话退役后回退只剩 namespace
/// bind（毫秒级），继续按 4 秒预留会把「剩余 4–6 秒」的轮次一律算成应答预算不足：
/// 真机实证（2026-11-09，Android 14 CI 腿）热重载正好落在这个区间，
/// `policy_registration_failed` 让本该由宿主服务的视图降级成 bind，随后
/// `Android/data` 被 bind 成系统视图，应用对自己的私有树得到 EACCES。
const PREATTACH_ACK_RESERVE_MS: i64 = 2_000;

/// 父进程等待本次挂载结果的预算（秒）。
fn parent_recv_timeout_sec(scoped_fuse_roots: &[String]) -> i64 {
    PARENT_RECV_TIMEOUT_SEC
        .saturating_add(FUSE_READY_TIMEOUT_SEC.saturating_mul(scoped_fuse_roots.len() as i64))
}

fn run_mount_in_forked_child(request: &MountRequest, start: Option<u64>) -> bool {
    // fork 之后的子进程只保留调用线程。此时若再做堆分配、首次初始化或获取全局锁，
    // 可能因为其它父线程在 fork 瞬间持有 malloc arena 或全局锁而永久阻塞。
    // 因此把可以提前算出的字符串与路径列表全部在父进程算好，子进程只做 setns/mount/write。
    let parent_timeout_sec = parent_recv_timeout_sec(&scoped_fuse_mount_roots(request));
    let plan = MountForkPlan::build(request, parent_timeout_sec);
    let mut sockets = [0; 2];
    if unsafe { socketpair(AF_UNIX, SOCK_DGRAM, 0, sockets.as_mut_ptr()) } != 0 {
        log_errno("daemon socketpair failed");
        return false;
    }

    // 先在父进程走完私有日志通道初始化，避免子进程继承处于初始化中的 OnceLock 而永久阻塞。
    crate::logging::prepare_for_fork();
    let child = unsafe { libc::fork() };
    if child < 0 {
        log_errno("daemon fork failed");
        unsafe {
            close(sockets[0]);
            close(sockets[1]);
        }
        return false;
    }

    if child > 0 {
        unsafe { close(sockets[1]) };
        return handle_parent_process(child, sockets[0], parent_timeout_sec, &request.package_name);
    }

    unsafe { close(sockets[0]) };
    let ok = handle_child_process(request, &plan, sockets[1], start);
    // SAFETY: 当前分支运行在 fork 的子进程中，_exit 仅传回整数状态并跳过父进程的退出处理。
    unsafe { libc::_exit(i32::from(!ok)) };
}

fn handle_child_process(
    request: &MountRequest,
    plan: &MountForkPlan,
    sock: c_int,
    start: Option<u64>,
) -> bool {
    // 父进程只等 parent_timeout_sec：子进程必须在这之前回包，否则会被判卡死并 SIGKILL，
    // 这一轮挂载作废且可能留下死层。这里记下截止时间，后面所有可阻塞步骤都按剩余量收敛。
    let deadline_ms = crate::platform::paths::monotonic_ms()
        .saturating_add(plan.parent_timeout_sec.saturating_mul(1000));
    if !set_mount_namespace(plan.mount_namespace_path.as_deref())
        || !request_process_matches(request, start)
        || !mount_identity::namespace_identity(0)
            .is_some_and(|ns| Some(ns) == mount_identity::namespace_identity(request.pid))
    {
        let _ = send_mount_result(sock, -1);
        unsafe { close(sock) };
        return false;
    }

    // 重载摘除前先采一次视图根/映射目标最上层挂载，作为「重载前基线」。
    log_reload_view_root_stack(request, "before_clear");

    let cleanup = clear_previous_mounts(request, plan);
    if !cleanup.is_cleared() {
        log::warn!(
            "daemon mount cleanup incomplete pid={} pkg={}",
            request.pid,
            request.package_name
        );
    }
    // 上一轮挂载没有被确认清除时不再继续注入。
    //
    // 继续挂载只会在同一个挂载点上再叠一层：应用最终看到的是最顶层那份，而底下的死挂载
    // 仍然占用着挂载表，后续每一轮恢复都会让栈更高。这里把"摘除未验证"累计到账本，达到
    // 预算后显式拒绝注入，把问题暴露成持续可观测的状态，而不是让它无限叠加。
    if request.operation == MountOperation::Reload
        && cleanup == ClearOutcome::Unverified
        && let Some(mut ledger) = mount_identity::load(&request.package_name, request.pid)
    {
        let poisoned = ledger.record_detach_failure();
        let attempts = ledger.detach_attempts;
        let _ = mount_identity::save(&ledger);
        if poisoned {
            fuse_supervisor::record_action(
                RecoveryAction::RefusePoisoned,
                EndpointHealth::Unprobed(0),
            );
            log::error!(
                "daemon mount refused reason=detach_not_verified attempts={} pid={} pkg={}",
                attempts,
                request.pid,
                request.package_name
            );
        }
    }
    if request.operation == MountOperation::Reload && !cleanup.is_cleared() {
        let _ = send_mount_result(sock, -1);
        // SAFETY: sock 来自本进程已连接的 socketpair，且此处是唯一关闭路径。
        unsafe { close(sock) };
        return false;
    }
    clear_previous_allowed_real_backend_mounts(request);

    if request.operation == MountOperation::Disable {
        // 已确认清除时才丢弃账本：挂载明细已随卸载消失，保留它只会让后续监督把
        // "目标上没有本模块挂载"误判成需要重新注入的 Detached 状态。
        if cleanup.is_cleared() {
            let _ = mount_identity::remove(&request.package_name, request.pid);
            crate::mount::own_private_pending::clear(&request.package_name);
        }
        let _ = send_mount_result(sock, if cleanup.is_cleared() { 0 } else { -1 });
        // SAFETY: sock 来自本进程已连接的 socketpair，且此处是唯一关闭路径。
        unsafe { close(sock) };
        return cleanup.is_cleared();
    }

    let mut planner = MountPlanner::new(
        &request.package_name,
        request.uid,
        &request.app_data_dir,
        &request.redirect_target,
        false,
    );
    planner.set_file_monitor_enabled(request.is_file_monitor_enabled);
    let scoped_fuse_roots = plan.scoped_fuse_roots.as_slice();
    // 系统视图克隆：与 companion 路径同一口径，必须在**本模块任何挂载落地之前**取。
    // 落地之后经任何路径解析 `<...>/emulated/<user>` 都会命中我们自己的宿主会话，
    // root 请求没有会话策略（`fallback_deny`）→ ENOENT → 自有私有目录的恢复 bind 失败
    // （真机 2026-11-02：daemon 路径下 `own private restore failed … tmp/system_view`）。
    if let Some(clone) =
        crate::mount::SystemViewClone::capture(crate::platform::user_id_from_uid(request.uid))
    {
        planner.set_system_view_clone(clone);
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
    // 共享宿主必须先于 namespace 重定向接管存储根。否则应用在宿主挂载完成前会
    // 短暂看到 `/data/media/<user>/Android/data/<pkg>/sdcard`，SQLite 可能先打开
    // 其中的旧副本；之后宿主再覆盖同一挂载点，已打开的 inode 不会自动切换。
    //
    // 预登记要等宿主的应答，而控制通道是 daemon 与所有挂载 worker 共用的同一条 socket：
    // 并发登记时应答可能被别的 worker 取走，本方只能继续等，最坏会阻塞到预算耗尽。因此
    // 给它一个「剩余时间减去 scoped 回退所需」的上限，宁可提前放弃走 scoped，也不要挂在
    // 等应答上被父进程 SIGKILL。
    // 这里是**唯一**的宿主接入点。规划阶段不再为 FUSE 预留覆盖（一律 bind），因此挂载
    // 之后不再有第二次接入尝试——那会在已 bind 的目标上再叠一层 FUSE，清理时按路径只能
    // 摘掉栈顶，底层 bind 残留成永久叠挂。
    let preattached_host = preattach_shared_host(request, scoped_fuse_roots, deadline_ms);
    // 无规则短路标记贯穿成功分支：短路跳过 planner 完整路径后，state 落账
    // 也必须跳过（无挂载产物却留下 state=mounted 残留账，supervise/恢复流程
    // 会据此误判"已在场"——与 companion 侧 no_rules_short_circuit 同因）。
    let no_rules_short_circuit = preattached_host.is_err()
        && !crate::fuse_redirect::config::mount_request_has_policy_rules(request);
    if no_rules_short_circuit {
        // 无规则请求没有挂载需求。旧 state/ledger 已在 clear_previous_mounts
        // 中按 mount-id/source 归属验证清理；确认完成后还需确认账本记录目标上
        // 不再有 srx FUSE 层，才删除旧 ledger 并返回。不能继续进入普通成功分支，
        // 否则 scoped FUSE、私有目录恢复或 identity 落账会让无规则应用重新被接管。
        let ledger_mounts_cleared = mount_identity::load(&request.package_name, request.pid)
            .is_none_or(|ledger| {
                ledger.mounts.iter().all(|mount| {
                    crate::mount_ledger::live_mounts_at(request.pid, &mount.mount_point)
                        .iter()
                        .all(|live| !live.source.starts_with("srx_fuse"))
                })
            });
        if !cleanup.is_cleared() || !ledger_mounts_cleared {
            log::warn!(
                "daemon no-rules request refused: previous mounts not cleared pid={} pkg={}",
                request.pid,
                request.package_name
            );
            let _ = send_mount_result(sock, -1);
            // SAFETY: sock 来自本进程已连接的 socketpair，且此处是唯一关闭路径。
            unsafe { close(sock) };
            return false;
        }
        let _ = mount_identity::remove(&request.package_name, request.pid);
        crate::mount::own_private_pending::clear(&request.package_name);
        let _ = send_mount_result(sock, 0);
        // SAFETY: sock 来自本进程已连接的 socketpair，且此处是唯一关闭路径。
        unsafe { close(sock) };
        return true;
    }
    let ok = if preattached_host.is_ok() {
        true
    } else if request.is_monitor_only {
        planner.ensure_mount_namespace_prepared()
    } else if request.is_mapping_mode_only {
        planner.apply_path_mappings_only(
            &request.path_mappings,
            &request.sandboxed_paths,
            &request.read_only_paths,
            // 第四个参数是「由 FUSE 覆盖、规划阶段跳过 bind」的根。scoped 会话已退役，
            // 现在只有共享宿主能提供 FUSE；宿主接入成功时根本不会走到这里（`ok = true`），
            // 走到这里就说明本轮只有 namespace bind。因此一律传空：所有路径都由 bind 表达，
            // 不再存在「等一个永远不会来的 FUSE 会话」的悬空根。
            &[],
        )
    } else {
        planner.apply_sdcard_redirect(
            &request.allowed_real_paths,
            &request.excluded_real_paths,
            &request.read_only_paths,
            &request.path_mappings,
            &[],
        )
    };
    if ok {
        let fuse_roots = scoped_fuse_roots;
        log_scoped_mount_roots(
            "daemon hybrid fuse",
            &request.package_name,
            request.pid,
            fuse_roots,
        );
        // 闸门判定与规划同源（`scoped_fuse_mount_roots_for_request` 内部用的是同一个函数）；
        // 这里取出来只为让 selection_reason 如实区分「能力未放行」与「规则本来不需要 FUSE 根」。
        let gate_allowed = crate::fuse_redirect::config::scoped_mount_allowed_for_scope(
            &request.package_name,
            request.storage_backend_mode,
        );
        // 宿主真的把存储视图根盖住时（本轮新建或既有层已在服务），`Android/data|media|obb`
        // 由 FUSE 数据面自理，不能再叠一层系统视图 bind；纯 bind 轮次则相反，必须恢复
        // 私有目录。这个判据此前取自「规划根」，规划根在 bind 路径下非空会误判成已覆盖，
        // 现在改为**事实判定**：本轮接入成功，或当前宿主会话仍在该应用的视图根上服务。
        let host_covers_view =
            preattached_host.is_ok() || host_session_serves_view_root(request.uid);
        let view_root_for_private = {
            let user_id = crate::platform::user_id_from_uid(request.uid);
            crate::platform::paths::storage_user_root_for_user(user_id)
        };
        let (fuse_children, attempt, host_skip) = match preattached_host {
            Ok(state) => (vec![state], ScopedMountAttempt::Ready, None),
            Err(reason) => {
                if !fuse_roots.is_empty() && reason.counts_as_attempt_failure() {
                    // 这条规则本该有 FUSE 视图，而且这次是真的尝试过并失败：计入预算。
                    (Vec::new(), ScopedMountAttempt::Failed, Some(reason))
                } else if !fuse_roots.is_empty() {
                    // 根不满足接入条件 / 宿主尚未就绪：属「没试」，不计失败预算。开机
                    // 风暴期这类判定可能连发十余次，计进预算会让该应用整轮开机都不再
                    // 尝试 FUSE——真机 2026-11-05 的 sau 沙盒正是这样被锁死的。
                    (Vec::new(), ScopedMountAttempt::GateBlocked, Some(reason))
                } else if gate_allowed {
                    (Vec::new(), ScopedMountAttempt::NoRootsNeeded, None)
                } else {
                    (Vec::new(), ScopedMountAttempt::GateBlocked, None)
                }
            }
        };
        if let Some(reason) = host_skip {
            // 现场可判定的一条结论：这个应用的规则本该走 FUSE，但 FUSE 视图没建起来。
            // 附带设备节点、宿主与会话能力三段事实，便于把「设备不支持」「配置没规则」
            // 「策略没登记」与「接入失败」区分开——issue 里只要贴这一行就能定位方向。
            log::warn!(
                "daemon fuse view unavailable reason={} fallback=namespace_bind pid={} pkg={} planned_roots={} fuse_device={} capability={} host_session={}",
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
        let mut mounted_targets = planner.take_mounted_targets();
        // 仍在应用命名空间内，就地核对本轮目标的可见性，给热重载类问题留下应用视角证据。
        log_mounted_target_view(&mounted_targets, request);
        // 重建后再采一次，与 before_clear 对照，判断重载是否真的换掉了视图根最上层。
        log_reload_view_root_stack(request, "after_mount");
        if !cleared_system_view_before_preattach
            && crate::system_fuse_view::should_clear_system_fuse_view_for_platform()
        {
            crate::system_fuse_view::clear_system_fuse_view_for_package(
                request.uid,
                &request.package_name,
            );
            if !request.path_mappings.is_empty() {
                planner.reapply_path_mappings_only(&request.path_mappings);
            }
            // 摘除的 MNT_DETACH 可能已把旧映射挂载级联摘掉，无论重建是否成功都要重取一次，
            // 否则状态文件会记录已不存在的挂载，后续恢复流程据此误判为“仍在场”。
            mounted_targets = planner.take_mounted_targets();
        }
        if !write_mount_state(request, plan, &mounted_targets, &fuse_children) {
            // 状态写失败必须回滚本轮全部挂载：state 与账本都没有记录时，这些层没有
            // 任何归属判据，后续清理流程不知道它们存在，配置变更也无法把它们替换掉，
            // 只能留到应用退出。先按挂载记录反序摘 bind 层，再回滚 FUSE 目标（宿主
            // 会话跨应用共享，回滚只卸载目标、不终止宿主进程）。
            let detached = crate::fuse_session::detach_round_mount_targets(&mounted_targets);
            log::warn!(
                "daemon mount state save failed pid={} pkg={} rollback_mounts={} rollback_targets={}",
                request.pid,
                request.package_name,
                fuse_children.len(),
                detached
            );
            rollback_scoped_fuse_services(&fuse_children);
            let _ = send_mount_result(sock, -1);
            // SAFETY: sock 是本次挂载请求自有的控制连接，本分支直接结束不再使用。
            unsafe { close(sock) };
            return false;
        }
        // 自有私有目录恢复放在所有存储根挂载动作之后（与 companion 路径同顺序）：
        // 提前到 apply 阶段做会被随后的视图根 FUSE 挂载整体遮蔽。scoped 根透传给
        // data/obb 的覆盖跳过判据，语义与失败留痕见
        // `MountPlanner::restore_own_private_system_view`。
        // 走到这里时存储根要么已由宿主覆盖（不会执行到本行），要么就是纯 namespace bind，
        // 没有任何 FUSE 层压着 `Android/data|media|obb`，私有目录恢复应按「无覆盖」处理。
        let private_skip_roots: Vec<String> = if host_covers_view {
            vec![view_root_for_private]
        } else {
            Vec::new()
        };
        let restored_own_private = planner.restore_own_private_system_view(&private_skip_roots);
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
        planner.detach_real_storage_anchor();
        record_mount_identity(request, &mounted_targets, &fuse_children);
        // 挂载结论（能力快照与 backend_effective 选择日志）紧挨成功回包产生，不提前登记。
        // 写状态失败会把本轮挂载整轮摘除，结论提前写下去等于宣称一个已经不存在的 backend：
        // 现场按 `backend_effective ... effective=fuse` 判断「FUSE 已生效」就会被误导，
        // 能力快照也会把这次失败计入成功。回滚轮次因此不产生结论行，只留回滚告警。
        conclude_scoped_mount(ScopedMountReport {
            package_name: &request.package_name,
            pid: request.pid,
            requested_mode: request.storage_backend_mode,
            log_prefix: "daemon hybrid fuse",
            roots_planned: fuse_roots.len(),
            sessions: fuse_children.len(),
            attempt,
            ready_reason: "scoped_mount_ready",
            failed_reason: "scoped_mount_failed",
            unavailable_reason: host_skip.map(|reason| reason.as_str()),
        });
        let _ = send_mount_result(sock, 0);
        unsafe { close(sock) };
        return true;
    }

    let _ = send_mount_result(sock, -1);
    unsafe { close(sock) };
    false
}

/// 在任何 namespace 重定向前接入共享宿主，避免应用先打开重定向沙盒中的文件。
///
/// 只有 Auto 模式且规划根已经收敛为整棵用户存储视图时才允许提前接管；其它模式
/// 继续走原有 scoped/namespace 挂载流程。预接管只尝试共享宿主，失败后由后续挂载
/// 流程启动 scoped 会话，避免先启动再回滚一份多余的 FUSE 服务。
/// 当前宿主会话是否已经在服务该应用的存储视图根。
///
/// 与 [`preattach_shared_host`] 里「当前宿主层已在服务」的判据同源：比对视图根最上层的
/// 超级块 dev 与当前宿主会话的 dev。热重载失败回退 namespace bind 时，上一轮宿主层往往
/// 仍在位；此时若按「无覆盖」恢复 `Android/data|media|obb` 的系统视图 bind，就会造出
/// 「根 FUSE + 私有树系统视图」的混合视图——读取自己私有树里属主漂移的条目会经系统视图
/// 得到 EACCES，而同一路径在宿主会话里本是可读的（真机 2026-11-09 Android 14 CI 腿实证）。
fn host_session_serves_view_root(uid: i32) -> bool {
    let Some(view) = crate::fuse_host::read_host_session_view() else {
        return false;
    };
    let attach_root = crate::fuse_redirect::config::host_attach_root_for_user(
        crate::platform::user_id_from_uid(uid),
    );
    crate::fuse_session::storage_view_top_dev(&attach_root).as_deref() == Some(view.dev.as_str())
}

/// 预接入共享宿主。整段必须在 `deadline_ms`（父进程等待本轮挂载的截止时刻）之前完成。
///
/// 这里有两处会阻塞：策略登记要等宿主应答（共用控制通道，应答可能被别的 worker 取走），
/// 接入要对 `/storage/emulated/<user>` 做 `open_tree` + `move_mount`（遍历应用命名空间里的
/// FUSE 挂载，共享会话只有一条连接，开机风暴时 `fuse_get_req` 会把进程卡在 D 态，只有
/// SIGKILL 能打断）。两者都不能用固定超时：固定值比父进程预算长时，子进程必然先被判卡死
/// 杀掉，这一轮挂载作废且可能留下死层。预算不够就整段跳过，走始终可用的 scoped 路径。
fn preattach_shared_host(
    request: &MountRequest,
    scoped_fuse_roots: &[String],
    deadline_ms: i64,
) -> Result<FuseMountState, HostSessionSkip> {
    if !shared_host_preattach_candidate(request, scoped_fuse_roots) {
        return Err(preattach_skip_reason(request));
    }
    // 剩下的时间连"回一个失败结果"都不够时，直接放弃预接入。
    let remaining_ms = deadline_ms.saturating_sub(crate::platform::paths::monotonic_ms());
    if remaining_ms < PREATTACH_MIN_REMAINING_MS {
        log::warn!(
            "daemon shared host preattach skipped reason=budget pid={} pkg={} remaining_ms={}",
            request.pid,
            request.package_name,
            remaining_ms
        );
        return Err(HostSessionSkip::AttachFailed);
    }
    let user_id = crate::platform::user_id_from_uid(request.uid);
    // 接入目标是视图根（上提模式下是 `…/emulated`），与用户根不同：用户根仍用于私有目录
    // 恢复与状态判定，二者不能混用。
    let attach_root = crate::fuse_redirect::config::host_attach_root_for_user(user_id);

    let Some(host) = crate::fuse_host::get_fuse_host() else {
        return Err(HostSessionSkip::NoSharedHost);
    };
    let policy_config = fuse_config_from_request(request, None, None);
    // 登记应答预算：只给接入与落账留出 [`PREATTACH_ACK_RESERVE_MS`]。宿主侧应答是同一会话
    // 内的阻塞 recv + 立刻回包，正常是毫秒级；预算紧也不能直接判失败（见
    // `await_policy_ack` 的收敛逻辑），否则会把「来得及」的热重载降级成 namespace bind。
    let ack_budget_ms = deadline_ms
        .saturating_sub(crate::platform::paths::monotonic_ms())
        .saturating_sub(PREATTACH_ACK_RESERVE_MS)
        .clamp(0, crate::fuse_host_control::HOST_POLICY_ACK_BUDGET_MAX_MS);
    // 登记先执行（宿主会话按 uid 持有策略，是接入的前置），再判闸门与登记结果：
    // 两个失败原因必须分开上报，否则现场无法区分「这个根不允许接入」与「策略没进会话」。
    let registered = crate::fuse_host::register_app_policy(
        &policy_config,
        request.policy_fingerprint,
        ack_budget_ms,
    );
    if !crate::fuse_host::can_attach_app(request.uid, &attach_root) {
        return Err(HostSessionSkip::AttachGateClosed);
    }
    if !registered {
        return Err(HostSessionSkip::PolicyRegistrationFailed);
    }
    // 接入预算：登记之后再按剩余时间收敛。接入失败还要回退 scoped，而 scoped 自己要等
    // 一个 FUSE_READY 周期，再加结果回包与状态落盘，因此两部分都要从剩余时间里扣掉；
    // 否则接入把时间耗光，回退也没机会完成，子进程照样会撞上父进程的超时判定。
    let attach_timeout_sec = deadline_ms
        .saturating_sub(crate::platform::paths::monotonic_ms())
        .saturating_sub(
            FUSE_READY_TIMEOUT_SEC
                .saturating_add(1)
                .saturating_mul(1000),
        )
        .saturating_div(1000)
        .clamp(1, crate::fuse_host::HOST_ATTACH_TIMEOUT_SEC);
    // 视图根已被**当前**宿主会话服务（daemon reconcile 抢先挂好或上一轮保留）：本轮不再
    // 叠层，但仍要按宿主挂载记账——否则状态文件里没有这条目标，下一轮清理会漏摘，
    // 挂载层没有任何归属判据。判据必须是「当前会话」：旧代际的层已经失效，仍需重新挂。
    let view = crate::fuse_host::HostSessionView::from(host.as_ref());
    if crate::fuse_host::host_storage_aliases_current(
        &attach_root,
        crate::platform::user_id_from_uid(request.uid),
        &view.dev,
    ) {
        log::info!(
            "daemon shared host preattach skipped, current host layer already serving pid={} pkg={} target={}",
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
    let Some(state) = try_bind_to_fuse_host(&host, request, &attach_root, attach_timeout_sec)
    else {
        return Err(HostSessionSkip::AttachFailed);
    };
    log::info!(
        "daemon shared host preattached pid={} pkg={} target={}",
        request.pid,
        request.package_name,
        attach_root
    );
    Ok(state)
}

/// 预接入闸门未放行时的原因归类（只用于日志与能力快照，不参与任何行为分支）。
fn preattach_skip_reason(request: &MountRequest) -> HostSessionSkip {
    if !crate::fuse_redirect::config::mount_request_has_policy_rules(request) {
        return HostSessionSkip::NoPolicyRules;
    }
    // 全隔离（规则数组全空但语义是 deny-all + 沙盒）：闸门按「显式规则」判定，
    // 因此不接入 FUSE。单独上报，避免与下面那种「根/映射不允许」混为一谈。
    if !crate::fuse_redirect::config::mount_request_has_explicit_rules(request) {
        return HostSessionSkip::NoExplicitRules;
    }
    // 有规则却没成为候选：模式不是 auto/monitor、规划根不是整棵存储视图根，或含
    // 必须靠 namespace bind 才能表达的 fs 侧映射。
    HostSessionSkip::AttachGateClosed
}

/// 只为带有重定向规则或显式启用监视的请求预接宿主视图。
fn shared_host_preattach_candidate(request: &MountRequest, scoped_fuse_roots: &[String]) -> bool {
    // 监视专用请求登记直通策略；其余无策略 UID 不得接入 deny-all 的宿主视图。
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
    if crate::domain::mappings_need_namespace_mount(
        request.uid,
        &request.app_data_dir,
        &request.redirect_target,
        &request.path_mappings,
    ) {
        return false;
    }
    let user_id = crate::platform::user_id_from_uid(request.uid);
    let storage_root = crate::platform::paths::storage_user_root_for_user(user_id);
    scoped_fuse_roots.len() == 1
        && crate::platform::paths::normalize_syntax(&scoped_fuse_roots[0])
            == crate::platform::paths::normalize_syntax(&storage_root)
}

fn scoped_fuse_mount_roots(request: &MountRequest) -> Vec<String> {
    let roots = crate::fuse_redirect::scoped_fuse_mount_roots_for_request(request);
    // Auto 模式的目标形态是共享宿主会话：把按目录 scoped 根收敛成存储视图根，宿主会话
    // 按 uid 持有同一份规则，一个整根会话即可表达相同语义。收敛后的整根在
    // `start_fuse_service_for_root` 里命中接入闸门（闸门本来就只放行存储视图根），接入
    // 失败时该函数自己回退 scoped——含整根 scoped，与部分失败收敛路径一致。
    //
    // 宿主未就绪时**等待建立**而不是按旧规划挂上再事后迁移：迁移要在应用命名空间里
    // 先卸旧 scoped 层、再挂新层，中间应用对该路径的访问会穿透到真实存储（fail-open
    // 窗口）；等待发生在挂载应答返回之前，应用进程尚未恢复运行，一次挂载到位。
    // 接入被显式关闭、等待超时或处于失败冷却期时保持原规划——旧数据面照常服务。
    //
    // 存在私有 fs 侧映射时保持按目录规划：宿主策略层只覆盖存储视图，target 在视图外
    // 的映射会被宿主忽略，写入穿透到默认重定向根（真机实证：scenario 35 的
    // Download/X → /data/user/0/<pkg>/no_backup 在收敛路径下落到 sdcard 沙盒）。
    // 按目录 scoped 会话与命名空间 bind 才能完整表达这类映射。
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
    if !crate::fuse_host::wait_for_host_session() {
        // 诊断：回落旧规划必须留下原因（开关关闭 / 等待超时 / 失败冷却），否则
        // "宿主明明活着却规划成按目录根"这类矛盾只能靠猜。
        log::info!(
            "daemon fuse host wait not ready roots={} mode={} pid={} pkg={}",
            roots.len(),
            request.storage_backend_mode.as_str(),
            request.pid,
            request.package_name
        );
        return roots;
    }
    let user_id = crate::platform::user_id_from_uid(request.uid);
    let view_root = paths::storage_user_root_for_user(user_id);
    if roots.len() == 1 && paths::normalize_syntax(&roots[0]) == paths::normalize_syntax(&view_root)
    {
        return roots;
    }
    log::info!(
        "daemon fuse host preferred collapse roots={} -> view root pid={} pkg={}",
        roots.len(),
        request.pid,
        request.package_name
    );
    vec![view_root]
}

/// B2-b：把应用接入共享宿主 FUSE 会话。
///
/// 跨命名空间的取句柄与 bind 都收敛在 [`crate::fuse_host::attach_app_to_host`]：daemon 与
/// companion 两条路径必须用同一份实现，否则一处改了命名空间处理、另一处还在旧写法，
/// 应用会因挂载落在错误命名空间而静默失去重定向。
///
/// 记账上要与 scoped 会话区分：宿主会话是跨应用共享的，`child` 不能填宿主 pid，
/// 否则下一轮清理会把它当成本应用的子进程终止掉，连带打掉其它应用的挂载。
fn try_bind_to_fuse_host(
    host: &crate::fuse_host::FuseHost,
    request: &MountRequest,
    mount_root: &str,
    attach_timeout_sec: i64,
) -> Option<FuseMountState> {
    let attached = crate::fuse_host::attach_app_to_host(
        &crate::fuse_host::HostSessionView::from(host),
        mount_root,
        crate::platform::user_id_from_uid(request.uid),
        request.uid,
        attach_timeout_sec,
    )?;
    log::info!(
        "daemon fuse host attach ok pid={} pkg={} target={} host={}",
        request.pid,
        request.package_name,
        attached.target,
        attached.host_pid
    );
    // move_mount 完成即传播已发生：事件通知宿主摘除 /data/media/0 副本（挂载表
    // 卫生；数据面已由 f2fs 直连锚点解耦）。fire-and-forget，不阻塞接入。
    crate::fuse_host_control::notify_host_unpropagate();
    Some(FuseMountState {
        target: attached.target,
        child: 0,
        child_start_time_ticks: 0,
        host_session: Some((attached.host_pid, attached.host_start_time_ticks)),
    })
}

/// 以 root 在宿主原挂载上只读探测内核 open 回包，不在公共视图创建、覆盖或删除文件。
/// 系统标记不可用时保持 unknown；只有确认宿主 inode 后的 open/read EIO 才触发降级。
fn maybe_probe_passthrough(request: &MountRequest) {
    static PROBING: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
    // 逃生口存在时不探测（用户已显式关闭，无降级意义）。
    if crate::config::is_fuse_passthrough_disabled() {
        return;
    }
    // 本 boot 已有判定（ok/broken）则无需再探；unknown 才探测。
    if crate::config::fuse_passthrough_probe_state().is_some() {
        return;
    }
    if request.pid <= 0 || request.uid < 10_000 {
        return;
    }
    let Some(host) = crate::fuse_host::get_fuse_host() else {
        return;
    };
    if PROBING.swap(true, Ordering::Relaxed) {
        return;
    }
    let app_pid = request.pid;
    let app_uid = request.uid;
    let user_id = crate::platform::user_id_from_uid(app_uid);
    let host_pid = host.child_pid;
    let host_start = host.child_start_time_ticks;
    let host_dev = host.dev.clone();
    let probe_view = format!(
        "/proc/{host_pid}/root{}/{user_id}/Android/data/.nomedia",
        host.mount_point
    );
    let package_name = request.package_name.clone();
    let spawn_result = std::thread::Builder::new()
        .name("srx-pt-probe".into())
        .spawn(move || {
            match read_passthrough_probe(&probe_view, &host_dev) {
                Ok(ok) => {
                    crate::config::write_fuse_passthrough_probe_state(ok);
                    if ok {
                        log::info!(
                            "passthrough probe ok pkg={package_name} uid={app_uid} pid={app_pid}"
                        );
                    } else {
                        log::warn!("passthrough probe EIO pkg={package_name} host={host_pid}");
                        crate::fuse_terminate::terminate_fuse_process(host_pid, Some(host_start));
                    }
                }
                Err(error) => {
                    log::warn!("passthrough probe inconclusive path={probe_view} err={error}");
                }
            }
            PROBING.store(false, Ordering::Relaxed);
        });
    if let Err(error) = spawn_result {
        PROBING.store(false, Ordering::Relaxed);
        log::warn!("passthrough probe spawn failed err={}", error);
    }
}

fn read_passthrough_probe(path: &str, host_dev: &str) -> std::io::Result<bool> {
    use std::io::Error;
    use std::os::fd::AsRawFd;
    use std::os::unix::fs::{MetadataExt, OpenOptionsExt};

    let inode = std::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_PATH)
        .nofollow(true)
        .open(path)?;
    let metadata = inode.metadata()?;
    let dev = metadata.dev();
    if !metadata.is_file() || format!("{}:{}", libc::major(dev), libc::minor(dev)) != host_dev {
        return Err(Error::from_raw_os_error(libc::EXDEV));
    }
    // 按已核对的 inode 重开；路径替换或卸载不能把其它文件系统的结果算作本宿主的判定。
    let pinned = format!("/proc/self/fd/{}", inode.as_raw_fd());
    probe_verified_inode(std::fs::File::open(pinned))
}

fn probe_verified_inode(reopened: std::io::Result<impl std::io::Read>) -> std::io::Result<bool> {
    match reopened.and_then(|mut file| file.read(&mut [0])) {
        Ok(_) => Ok(true),
        Err(error) if error.raw_os_error() == Some(libc::EIO) => Ok(false),
        Err(error) => Err(error),
    }
}

#[cfg(test)]
#[path = "../tests/native-unit/passthrough_probe.rs"]
mod passthrough_probe_tests;

fn set_mount_namespace(ns_path: Option<&CStr>) -> bool {
    // 路径在 fork 之前就已经转换好，这里只做 open/setns，避免子进程再次堆分配。
    let Some(c_path) = ns_path else {
        return false;
    };
    // SAFETY: open 系统调用，c_path 是有效的 C 字符串指针。
    let fd = unsafe { open(c_path.as_ptr(), O_RDONLY | O_CLOEXEC) };
    if fd < 0 {
        log_errno("daemon ns open failed");
        return false;
    }
    let file = UniqueFd::new(fd);
    // SAFETY: setns 系统调用，file 是有效的 namespace 文件描述符。
    if unsafe { setns(file.get(), CLONE_NEWNS) } != 0 {
        log_errno("daemon setns failed");
        return false;
    }
    true
}

fn handle_parent_process(
    child: i32,
    sock: c_int,
    primary_timeout_sec: i64,
    package_name: &str,
) -> bool {
    set_recv_timeout(sock, child, primary_timeout_sec);
    let mut result: i32 = -1;
    let expected = std::mem::size_of::<i32>().cast_signed();
    let mut n = recv_result(sock, &mut result);
    let mut should_reap_nonblocking = false;
    if n != expected {
        log_child_diagnostics(child, "primary_timeout");
        let _ = unsafe { libc::kill(child, SIGTERM) };
        set_recv_timeout(sock, child, PARENT_RECV_GRACE_TIMEOUT_SEC);
        n = recv_result(sock, &mut result);
        if n != expected {
            log_child_diagnostics(child, "grace_timeout");
            should_reap_nonblocking = true;
            let _ = unsafe { libc::kill(child, SIGKILL) };
        }
    }
    unsafe { close(sock) };
    if !reap_child(child, should_reap_nonblocking) {
        remember_stuck_mount_child(child, package_name);
    }
    result == 0
}

/// 上一轮挂载的清理结果。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ClearOutcome {
    /// 已确认目标上不再有本模块的挂载层，可以安全注入。
    Cleared,
    /// 外部子挂载占用用户入口，本轮未尝试摘除，不消耗重试预算。
    Preserved,
    /// 存在无法确认清除的残留：可能是其它组件的挂载，或卸载被内核拒绝。
    Unverified,
}

impl ClearOutcome {
    fn is_cleared(&self) -> bool {
        matches!(self, Self::Cleared)
    }
}

fn shared_host_children_owned(
    targets: &[String],
    saved: &[String],
    ledger: Option<&MountLedger>,
    user: i32,
) -> bool {
    let aliases = crate::fuse_host::host_storage_alias_roots("/storage/emulated", user);
    for parent in targets.iter().chain(saved).filter(|p| aliases.contains(p)) {
        let live_parent = match mount_identity::try_topmost_live_mount(0, parent) {
            Ok(Some(live)) => live,
            Ok(None) => continue,
            Err(_) => return false,
        };
        if !crate::fuse_host::is_module_fuse_mount(&live_parent) {
            continue;
        }
        let path = format!("{parent}/{user}");
        match mount_identity::try_topmost_live_mount(0, &path) {
            Ok(None) => {}
            Ok(Some(layer))
                if ledger.is_some_and(|l| {
                    l.mounts.iter().any(|m| {
                        m.mount_point == path && m.mount_id == layer.mount_id && m.dev == layer.dev
                    })
                }) => {}
            _ => {
                log::warn!(
                    "daemon refuses to detach parent with unverified child target={}",
                    path
                );
                return false;
            }
        }
    }
    true
}

/// 清理上一轮挂载。
///
/// 状态文件里的目标路径上可能压着本模块的挂载，也可能已被其它组件（例如系统
/// MediaProvider 的 FUSE）或本模块的新会话接管。这里先按账本校验归属再摘除，只有确认
/// 目标上没有本模块的挂载层时才返回 [`ClearOutcome::Cleared`]。
///
/// 状态文件删除失败仍返回未确认，保留账本供下一轮校验，不能继续注入。
fn clear_previous_mounts(request: &MountRequest, plan: &MountForkPlan) -> ClearOutcome {
    let state_path = plan.state_path.as_str();
    let fuse_children = read_fuse_children(state_path);
    let mut targets = read_mount_targets(state_path);
    // 短路场景可能没有 state 文件，但历史版本已经写过 mount_identity；
    // 仅依赖 state 会让这些挂载层永久漏清理，之后每轮 supervise 都可能继续叠挂。
    // 先把账本登记的目标加入候选，实际摘除仍由 mount_id/dev 归属校验保护。
    let ledger = mount_identity::load(&request.package_name, request.pid).filter(|ledger| {
        ledger.target_is_current()
            && mount_identity::namespace_identity(0) == Some(ledger.namespace)
    });
    if let Some(ledger) = ledger.as_ref() {
        targets.extend(ledger.mounts.iter().map(|mount| mount.mount_point.clone()));
    }
    let user_id = crate::platform::user_id_from_uid(request.uid);
    // 接入中断可能发生在移走系统视图之后、发布账本之前。
    let Ok(saved_targets) = crate::fuse_host::saved_view_targets(0, user_id) else {
        return ClearOutcome::Unverified;
    };
    // 摘除父层会连带摘除子挂载，必须在改变任一入口前排除未登记的用户根覆盖。
    if !shared_host_children_owned(&targets, &saved_targets, ledger.as_ref(), user_id) {
        return ClearOutcome::Preserved;
    }
    targets.extend(saved_targets.iter().cloned());
    targets.extend(plan.overlay_targets.iter().cloned());
    // path_mappings 热重载必须显式覆盖全部存储别名根：旧状态文件可能来自 companion
    // 或上一轮部分失败，只记录了子映射目标；若漏掉视图根，旧沙箱层会继续压在新映射层上。
    // 仅在挂载形态发生变化时扩大清理集合，普通 reload 仍按状态文件精确清理。
    if request.operation == MountOperation::Reload
        && !request.path_mappings.is_empty()
        && request.uid >= 0
    {
        let user_id = crate::platform::user_id_from_uid(request.uid);
        targets.extend(crate::platform::paths::storage_alias_roots_for_user(
            user_id,
        ));
    }
    let targets = module_paths::normalize_mount_targets(&targets);
    if targets.is_empty() && fuse_children.is_empty() {
        // 两个账本都为空不代表命名空间干净：写状态失败、账本被外部清理或旧版本
        // 残留都可能在目标上留下本模块的层，而这些层没有记录，后续清理不会再被
        // 加入候选。这里按模块挂载来源做一次兜底识别与摘除，只处理判定为本应用
        // 重定向的层；仍有无法摘除的层时保守返回 Unverified，不进入挂载。
        let Some(leftovers) =
            crate::module_mount_source::app_redirect_mounts_in(0, &request.package_name)
        else {
            return ClearOutcome::Unverified;
        };
        let mut leftover_cleared = true;
        for mount in leftovers.iter().rev() {
            let Ok(c_target) = CString::new(mount.mount_point.as_str()) else {
                leftover_cleared = false;
                continue;
            };
            // SAFETY: c_target 是以 NUL 结尾的合法路径且在本次调用期间保持存活；
            // MNT_DETACH 只影响当前命名空间的挂载视图，不触碰其它命名空间。
            if unsafe { umount2(c_target.as_ptr(), MNT_DETACH) } == 0 {
                log::info!(
                    "daemon unmount unrecorded layer target={} source={} mount_id={}",
                    mount.mount_point,
                    mount.source,
                    mount.mount_id
                );
                continue;
            }
            let errno = last_errno();
            if errno != libc::EINVAL && errno != libc::ENOENT {
                log::warn!(
                    "daemon unmount unrecorded layer failed target={} mount_id={} errno={} {}",
                    mount.mount_point,
                    mount.mount_id,
                    errno,
                    errno_text(errno)
                );
                leftover_cleared = false;
            }
        }
        let state_removed =
            std::fs::remove_file(state_path).is_ok() || std::fs::metadata(state_path).is_err();
        if state_removed
            && let Some(ledger) = ledger.as_ref()
            && ledger.mounts.is_empty()
        {
            let _ = mount_identity::remove(&request.package_name, request.pid);
        }
        // 摘掉栈顶可能露出旧层；本轮未确认清空时停止注入，留给下一轮继续核验。
        let no_leftovers =
            crate::module_mount_source::app_redirect_mounts_in(0, &request.package_name)
                .is_some_and(|mounts| mounts.is_empty());
        return if state_removed && leftover_cleared && no_leftovers {
            ClearOutcome::Cleared
        } else {
            ClearOutcome::Unverified
        };
    }
    let mut outcome = ClearOutcome::Cleared;
    // 目标已经按深度降序排列；先摘子挂载，避免父层摘除后查询到另一个视图。
    for target in &targets {
        // 判定必须在摘除本目标之前完成：摘完之后"最上层"就只剩底层视图，
        // 再也分不出那一层是本模块的沙箱根还是平台自己挂的。
        let live = mount_identity::topmost_live_mount(0, target);
        let live_layer = live
            .as_ref()
            .map(|mount| (mount.source.as_str(), mount.root.as_str()));
        if should_keep_reload_redirect_root(target, request, &plan.scoped_fuse_roots, live_layer) {
            log::info!(
                "daemon unmount keep redirect root target={} mount_id={}",
                target,
                live.as_ref().map_or(0, |mount| mount.mount_id)
            );
            continue;
        }
        // 映射切换也保留精确身份，系统 FUSE 上的私有 bind 不能仅靠超级块辨认。
        if !clear_mount_target_stack_verified(target, ledger.as_ref(), request.uid) {
            outcome = ClearOutcome::Unverified;
        }
    }
    for child in &fuse_children {
        if !terminate_recorded_fuse_child(child) {
            outcome = ClearOutcome::Unverified;
        }
    }
    for target in saved_targets {
        if crate::fuse_host::restore_saved_view(&target, user_id) != Ok(true) {
            log::warn!("daemon system view restore failed target={}", target);
            if outcome.is_cleared() {
                outcome = ClearOutcome::Preserved;
            }
        }
    }
    if request.operation == MountOperation::Disable
        && ledger.as_ref().is_some_and(|ledger| {
            ledger
                .mounts
                .iter()
                .any(|m| m.mount_point == "/storage/emulated")
        })
    {
        let target = "/storage/emulated";
        let system = mount_identity::system_storage_view_anchor(user_id);
        if !mount_identity::topmost_live_mount(0, target).is_some_and(|live| {
            mount_identity::is_system_storage_view(target, &live, user_id, system.as_ref())
        }) {
            log::warn!(
                "daemon disable missing Android storage view user={}",
                user_id
            );
            outcome = ClearOutcome::Unverified;
        }
    }
    if outcome.is_cleared() {
        if std::fs::remove_file(state_path).is_err() && std::fs::metadata(state_path).is_ok() {
            log::warn!(
                "daemon mount state file removal failed path={} errno={}",
                state_path,
                last_errno()
            );
            outcome = ClearOutcome::Unverified;
        } else {
            let _ = mount_identity::remove(&request.package_name, request.pid);
        }
    }
    outcome
}

/// 热重载时是否保留该入口上已有的重定向根绑定。
///
/// 存储视图根（`/storage/emulated/0`、`/mnt/user/0/emulated/0` 等）的 bind 落在系统 FUSE
/// 的挂载点上：摘掉再重挂会在同一路径上换取另一个 dentry，而重载自身产生的 mount/umount
/// 事件会让 MediaProvider 失效它缓存的那个 dentry（典型的 `mountinfo` 里挂着、应用行走却
/// 落回真实存储），于是热重载后应用读到的是公共存储，沙箱里才存在的目标路径直接 ENOENT。
///
/// 判据刻意收得很窄：只在「本次仍是重定向、后端没有换成需要 scoped FUSE 根、该入口当前
/// 最上层确是本应用沙箱根、且沙箱根与本次重定向目标一致」时才保留；其余情况（改沙箱
/// 目标、改后端、非模块层、本层不在场）一律按原逻辑摘除重建。
///
/// `live_layer` 是该入口当前最上层挂载的 `(source, root)`；`None` 表示该入口上没有活动挂载。
fn should_keep_reload_redirect_root(
    target: &str,
    request: &MountRequest,
    scoped_fuse_roots: &[String],
    live_layer: Option<(&str, &str)>,
) -> bool {
    // 挂载形态发生变化时不保留旧重定向根：从默认重定向切到仅映射模式，或新增
    // path_mappings 时，旧沙箱根与新映射层不能叠放。必须完整摘除并重建，否则旧根
    // 会继续遮蔽/污染新映射层，应用可能同时看到请求路径与映射目标的残留。
    if request.is_mapping_mode_only {
        return false;
    }
    if !request.path_mappings.is_empty() {
        return false;
    }
    if request.operation != MountOperation::Reload || request.redirect_target.is_empty() {
        return false;
    }
    if scoped_fuse_roots
        .iter()
        .any(|root| paths::is_same_or_child(target, root))
    {
        return false;
    }
    let Some((source, root)) = live_layer else {
        return false;
    };
    // 来自已被重建的宿主会话的层不能保留：它仍是本模块的层（归属判定会认），但 FUSE 连接
    // 已随旧会话结束断开，保留下来应用只会一直拿到 ENOTCONN。
    if crate::fuse_host::is_stale_host_at(target) {
        return false;
    }
    if !mount_identity::is_module_redirect_mount(source, root, target, &request.package_name) {
        return false;
    }
    sandbox_root_matches_redirect_target(root, &request.redirect_target)
}

/// `root`（mountinfo 的 root 字段，`/media/<user>/...` 或 `/<user>/...` 两种等价写法）
/// 是否是 `redirect_target`（`/storage/emulated/<user>/...`）在存储树内的同一沙箱根。
///
/// 只比较 `/Android/` 之后的尾部，天然兼容两种视图写法；自定义重定向目标（尾部不是
/// `Android/...` 形态）一律返回 false，让调用方退回"摘了重建"的安全路径。
fn sandbox_root_matches_redirect_target(root: &str, redirect_target: &str) -> bool {
    let Some((_, tail)) = redirect_target.split_once("/Android/") else {
        return false;
    };
    !tail.is_empty() && root.ends_with(&format!("/Android/{tail}"))
}

/// 清理允许真实目录在 `/data/media` 下遗留的系统 FUSE 子挂载。
///
/// 这类路径是本次请求从 `/storage` 配置推导出的后端目标，不写入状态文件，
/// 因而不能交给通用的外部路径过滤。旧的 FUSE 子挂载即使仍出现在 mountinfo，
/// 访问也可能返回 ENOTCONN；先在应用私有 namespace 中摘除它，后续挂载流程
/// 才能重新绑定可用的后端目录。
fn clear_previous_allowed_real_backend_mounts(request: &MountRequest) {
    for target in allowed_real_backend_targets(request) {
        if current_mount_target_count(&target) == 0 {
            continue;
        }
        if clear_mount_target_stack(&target) {
            log::info!("daemon cleared allowed real backend target={}", target);
        }
    }
}

fn allowed_real_backend_targets(request: &MountRequest) -> Vec<String> {
    let user_id = crate::platform::user_id_from_uid(request.uid);
    let storage_root = paths::storage_user_root_for_user(user_id);
    let data_media_root = paths::data_media_user_root_for_user(user_id);
    let mut targets = Vec::new();

    for raw_path in &request.allowed_real_paths {
        let Some(resolved) =
            resolve_request_storage_path(request, raw_path, user_id, &storage_root)
        else {
            continue;
        };
        let Some(backend) = paths::storage_to_data_media_for_user(&resolved, user_id) else {
            continue;
        };
        if backend == data_media_root || targets.iter().any(|target| target == &backend) {
            continue;
        }
        targets.push(backend);
    }

    targets.sort_by(|a, b| b.len().cmp(&a.len()).then_with(|| b.cmp(a)));
    targets
}

fn clear_mount_target_stack(target: &str) -> bool {
    let mut passes = 0usize;

    loop {
        let mounted_count = current_mount_target_count(target);
        if is_mount_stack_cleared(mounted_count) {
            if passes > 1 {
                log::info!(
                    "daemon unmount stack cleared target={} passes={}",
                    target,
                    passes
                );
            }
            return true;
        }
        if passes >= MAX_UNMOUNT_PASSES_PER_TARGET {
            log::warn!(
                "daemon unmount stack exceeded target={} remaining={}",
                target,
                mounted_count
            );
            return false;
        }

        let Ok(c_target) = CString::new(target) else {
            return false;
        };
        // SAFETY: c_target 是以 NUL 结尾的合法路径且在本次调用期间保持存活；MNT_DETACH
        // 只影响当前命名空间的挂载视图，不触碰其它命名空间。
        if unsafe { umount2(c_target.as_ptr(), MNT_DETACH) } == 0 {
            passes += 1;
            // 单次成功摘除此前是静默的，只有摘掉多层的目标才留痕。热重载反复重挂时，
            // "本模块自己的层被后一次请求摘掉"只能靠这条记录才看得出来。
            log::info!(
                "daemon unmount ok target={} remaining_before={} pass={}",
                target,
                mounted_count,
                passes
            );
            continue;
        }

        let errno = last_errno();
        if errno == libc::EINVAL || errno == libc::ENOENT {
            return true;
        }

        log::warn!(
            "daemon unmount failed target={} pass={} remaining={} errno={} {}",
            target,
            passes + 1,
            mounted_count,
            errno,
            errno_text(errno)
        );
        return false;
    }
}

/// 摘除目标上的本模块挂载层，摘除前先校验归属。
///
/// 与 [`clear_mount_target_stack`] 的区别在于**摘除范围**：后者用于按配置推导出的后端
/// 目标（`/data/media` 下可能残留系统 MediaProvider 的 FUSE 子挂载，必须摘掉才能重新
/// 绑定可用后端），本函数只用于状态文件里记录的、本模块自己挂上去的目标。
///
/// 精确账本身份或已知模块 FUSE 超级块才允许摘除；系统视图保留给接入事务备份后替换。
/// 未知层返回 false，调用方必须停止注入。挂载 ID 只用于相等比较，不表示挂载时间。
fn clear_mount_target_stack_verified(target: &str, ledger: Option<&MountLedger>, uid: i32) -> bool {
    let mut passes = 0usize;
    let normalized_target = paths::normalize_syntax(target);
    // 一轮清理复用同份会话历史，避免每摘一层都重读文件。
    let known_devs = crate::mount_ledger::known_module_fuse_devs();
    let user_id = crate::platform::user_id_from_uid(uid);
    let system_view = mount_identity::system_storage_view_anchor(user_id);

    loop {
        let Ok(live) = mount_identity::try_topmost_live_mount(0, target) else {
            return false;
        };
        let Some(live) = live else {
            if passes > 1 {
                log::info!(
                    "daemon unmount stack cleared target={} passes={}",
                    target,
                    passes
                );
            }
            return true;
        };
        let recorded = |layer: &mount_identity::LiveMount| {
            ledger.is_some_and(|ledger| {
                ledger.mounts.iter().any(|mount| {
                    mount.mount_point == normalized_target
                        && mount.mount_id == layer.mount_id
                        && mount.dev == layer.dev
                })
            })
        };
        let system_layer =
            mount_identity::is_system_storage_view(target, &live, user_id, system_view.as_ref());
        if system_layer && !recorded(&live) {
            // 系统栈顶交给宿主接入事务备份后替换，清理阶段不提前破坏回滚基线。
            return true;
        }
        // 系统超级块已从历史集合排除；其上的私有目录 bind 必须逐个匹配账本身份。
        let is_owned_by_dev = !live.dev.is_empty()
            && live.fs_type.starts_with("fuse")
            && known_devs.contains(&live.dev);
        if !recorded(&live) && !is_owned_by_dev && !live.source.starts_with("srx_fuse") {
            log::warn!(
                "daemon unmount skipped foreign mount target={} mount_id={} source={} root={} fs={} dev={} ledger_devs={}",
                target,
                live.mount_id,
                live.source,
                live.root,
                live.fs_type,
                live.dev,
                ledger.map_or(0, |ledger| ledger.mounts.len())
            );
            return false;
        }
        if passes >= MAX_UNMOUNT_PASSES_HARD_LIMIT {
            log::warn!(
                "daemon unmount stack exceeded hard limit target={} mount_id={} passes={}",
                target,
                live.mount_id,
                passes
            );
            return false;
        }
        if passes == MAX_UNMOUNT_PASSES_PER_TARGET {
            // 软上限只告警、不放弃：深栈来自上一轮失败累积，此时 fail-closed 会把
            // 残留钉到应用退出。硬上限继续兜底，防止异常层让清理无限循环。
            log::warn!(
                "daemon unmount stack exceeded soft limit target={} mount_id={} passes={}",
                target,
                live.mount_id,
                passes
            );
        }

        let Ok(c_target) = CString::new(target) else {
            return false;
        };
        // SAFETY: c_target 是以 NUL 结尾的合法路径且在本次调用期间保持存活；MNT_DETACH
        // 只影响当前命名空间的挂载视图，不触碰其它命名空间。
        if unsafe { umount2(c_target.as_ptr(), MNT_DETACH) } == 0 {
            passes += 1;
            // 单次成功摘除此前是静默的，只有摘掉多层的目标才留痕。热重载反复重挂时，
            // "本模块自己的层被后一次请求摘掉"只能靠这条记录才看得出来。
            log::info!(
                "daemon unmount ok target={} mount_id={} pass={}",
                target,
                live.mount_id,
                passes
            );
            continue;
        }

        let errno = last_errno();
        if errno == libc::EINVAL || errno == libc::ENOENT {
            // 路径错误不证明已清空；并发替换或观测失败仍必须阻止后续注入。
            return mount_identity::try_topmost_live_mount(0, target)
                .is_ok_and(|live| live.is_none());
        }

        log::warn!(
            "daemon unmount failed target={} pass={} mount_id={} errno={} {}",
            target,
            passes + 1,
            live.mount_id,
            errno,
            errno_text(errno)
        );
        return false;
    }
}

fn is_mount_stack_cleared(mounted_count: usize) -> bool {
    mounted_count == 0
}

pub(crate) fn current_mount_target_count(target: &str) -> usize {
    std::fs::read_to_string("/proc/self/mountinfo").map_or(0, |content| {
        mount_target_count_from_mountinfo(&content, target, "", &[])
    })
}

fn request_overlay_targets(request: &MountRequest) -> Vec<String> {
    if request.uid < 0 {
        return Vec::new();
    }
    let user_id = crate::platform::user_id_from_uid(request.uid);
    let storage_root = paths::storage_user_root_for_user(user_id);
    let mut targets = Vec::new();

    for raw_path in request
        .allowed_real_paths
        .iter()
        .chain(request.excluded_real_paths.iter())
        .chain(request.sandboxed_paths.iter())
    {
        append_resolved_storage_alias_targets(
            &mut targets,
            request,
            raw_path,
            user_id,
            &storage_root,
        );
    }

    let (read_only_includes, _) = paths::split_exclusion_rules(&request.read_only_paths);
    for raw_path in &read_only_includes {
        append_resolved_storage_alias_targets(
            &mut targets,
            request,
            raw_path,
            user_id,
            &storage_root,
        );
    }

    for mapping in &request.path_mappings {
        append_resolved_mapping_request_targets(
            &mut targets,
            request,
            &mapping.request_path,
            user_id,
            &storage_root,
        );
    }

    module_paths::normalize_mount_targets(&targets)
}

fn append_resolved_mapping_request_targets(
    targets: &mut Vec<String>,
    request: &MountRequest,
    raw_path: &str,
    user_id: i32,
    storage_root: &str,
) {
    let resolved = paths::resolve_user_path(
        &paths::resolve_placeholders(
            &paths::normalize(raw_path),
            &request.app_data_dir,
            &request.redirect_target,
        ),
        user_id,
    );
    if resolved.is_empty()
        || paths::has_unsafe_segments(&resolved)
        || resolved == "/"
        || paths::is_application_private_root(&resolved)
    {
        return;
    }
    if paths::is_same_or_child(&resolved, storage_root) {
        targets.extend(expand_storage_alias_paths_for_user(&resolved, user_id));
    } else if paths::is_absolute(&resolved) {
        targets.push(resolved);
    }
}

fn append_resolved_storage_alias_targets(
    targets: &mut Vec<String>,
    request: &MountRequest,
    raw_path: &str,
    user_id: i32,
    storage_root: &str,
) {
    let Some(resolved) = resolve_request_storage_path(request, raw_path, user_id, storage_root)
    else {
        return;
    };
    // 上层 request_overlay_targets 统一交给 normalize_targets 过滤、排序并去重，
    // 这里无需再对每个目标做一次线性查重扫描。
    targets.extend(expand_storage_alias_paths_for_user(&resolved, user_id));
}

fn resolve_request_storage_path(
    request: &MountRequest,
    raw_path: &str,
    user_id: i32,
    storage_root: &str,
) -> Option<String> {
    let mut resolved =
        paths::resolve_placeholders(raw_path, &request.app_data_dir, &request.redirect_target);
    resolved = paths::resolve_user_path(&paths::normalize(&resolved), user_id);
    if !paths::is_absolute(&resolved) {
        resolved = paths::normalize(&paths::join(storage_root, &resolved));
    }
    if resolved.is_empty()
        || paths::has_unsafe_segments(&resolved)
        || paths::eq_ignore_case(&resolved, storage_root)
        || !paths::is_child(&resolved, storage_root)
    {
        return None;
    }
    Some(resolved)
}

fn expand_storage_alias_paths_for_user(canonical_path: &str, user_id: i32) -> Vec<String> {
    let storage_root = paths::storage_user_root_for_user(user_id);
    if !paths::is_same_or_child(canonical_path, &storage_root) {
        return vec![canonical_path.to_string()];
    }

    let suffix = &canonical_path[storage_root.len()..];
    // 这里的别名根都是按固定规则构造的互不相同的字面量，无需再逐个线性去重；
    // 最终的过滤、排序与去重统一由 normalize_targets 完成。
    paths::storage_alias_roots_for_user(user_id)
        .into_iter()
        .map(|root| format!("{}{}", root, suffix))
        .collect()
}

fn fuse_config_from_request(
    request: &MountRequest,
    mount_root: Option<String>,
    real_root_override: Option<String>,
) -> FuseRedirectConfig {
    crate::fuse_redirect::config::fuse_config_from_request(request, mount_root, real_root_override)
}

/// 预登记指纹：宿主子进程 pid、宿主 start_ticks、该 UID 的策略指纹。
type PreRegisterFingerprint = (i32, u64, u64);

/// 宿主策略预登记的幂等指纹表：uid -> [`PreRegisterFingerprint`]。
///
/// reconcile 常驻循环每轮都会对运行中的配置应用调用 [`pre_register_host_policy`]，
/// 而策略内容只随该 UID 的策略与宿主会话代际变化。稳态下逐轮全量重登记纯属浪费：每次
/// 登记都会在宿主子进程内做一次完整的 `RedirectPolicy::new`（沙盒目录准备、规则
/// 归一化）并把注册日志刷到秒级轮转。指纹任一分量变化都会自然失效重登记：宿主换代
/// （pid/start_ticks）、策略变更（policy_fingerprint）、MediaProvider 重启（由
/// reconcile 显式清空本表）。
static PRE_REGISTERED_HOST_POLICIES: LazyLock<Mutex<HashMap<u32, PreRegisterFingerprint>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// 已为哪个**应用进程实例**登记过 mount namespace 策略：uid -> (app_pid, start_ticks)。
///
/// 按 uid 的策略指纹只覆盖策略内容与宿主代际，刻意不含应用 pid；而 namespace 策略按
/// ns inode 绑定，两者生命周期不同步：应用重启后 namespace 是新 inode，旧条目对新进程
/// 无效，但按 uid 的指纹仍然命中，于是「已登记」的结论把这个变化盖住了。此后该
/// namespace 里的 root 调用方（挂载子进程、MediaProvider 的 root 线程）请求会落进
/// namespace miss + deny_all 回退，表现为整片 ENOENT。这张表专门用来发现这种不同步。
static REGISTERED_APP_NAMESPACES: LazyLock<Mutex<HashMap<u32, (i32, u64)>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// MediaProvider 进程集合变化时清空预登记指纹表。
///
/// 毒化 `-shm` 自愈需要经 MediaProvider 视图删除文件（`fuse_redirect::media_view`），
/// 而视图按「用到时临时克隆」建立，MP 重启后下一次自愈自然克隆到新一代连接，不依赖
/// 策略里缓存的任何视图状态；这里清空指纹表仍保留：MP 重启意味着宿主会话里该 uid 的
/// 策略需要按最新配置重放一遍（例如新的 caller 归因与路径规则）。
pub(crate) fn invalidate_pre_registered_host_policies() {
    if let Ok(mut registered) = PRE_REGISTERED_HOST_POLICIES.lock() {
        registered.clear();
    }
    // 宿主换代/MediaProvider 重启会丢掉会话内整张策略表，namespace 表同样为空：
    // 本地记录必须一起清空，否则下一轮会把「该实例已登记」当成事实而跳过补登。
    if let Ok(mut namespaces) = REGISTERED_APP_NAMESPACES.lock() {
        namespaces.clear();
    }
}

/// 预登记调用的结果分类：区分"本次实际登记"与"指纹命中跳过"，让调用方只对
/// 真正的登记动作记日志，避免稳态下每轮 reconcile 都刷一遍登记日志。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum PreRegisterOutcome {
    /// 本次调用实际向宿主登记了策略并收到宿主确认。
    Registered,
    /// 指纹命中：宿主会话内该 uid 已是同版本登记状态，本次未做任何 IO。
    AlreadyRegistered,
    /// 不满足预登记条件，或登记失败。
    NotApplicable,
}

/// 在执行具体挂载前把 Auto 应用策略预登记进共享宿主。
///
/// companion 与 daemon 并行处理同一应用的挂载请求；如果等 companion 进入后才登记，
/// companion 只能看到没有该 uid 的快照并回退 scoped。预登记只写策略，不创建挂载，且
/// 必须丢弃应用 namespace 专属的 real_root_override，保证宿主看到真实存储根。
/// 按当前应用进程实例补登 mount namespace 策略（仅 namespace 维度），在按 uid 的幂等
/// 判断之前调用：namespace 按 ns inode 绑定，而按 uid 的指纹不含应用 pid，应用重启后
/// 两者会脱同步。同一实例只发一次控制消息，稳态零开销。
fn register_app_namespace_ahead(request: &MountRequest) {
    let Ok(uid) = u32::try_from(request.uid) else {
        return;
    };
    let Some(start_ticks) = crate::platform::process_start_time_ticks(request.pid) else {
        // 进程尚未启动或已退出：namespace 取不到，登记由后续请求（同一 pid 出现时）完成。
        return;
    };
    let instance = (request.pid, start_ticks);
    let already_registered = REGISTERED_APP_NAMESPACES
        .lock()
        .is_ok_and(|table| table.get(&uid) == Some(&instance));
    if already_registered {
        return;
    }
    let config = fuse_config_from_request(request, None, None);
    if crate::fuse_host_control::register_app_namespace_only(
        &config,
        crate::fuse_host_control::HOST_POLICY_ACK_BUDGET_MAX_MS,
    ) {
        if let Ok(mut table) = REGISTERED_APP_NAMESPACES.lock() {
            table.insert(uid, instance);
        }
        log::info!(
            "fuse host namespace registered ahead uid={} pid={} pkg={}",
            uid,
            request.pid,
            request.package_name
        );
    }
}

pub(crate) fn pre_register_host_policy(request: &MountRequest) -> PreRegisterOutcome {
    let wants_shared_host = matches!(
        request.storage_backend_mode,
        crate::config::StorageBackendMode::Auto
    ) || request.is_monitor_only;
    if request.operation != MountOperation::Reload
        || !wants_shared_host
        || !crate::fuse_host::wait_for_host_session()
    {
        return PreRegisterOutcome::NotApplicable;
    }
    // 命名空间补登必须早于按 uid 的幂等判断：应用重启后 namespace 换代而按 uid 指纹不变，
    // 跳过路径会让新 namespace 一直缺席，root 请求只能靠上层重试兜住（自有私有目录恢复
    // 窗口的 ENOENT 就是这个形态）。这里先按当前进程实例补一次 ns-only 登记。
    register_app_namespace_ahead(request);
    // 幂等跳过以快照为准：快照自身校验了 boot 归属与宿主进程存活，指纹比对覆盖
    // 宿主换代与配置变更。跳过路径不做任何 fork、不构造策略、不发送控制消息；
    // 指纹不匹配（配置变更或宿主换代）时重登记，并在登记获宿主确认后才更新指纹，
    // 登记失败时保持旧指纹（下一轮会再次尝试），绝不把"未登记"误记为"已登记"。
    if let Some(view) = crate::fuse_host::read_host_session_view()
        && view
            .policy_fingerprints
            .contains_key(&request.uid.cast_unsigned())
    {
        let fingerprint = (
            view.child_pid,
            view.child_start_time_ticks,
            request.policy_fingerprint,
        );
        if view.policy_fingerprints.get(&request.uid.cast_unsigned())
            == Some(&request.policy_fingerprint)
            && let Ok(registered) = PRE_REGISTERED_HOST_POLICIES.lock()
            && registered.get(&request.uid.cast_unsigned()) == Some(&fingerprint)
        {
            log::debug!(
                "fuse host preregister skip uid={} req_fp={:016x}",
                request.uid,
                request.policy_fingerprint
            );
            return PreRegisterOutcome::AlreadyRegistered;
        }
        log::info!(
            "fuse host preregister refresh uid={} req_fp={:016x} view_fp={:016x}",
            request.uid,
            request.policy_fingerprint,
            view.policy_fingerprints
                .get(&request.uid.cast_unsigned())
                .copied()
                .unwrap_or(0)
        );
        let config = fuse_config_from_request(request, None, None);
        if crate::fuse_host::register_app_policy(
            &config,
            request.policy_fingerprint,
            crate::fuse_host_control::HOST_POLICY_ACK_BUDGET_MAX_MS,
        ) {
            if let Ok(mut registered) = PRE_REGISTERED_HOST_POLICIES.lock() {
                registered.insert(request.uid.cast_unsigned(), fingerprint);
            }
            return PreRegisterOutcome::Registered;
        }
        return PreRegisterOutcome::NotApplicable;
    }
    let config = fuse_config_from_request(request, None, None);
    if crate::fuse_host::register_app_policy(
        &config,
        request.policy_fingerprint,
        crate::fuse_host_control::HOST_POLICY_ACK_BUDGET_MAX_MS,
    ) {
        PreRegisterOutcome::Registered
    } else {
        PreRegisterOutcome::NotApplicable
    }
}

fn write_mount_state(
    request: &MountRequest,
    plan: &MountForkPlan,
    targets: &[String],
    fuse_children: &[FuseMountState],
) -> bool {
    crate::fuse_session::write_mount_state(
        request.pid,
        request.uid,
        &request.package_name,
        request.config_version,
        request.policy_fingerprint,
        plan.state_path.as_str(),
        plan.temp_state_path.as_str(),
        targets,
        fuse_children,
    )
}

fn state_file_path(request: &MountRequest) -> String {
    format!(
        "{}/{}_{}.state",
        module_paths::MOUNT_STATE_DIR,
        module_paths::sanitize_name(&request.package_name),
        request.pid
    )
}

/// 登记本次挂载的账本。
///
/// 登记纪律（何时写、何时清空、读不到归属时怎么办、失败如何留痕）由
/// [`crate::mount_ledger::record_mount_identity`] 统一实现，两条挂载路径共用；这里只负责把
/// daemon 侧的目标集合拼齐——除了规划出的挂载目标，还要带上每个 scoped FUSE 会话自己的
/// 挂载点，否则这些会话在恢复流程里没有归属判据。
fn record_mount_identity(
    request: &MountRequest,
    targets: &[String],
    fuse_children: &[FuseMountState],
) {
    let mut all_targets = targets.to_vec();
    all_targets.extend(fuse_children.iter().map(|state| state.target.clone()));
    crate::mount_ledger::record_mount_identity(
        "daemon",
        &request.package_name,
        request.pid,
        &all_targets,
    );
}

fn read_mount_targets(path: &str) -> Vec<String> {
    let Ok(content) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    content
        .lines()
        .filter_map(|line| line.strip_prefix("target="))
        .filter(|target| module_paths::is_safe_mount_target(target))
        .map(ToString::to_string)
        .collect()
}

fn mount_target_count_from_mountinfo(
    content: &str,
    target: &str,
    storage_root: &str,
    alias_roots: &[String],
) -> usize {
    let canonical_target = canonical_health_target(target, storage_root, alias_roots);
    content
        .lines()
        .filter_map(mountinfo::parse_entry)
        .filter(|entry| {
            canonical_health_target(
                &mountinfo::unescape_field(entry.target),
                storage_root,
                alias_roots,
            ) == canonical_target
        })
        .count()
}

#[derive(Clone, Copy)]
pub(crate) struct FuseChildIdentity {
    pub(crate) pid: i32,
    pub(crate) start_time_ticks: Option<u64>,
}

pub(crate) fn read_fuse_children(path: &str) -> Vec<FuseChildIdentity> {
    std::fs::read_to_string(path)
        .unwrap_or_default()
        .lines()
        .filter_map(|line| {
            let value = line.strip_prefix("fuse_child=")?;
            let (pid, start_time_ticks) = match value.split_once(':') {
                Some((pid, start)) => (pid.parse().ok()?, start.parse().ok()),
                None => (value.parse().ok()?, None),
            };
            (pid > 0).then_some(FuseChildIdentity {
                pid,
                start_time_ticks,
            })
        })
        .collect()
}

/// 读取状态文件里记录的共享宿主会话身份。
///
/// 与 `fuse_child=` 分开存放：那一行的语义是"可以终止这个进程"，而宿主会话跨应用共享，
/// 只能判活、不能终止。
pub(crate) fn read_fuse_host_session(path: &str) -> Option<FuseChildIdentity> {
    std::fs::read_to_string(path)
        .ok()?
        .lines()
        .find_map(|line| {
            let value = line.strip_prefix("fuse_host=")?;
            let (pid, start) = value.split_once(':')?;
            let pid: i32 = pid.parse().ok()?;
            (pid > 0).then(|| FuseChildIdentity {
                pid,
                start_time_ticks: start.parse().ok(),
            })
        })
}

pub(crate) fn terminate_recorded_fuse_child(child: &FuseChildIdentity) -> bool {
    let Some(start_time_ticks) = child.start_time_ticks else {
        log::warn!(
            "daemon skip legacy fuse child signal without identity pid={}",
            child.pid
        );
        return false;
    };
    if !crate::platform::is_process_instance_alive(child.pid, start_time_ticks) {
        return true;
    }
    crate::fuse_terminate::terminate_fuse_process(child.pid, Some(start_time_ticks));
    if crate::platform::is_process_instance_alive(child.pid, start_time_ticks) {
        // 服务进程卡在不可中断的 FUSE 请求里时 SIGKILL 也无法回收，清理会因此不完整；
        // 记下残留进程的状态，便于区分真实残留与一次性清理竞态。
        let summary = read_proc_status_summary(&format!("/proc/{}/status", child.pid))
            .unwrap_or_else(|| "state=?".to_string());
        log::warn!(
            "daemon fuse child not terminated pid={} {}",
            child.pid,
            summary
        );
        return false;
    }
    true
}

pub(crate) fn log_errno(message: &str) {
    let errno = last_errno();
    log::warn!("{} errno={} {}", message, errno, errno_text(errno));
}
