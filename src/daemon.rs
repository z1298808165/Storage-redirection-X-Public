use crate::config::{SettingsHub, watcher};

#[path = "daemon/media_hook_heal.rs"]
mod media_hook_heal;
use crate::daemon_monitor::RegularAppMonitor;
use crate::daemon_mount::{
    MountOperation, MountRequest, cleanup_all_mount_states, execute_mount_request,
    has_healthy_mount_state, has_mount_state, invalidate_pre_registered_host_policies,
    prune_stale_mount_states,
};
use crate::logging::Logger;
use crate::platform;
use crate::platform::proc_identity::read_proc_identity;
use crate::redirect_policy as policy;
use crate::runtime_control;
use std::collections::{HashMap, HashSet};
use std::fs::{self as std_fs, File, OpenOptions};
use std::io;
use std::os::fd::AsRawFd;
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

/// 周期兜底 reconcile 的间隔。应用启动由 companion 主动挂载 + register-policy 定点
/// 登记，配置变更由 inotify 监听，开机由全量预登记兜底——这些都不依赖周期轮询。
/// 周期轮询只剩「补挂 companion 未处理的进程 / 宿主重建后重新接入 / 清理退出残留」
/// 等补偿职责。
///
/// 这类补偿**没有可订阅的事件源**（外部 umount 不会通知任何人），因此不能做成纯事件
/// 驱动；但它的触发条件本身极罕见（根因 MS_BIND 传播已用 MS_PRIVATE 根治），为它持续
/// 付出高频扫描不划算。现在取 5 分钟：补偿类场景最坏多等一个周期，事件驱动主路径的即时性
/// 完全不受影响（那部分走的仍是 inotify / pidfd / control eventfd）。
const PERIODIC_RECONCILE_INTERVAL_MS: i64 = 300_000;
/// 状态文件清理只防「已死进程的记录无限累积」，不参与挂载正确性；
/// 独立节流，不随周期 reconcile 一起触发。它每次要扫状态目录并对每条记录查一次
/// `/proc/<pid>/stat`，而清理对象本身不参与任何正确性判定，因此取 5 分钟。
const PRUNE_INTERVAL_MS: i64 = 300_000;
/// 配置指纹兜底复查间隔：只在事件通道不可用时启用。
///
/// 稳态由 inotify 驱动，不做周期扫描；故障降级时每秒先做廉价目录/root-file stat，
/// 只有发现变化才执行完整目录枚举。该降级仅覆盖 SELinux 拒绝 watch、fd 失效等情况。
const CONFIG_FINGERPRINT_FALLBACK_INTERVAL_MS: i64 = 1_000;
/// 文件监视线程的空闲等待上限。
///
/// 该线程的两个输入（被监视树的 inotify、配置重建请求 eventfd）都是事件源；运行开关
/// 由主循环的模块目录 watch 负责，检测到停用后 daemon 直接返回、本线程随进程结束。
/// 因此这里只作为「事件源整体失效」时的兜底节拍，取 5 分钟。
const FILE_MONITOR_IDLE_WAIT_MS: u64 = 300_000;
/// 主循环空闲等待上限（运行开关目录已监听时）。
///
/// 此时「开关被改写」是一个事件，主循环只需要睡到下一次周期工作（周期 reconcile 5 分钟
/// 或指纹兜底 10 分钟）的截止点；上限留 10 分钟兜住时钟异常。
const IDLE_WAIT_WITH_SWITCH_WATCH_MS: i64 = 600_000;
/// 主循环空闲等待上限（运行开关没有事件源时）：必须保留固定节拍探询开关文件。
const IDLE_WAIT_WITHOUT_SWITCH_WATCH_MS: i64 = 30_000;
/// 降级路径单轮最多连续排空的次数，避免挤占同一循环内的 reconcile。
const FALLBACK_DRAIN_ROUNDS: usize = 4;
/// 全量 reconcile 的单轮预算。超过后把剩余计划留给下一轮，给配置/控制事件让路。
/// 每轮只执行一个计划是刻意为之：挂载执行同步阻塞主循环（实测单个 40ms~3.5s），
/// 一轮内连做多个会把 companion 的控制请求挤出关键窗口——应用挂载确认后 FUSE
/// 后端尚未就绪，写入真实/映射目标直接 ENOENT/EROFS（真机 A/B 实测：单轮 3 个
/// 挂载共 3.3 秒的场景 4/9/12/15 复现失败，单轮 1 个则全绿）。
const RECONCILE_BATCH_MAX_PLANS: usize = 1;
/// 续跑等待上限。批次未完成时主循环仍要尽快续跑，但 0 毫秒的 poll 等于全速自旋：
/// 未配置应用的计划既不 applied 也不 current，一批 27 个计划要在 poll(0) 下以
/// 每轮一次 /proc 全量扫描的速度无限排空，烧 CPU 且反复触碰挂载决策。配置、宿主
/// 与控制事件本身会立即唤醒 poll；200ms 只兜"排空剩余计划"。配合周期完成判定
/// （轮转绕回周期起点即收口），每次触发的续跑轮数有上界，排空后主循环归位休眠。
const RECONCILE_CONTINUE_WAIT_MS: libc::c_int = 200;
const INITIAL_RECONCILE_ROUNDS: usize = 3;
const PREWARM_RECONCILE_ROUNDS: usize = 1;
const PREWARM_MAX_REQUESTS: usize = 16;
const ANDROID_APP_UID_START: i32 = 10000;
const UNINTERRUPTIBLE_SKIP_LOG_STEP: u64 = 32;
/// 周期 reconcile 摘要在计数没有变化时的记录间隔（每轮 30 秒，约 50 分钟）。
const RECONCILE_SUMMARY_LOG_HEARTBEAT: u64 = 100;

static UNINTERRUPTIBLE_SKIP_LOG_COUNT: AtomicU64 = AtomicU64::new(0);

/// 最近一次可靠观察到的 MediaProvider 进程代际（排序后的 pid + 启动时钟）。
///
/// 空进程集合只表示当前不可观测，不能覆盖最后一个非空代际；否则 MP 从
/// “旧进程 → 短暂消失 → 新进程”恢复时会被误当成首次出现，旧恢复 bind 永不刷新。
static LAST_MEDIA_PROVIDER_GENERATION: Mutex<Option<Vec<(i32, u64)>>> = Mutex::new(None);

/// 当前是否处于“已观察到 MediaProvider 缺席”的连续区间，用于避免每轮重复失效宿主策略。
static MEDIA_PROVIDER_ABSENT: AtomicBool = AtomicBool::new(false);

/// 开机全量预登记是否已在 MediaProvider 就绪后补登记过一次。
///
/// 开机全量预登记发生在 daemon 启动早期，此时 MediaProvider 尚未重建应用私有目录、
/// SELinux 标签也未就位，沙箱目录 mkdir 会失败，冷启动应用只能回退 scoped。等
/// MediaProvider 进程出现后补登记一次（幂等，已成功者跳过），覆盖首次失败的应用。
static PRE_REGISTER_ALL_AFTER_MEDIA_READY: AtomicBool = AtomicBool::new(false);

/// 开机全量预登记因 CE 密钥未就绪而挂起，待就绪后补跑。
static BOOT_PRE_REGISTER_PENDING: AtomicBool = AtomicBool::new(false);

/// 探测 /data/media 的用户 CE 密钥是否已就绪。
///
/// 开机全量预登记发生在 daemon 启动（post-fs-data/service 阶段），此时 /data/media
/// 的用户 CE 密钥尚未安装，任何 mkdir/lookup 都返回 errno=126（Required key not
/// available），整批预登记必然失败——真机实测是每次开机的确定性竞态。用一次 mkdir
/// 探测代替几十次注定失败的登记：路径可达（返回成功或 EEXIST）即就绪，其余错误
/// （ENOKEY/ENOENT 等）一律视为未就绪，交由挂起补跑与 media_ready 触发兜住。
pub(crate) fn media_ce_storage_ready() -> bool {
    const PROBE_DIR: &std::ffi::CStr = c"/data/media/0/Android/data";
    // SAFETY: libc::mkdir/rmdir 只接收 NUL 结尾的合法路径常量，不借用调用方数据。
    let rc = unsafe { libc::mkdir(PROBE_DIR.as_ptr(), 0o770) };
    if rc == 0 {
        // 目录本不该缺失：清掉探针，仍视为就绪（密钥已可用才会创建成功）。
        // SAFETY: 仅传入 NUL 结尾的常量路径指针，不借用调用方数据。
        unsafe { libc::rmdir(PROBE_DIR.as_ptr()) };
        return true;
    }
    crate::platform::errno::last() == libc::EEXIST
}

/// 预登记失败重试条目。
struct PendingPolicyRetry {
    package_name: String,
    uid: i32,
    attempts: u32,
}

/// 预登记失败重试队列。
///
/// 开机全量预登记可能在 FBE 密钥未就绪的竞态窗口整批失败：沙箱目录 mkdir 返回
/// errno=126（Required key not available），宿主整批拒绝策略（fuse host policy
/// rejected + ack rejected），且此后没有任何重试——所有应用落入宿主 fail-closed
/// deny_all，用户可见症状是所有应用视角 /storage/emulated/0 为空（真机 2026-10-13
/// 事故）。media_ready 补登记只有一次机会，若那一刻密钥仍未就绪同样失效。失败
/// 条目进入本队列，由周期 reconcile 逐轮限量重试；上限内成功或超限后移除。
static PENDING_POLICY_RETRIES: Mutex<Vec<PendingPolicyRetry>> = Mutex::new(Vec::new());

/// 单个应用的最大重试次数。30 秒周期下约覆盖 15 分钟的开机恢复窗口。
const POLICY_RETRY_MAX_ATTEMPTS: u32 = 30;
/// 每个 reconcile 周期最多重试的条目数：登记要 fork 子进程探测 media 视图并等待
/// 宿主 ack（最坏秒级），限量保证重试不挤占同一循环内挂载计划的关键窗口（计划
/// 本身单轮也只执行 1 个）。
const POLICY_RETRY_PER_CYCLE: usize = 2;

/// 把预登记失败的应用加入重试队列（按 uid 去重）。
fn enqueue_policy_retry(package_name: &str, uid: i32) {
    if uid < ANDROID_APP_UID_START {
        return;
    }
    let mut queue = PENDING_POLICY_RETRIES
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if queue.iter().any(|entry| entry.uid == uid) {
        return;
    }
    queue.push(PendingPolicyRetry {
        package_name: package_name.to_string(),
        uid,
        attempts: 0,
    });
}

/// 在 reconcile 周期内限量重试预登记失败的应用。
///
/// 复用与开机全量预登记完全相同的 build_request + pre_register_host_policy 路径；
/// 幂等由指纹表保证，成功（含已登记）即出队，持续失败计满上限后放弃并告警。
fn drain_pending_policy_retries(config_version: u64) {
    let snapshot = SettingsHub::instance().get_daemon_reconcile_config_snapshot();
    let mut retried = 0usize;
    let mut queue = PENDING_POLICY_RETRIES
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let mut index = 0usize;
    while index < queue.len() && retried < POLICY_RETRY_PER_CYCLE {
        let (package_name, uid, attempts) = {
            let entry = &mut queue[index];
            entry.attempts += 1;
            (entry.package_name.clone(), entry.uid, entry.attempts)
        };
        let proc = AppProcess {
            pid: 0,
            uid,
            package_name,
            is_uninterruptible: false,
        };
        let request = build_request(&proc, config_version, &snapshot);
        if request.operation != MountOperation::Reload {
            // 配置已不再产生 Reload 请求（应用被移除或关闭重定向）：无需重试，出队。
            queue.remove(index);
            continue;
        }
        retried += 1;
        match crate::daemon_mount::pre_register_host_policy(&request) {
            crate::daemon_mount::PreRegisterOutcome::Registered
            | crate::daemon_mount::PreRegisterOutcome::AlreadyRegistered => {
                log::info!(
                    "policy retry registered uid={} pkg={} attempts={}",
                    uid,
                    request.package_name,
                    attempts
                );
                queue.remove(index);
            }
            crate::daemon_mount::PreRegisterOutcome::NotApplicable => {
                if attempts >= POLICY_RETRY_MAX_ATTEMPTS {
                    log::warn!(
                        "policy retry exhausted uid={} pkg={} attempts={}",
                        uid,
                        request.package_name,
                        attempts
                    );
                    queue.remove(index);
                } else {
                    index += 1;
                }
            }
        }
    }
}

/// 周期 reconcile 摘要的记录状态。
///
/// 每轮都按 info 记录摘要会让调试日志以秒级速度增长，把真正需要排查的挂载事件
/// 挤出 tail 窗口。这里只在摘要计数变化时记录，长期不变时按心跳间隔补充一次。
struct ReconcileSummaryLogState {
    signature: String,
    count: u64,
}

static RECONCILE_SUMMARY_LOG_STATE: Mutex<ReconcileSummaryLogState> =
    Mutex::new(ReconcileSummaryLogState {
        signature: String::new(),
        count: 0,
    });

fn should_log_reconcile_summary(
    mode: ReconcileMode,
    config_version: u64,
    planned: usize,
    applied: usize,
    disabled: usize,
    skipped: usize,
    deferred: usize,
) -> bool {
    let signature = format!(
        "{:?}:{:x}:{}:{}:{}:{}:{}",
        mode, config_version, planned, applied, disabled, skipped, deferred
    );
    let mut state = RECONCILE_SUMMARY_LOG_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    if state.signature != signature {
        state.signature = signature;
        return true;
    }
    state.count = state.count.saturating_add(1);
    state.count.is_multiple_of(RECONCILE_SUMMARY_LOG_HEARTBEAT)
}

/// daemon 主循环与文件监视线程之间的配置同步状态。
///
/// 重建请求是异步排队的：主循环登记待处理清单后经 eventfd 唤醒监视线程即返回，
/// 不等待监视线程回执（早期的进度条件变量与同步等待方已随之移除）。
struct FileMonitorSync {
    /// 待处理的包级增量刷新请求。
    ///
    /// 监视树构成只取决于配置（每应用的监视根清单），与挂载状态无关；配置变化
    /// 时只需对变化的包做增量重建，其余包的 watch 原地保留。`None` 表示仅唤醒
    /// 线程（排空事件 + 缺失根重试），不需要触碰监视树。
    pending_packages: Mutex<Option<Vec<String>>>,
    /// eventfd 是监视线程的事件源，避免为重建请求周期性超时唤醒。
    request_event_fd: i32,
}

impl Drop for FileMonitorSync {
    fn drop(&mut self) {
        if self.request_event_fd >= 0 {
            // SAFETY: eventfd 由该同步对象创建并独占持有，Drop 后不再有等待线程使用它。
            unsafe { libc::close(self.request_event_fd) };
        }
    }
}

impl FileMonitorSync {
    /// 登记重建请求后唤醒监视线程。
    fn notify_request(&self) {
        if self.request_event_fd >= 0 {
            let value = 1u64.to_ne_bytes();
            // SAFETY: eventfd 接受固定 8 字节计数值；fd 由 FileMonitorSync 持有至 daemon 结束。
            unsafe {
                libc::write(
                    self.request_event_fd,
                    value.as_ptr().cast::<libc::c_void>(),
                    value.len(),
                );
            }
        }
    }

    /// 登记待处理的包级增量刷新清单；`None`/空清单表示仅唤醒线程。
    fn store_pending_packages(&self, packages: Option<Vec<String>>) {
        if let Ok(mut slot) = self.pending_packages.lock() {
            match (slot.as_mut(), packages) {
                (Some(existing), Some(mut incoming)) => existing.append(&mut incoming),
                (_, incoming) => *slot = incoming,
            }
        }
    }

    /// 取走待处理的包级增量刷新清单。
    fn take_pending_packages(&self) -> Option<Vec<String>> {
        self.pending_packages
            .lock()
            .ok()
            .and_then(|mut slot| slot.take())
            .filter(|packages| !packages.is_empty())
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ReconcileMode {
    Prewarm,
    Full,
    MissingOnly,
    /// 显式请求触发的强制重挂。
    ///
    /// 与 `Full` 的区别是**不做幂等跳过**：诊断与测试流要的就是「立刻按当前配置重挂一遍」，
    /// 若这里也跳过，显式请求会静默变成空操作。
    Forced,
}

#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
struct ReconcilePlanIdentity {
    package_name: String,
    pid: i32,
    uid: i32,
    start_time_ticks: Option<u64>,
}

/// 计划批次签名：任何影响计划构造结果的输入变化都应使缓存失效。
#[derive(Clone, PartialEq, Eq)]
struct PlanBatchSignature {
    mode_tag: u8,
    config_version: u64,
    full_change: bool,
    changed_packages: Option<Vec<String>>,
    config_fingerprint: u64,
}

struct CachedPlanBatch {
    plans: Vec<ReconcilePlan>,
    signature: PlanBatchSignature,
}

fn plan_batch_mode_tag(mode: &ReconcileMode) -> u8 {
    match mode {
        ReconcileMode::Prewarm => 0,
        ReconcileMode::Full => 1,
        ReconcileMode::MissingOnly => 2,
        ReconcileMode::Forced => 3,
    }
}

#[derive(Default)]
struct ReconcileCursor {
    last_attempted: Option<ReconcilePlanIdentity>,
    /// 本触发周期首个尝试的计划身份。
    ///
    /// 仅供诊断与旧收口判据兜底保留；真正的收口判定已改由下面的
    /// `cycle_attempted`（回到已尝试过的计划即排空）承担。
    cycle_head: Option<ReconcilePlanIdentity>,
    /// 本周期内已被尝试执行的计划身份集合。
    ///
    /// 轮转回到已尝试过的计划，说明本轮触发要处理的计划都已尝试过一次，周期应当收口。
    /// 判定点还要求本轮没有任何计划被批次限流延后（`deferred == 0`）——被延后的计划
    /// 从未尝试过，绕回命中时它们仍待处理，此时收口等于把工作推给下一个触发周期。
    /// 只比对「周期头位置」的旧判据（`next_index <= head_index`）在周期头不在计划数组
    /// 末尾时永远不成立：绕回后执行周期头得到 `head+1`，恒大于 `head_index`，周期永不
    /// 收口，`pending_full_reconcile` 恒为真，主循环退化为 200ms 永续续跑。真机实测
    /// 表现为全部已挂载应用每 2~3 秒被卸载重建一次（20 秒 64 次重挂、45 分钟零次
    /// `cycle drained`）。改为「回到已尝试集合即收口」后判定与轮转位置无关。
    cycle_attempted: HashSet<ReconcilePlanIdentity>,
    /// 本周期内已被监督判定拒绝注入的计划。
    ///
    /// 监督拒绝（skip_superseded / refuse_poisoned 等）是账本状态型结论，
    /// 200ms 续跑窗口内不会翻盘；若不登记，被拒计划会一直以「非 current」
    /// 身份占用批次 slot，并把其余非 current 计划挤成 deferred，周期绕回
    /// 判定（next_index <= head_index）在非 current 计划不跨数组末尾时
    /// 永远无法成立——主循环退化为永续 200ms 全量扫 /proc（真机实测：静息
    /// 24% 单核、活动期 91%，RSS 冲至 216MB）。拒绝集合随周期收口清空，
    /// 下一次真实触发（配置/宿主/控制事件/30s 周期兜底）再给这些计划一次
    /// 尝试机会，与「被拒绝的计划等下一次真实触发再进队」的设计注释一致。
    cycle_refused: HashSet<ReconcilePlanIdentity>,
    /// 续跑轮复用的计划批次。
    ///
    /// 批次上限为 1 的周期要经历多轮 200ms 续跑；若续跑每轮都全量扫 /proc
    /// 并重建全部计划，一个 N 计划的周期就是 N 次全量枚举（真机实测：
    /// 每 30s 周期 10~15 轮 × 全量扫描，rchar ~39MB/burst，scudo 滞留
    /// 112MB，RSS 162MB）。缓存随周期收口清空；签名不匹配（模式/配置/
    /// 触发范围变化）或宿主换代时重建。
    cached_batch: Option<CachedPlanBatch>,
}

impl ReconcileCursor {
    fn next_start_index(&self, identities: &[ReconcilePlanIdentity]) -> usize {
        if identities.is_empty() {
            return 0;
        }
        self.last_attempted.as_ref().map_or(0, |last| {
            identities
                .iter()
                .position(|identity| identity == last)
                .map_or_else(
                    || {
                        identities
                            .iter()
                            .position(|identity| identity > last)
                            .unwrap_or(0)
                    },
                    |index| (index + 1) % identities.len(),
                )
        })
    }

    /// `identity` 在有序计划列表中的位置；进程死亡后按插入点回退，与
    /// `next_start_index` 的 fallback 语义保持一致，保证绕回判定不因计划
    /// 消失而错位。
    fn position_of(
        &self,
        identities: &[ReconcilePlanIdentity],
        identity: &ReconcilePlanIdentity,
    ) -> usize {
        identities
            .iter()
            .position(|candidate| candidate == identity)
            .unwrap_or_else(|| {
                identities
                    .iter()
                    .position(|candidate| candidate > identity)
                    .unwrap_or(0)
            })
    }

    fn advance(&mut self, plan: &ReconcilePlan) {
        let identity = plan.identity();
        if self.cycle_head.is_none() {
            self.cycle_head = Some(identity.clone());
        }
        self.cycle_attempted.insert(identity.clone());
        self.last_attempted = Some(identity);
    }

    /// 本周期是否已尝试过该计划。
    fn attempted_in_cycle(&self, plan: &ReconcilePlan) -> bool {
        self.cycle_attempted.contains(&plan.identity())
    }

    /// 结束本周期：清空周期头、已尝试集合与拒绝集合。
    fn close_cycle(&mut self) {
        self.cycle_head = None;
        self.cycle_attempted.clear();
        self.cycle_refused.clear();
    }
}

struct DaemonInstanceLock {
    _file: File,
}

impl DaemonInstanceLock {
    fn acquire() -> io::Result<Option<Self>> {
        let lock_path =
            std::path::Path::new(crate::platform::module_paths::DAEMON_INSTANCE_LOCK_FILE);
        if let Some(parent) = lock_path.parent() {
            std_fs::create_dir_all(parent)?;
        }
        // O_CLOEXEC：宿主会话、看门狗、media hook 等子进程都是 fork+exec 出来的，
        // 不设这个标志时它们会继承锁 fd——daemon 死后锁仍被这些进程持有，
        // 新 daemon 会以 already_running 静默退出（真机实测过一次）。
        let file = OpenOptions::new()
            .create(true)
            .read(true)
            .write(true)
            .truncate(false)
            .custom_flags(libc::O_CLOEXEC)
            .open(crate::platform::module_paths::DAEMON_INSTANCE_LOCK_FILE)?;
        // SAFETY: as_raw_fd() 来源于 file 持有的有效文件描述符；非阻塞独占锁的持有
        // 时间与 DaemonInstanceLock 生命周期一致。
        let result = unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) };
        if result == 0 {
            return Ok(Some(Self { _file: file }));
        }
        let error = io::Error::last_os_error();
        if matches!(error.raw_os_error(), Some(errno) if errno == libc::EAGAIN || errno == libc::EWOULDBLOCK)
        {
            return Ok(None);
        }
        Err(error)
    }
}

/// daemon 自写 pid 文件：保证 watchdog 拉起的新实例也持有准确 pid，避免
/// srxctl 按 service.sh 遗留 pid 停止时误杀或漏杀。
/// 写失败只告警：srxctl 仍可通过 pidof 查找 daemon。
fn write_daemon_pid_file() {
    let path = std::path::Path::new(crate::platform::module_paths::DAEMON_PID_FILE);
    if let Some(parent) = path.parent() {
        let _ = std_fs::create_dir_all(parent);
    }
    match std::fs::OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .open(path)
    {
        Ok(mut file) => {
            use std::io::Write as _;
            let _ = std::io::Write::write_fmt(&mut file, format_args!("{}\n", std::process::id()));
            let _ = file.flush();
            drop(file);
            let _ =
                std_fs::set_permissions(path, std::os::unix::fs::PermissionsExt::from_mode(0o600));
        }
        Err(error) => log::warn!("daemon pid file write failed error={}", error),
    }
}

/// 清掉旧版本遗留的 per-app scoped FUSE 会话，返回清理数量。
///
/// scoped 会话已退役：当前版本不会再 fork `srx_fuse`（唯一 FUSE 载体是共享宿主
/// `srx_fuse_host`，它不跟随应用生命周期）。但旧版本在真机上留下过上千个常驻会话
/// （issue #4：把 pid 号与线程数顶满后 framework 反复重启），升级设备若不走完整重启，
/// 这些进程仍会留在各自的旧应用命名空间里，且不受任何账本约束——它们是那个命名空间的
/// 自持引用，永远不会自己退出。因此这里做**一次性**迁移清理。
///
/// 判据只有一条：`comm=srx_fuse`。共享宿主是 `srx_fuse_host`、看门狗是 `srx_watchdog`，
/// 都不会被误伤。
fn retire_legacy_scoped_sessions() -> usize {
    const LEGACY_SCOPED_COMM: &str = "srx_fuse";
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return 0;
    };
    let mut retired = 0usize;
    for entry in entries.flatten() {
        let Some(pid) = i32::from_ascii_bytes(entry.file_name().as_encoded_bytes()).ok() else {
            continue;
        };
        if pid <= 1 {
            continue;
        }
        let Ok(comm) = std::fs::read_to_string(format!("/proc/{pid}/comm")) else {
            continue;
        };
        if comm.trim() != LEGACY_SCOPED_COMM {
            continue;
        }
        // SAFETY: pid 来自 /proc 且进程名与已退役的模块会话名精确匹配；SIGKILL 只作用于
        // 这个确认属于旧版本模块的进程。
        if unsafe { libc::kill(pid, libc::SIGKILL) } == 0 {
            retired += 1;
            log::warn!(
                "daemon retired legacy scoped fuse session pid={} reason=scoped_backend_removed",
                pid
            );
        }
    }
    if retired > 0 {
        log::warn!("daemon legacy scoped fuse sessions retired total={retired}");
    }
    // SIGKILL 对 D 态进程可能延迟生效：短暂等待后复查，仍存活说明清理被内核阻塞。
    // 留痕而不是静默返回，下一次 daemon 启动会再次尝试。
    std::thread::sleep(std::time::Duration::from_millis(100));
    let survivors = std::fs::read_dir("/proc").map_or(0, |entries| {
        entries
            .flatten()
            .filter(|entry| {
                i32::from_ascii_bytes(entry.file_name().as_encoded_bytes()).is_ok_and(|pid| {
                    pid > 1
                        && std::fs::read_to_string(format!("/proc/{pid}/comm"))
                            .is_ok_and(|comm| comm.trim() == LEGACY_SCOPED_COMM)
                })
            })
            .count()
    });
    if survivors > 0 {
        log::warn!("daemon legacy scoped fuse sessions survived retire count={survivors}");
    }
    retired
}

/// 安装 daemon 主进程的 panic 钩子。
///
/// release 构建 `panic = "abort"`，`catch_unwind` 无法截获 panic，service.sh 又把
/// stderr 丢到 `/dev/null`，主进程 panic 不会留下任何记录（宿主子进程有
/// `install_host_panic_hook`，主进程没有）。钩子在 abort 之前把 panic 位置写到独立
/// 文件，便于崩溃后定位根因；写到独立文件而非 running.log，是因为 running.log 由
/// collector 进程按 socket 事件维护，直接写会与其文件偏移竞争。
fn install_daemon_panic_hook() {
    std::panic::set_hook(Box::new(|info| {
        let location = info.location().map_or_else(
            || "unknown".to_string(),
            |loc| format!("{}:{}", loc.file(), loc.line()),
        );
        let message = info.payload_as_str().unwrap_or("non-string panic payload");
        if let Ok(mut file) = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(crate::platform::module_paths::DAEMON_PANIC_LOG)
        {
            let _ = std::io::Write::write_fmt(
                &mut file,
                format_args!("daemon panic at {}: {}\n", location, message),
            );
        }
    }));
}

pub fn main_entry() -> i32 {
    // daemon 可能由 zygisk companion fork+exec 而来，而 companion 为了回收自己的
    // 子进程设置了 SIGCHLD=SIG_IGN（内核自动回收）。这个设置会被继承，导致 daemon
    // 自己 waitpid 子进程时返回 ECHILD（真机日志：`waitpid failed ... No child processes`），
    // 宿主进程的退出状态就收不到了。入口处显式恢复默认语义。
    // SAFETY: 只改本进程的信号处置，不接触调用方内存。
    unsafe { libc::signal(libc::SIGCHLD, libc::SIG_DFL) };
    // 整个 daemon 生命周期只做一次分配器策略设置：常驻进程优先低 RSS，
    // 空闲页当轮归还。宿主会话稍后从这里 fork，继承同一策略。
    crate::platform::allocator::prefer_immediate_release();
    Logger::init(Some("srx_daemon"));
    install_daemon_panic_hook();
    let _instance_lock = match DaemonInstanceLock::acquire() {
        Ok(Some(lock)) => lock,
        Ok(None) => {
            log::info!("daemon exit reason=already_running");
            return 0;
        }
        Err(error) => {
            log::error!("daemon instance lock acquire failed error={}", error);
            return 1;
        }
    };
    if let Err(error) = crate::log_daemon::start() {
        log::error!("private log writer start failed error={}", error);
        return 1;
    }
    // 尽早孵化自守护看门狗（pidfd 事件驱动）：之后任何路径的退出/崩溃都能被
    // 立即感知并按退避拉起，取代 service.sh 的 20 秒 pidof 轮询看门狗。
    crate::daemon_watchdog::spawn_self_watchdog();
    // 崩溃环形副本改为进程内读取 crash 缓冲，取代 service.d 常驻的 `logcat`
    // 子进程（真机实测那个进程常驻 4.1MB RSS）。接管成功会留下标记，
    // 让 `start_app_error_ring_collector` 跳过启动外部采集器。
    crate::app_error_ring::start();
    write_daemon_pid_file();
    log::info!("daemon start");

    // legacy scoped 会话清理不依赖运行开关：即使模块停用，历史泄漏的 srx_fuse 仍会占用 pid 与线程预算，启动阶段能清就清。
    let legacy_scoped_retired = retire_legacy_scoped_sessions();

    if !runtime_control::is_module_runtime_enabled() {
        cleanup_all_mount_states();
        log::info!("daemon exit reason=runtime_disabled");
        return 0;
    }

    let config = SettingsHub::instance();
    if !config.init(None) {
        log::warn!("daemon config init failed");
        return 1;
    }

    // eBPF 采集：按「监视采集方式」配置决定是否拉起（默认 inotify，不启动）。探针
    // 加载有可观的耗时（16 个符号查找 + 逐个加载），同步执行会拖慢 daemon 就绪，
    // 让启动窗口内特化的应用拿不到存储视图（CI Android 15 冷启动实测，子进程一律
    // 126 退出）——因此放到后台线程，不阻塞主启动路径。挂不上钩子时状态文件记录
    // 原因，inotify 目录树照常接管。会话由 ebpf_monitor 持有：运行期「采集方式」
    // 切换走 sync_backend（stop 走 Drop 解绑路径），不再泄漏到进程退出。
    // tracefs 里残留的 kprobe 事件由下一个 daemon 启动时的 remove_stale_probes 兜底清理。
    if config.monitor_backend() == crate::config::MonitorBackendMode::Ebpf {
        spawn_ebpf_backend_thread();
    }
    crate::fuse_redirect::config::refresh_fuse_capability_snapshot("daemon_start");
    policy::refresh_shared_uid_cache();
    // 一次性存量属主迁移（ci.49 前版本误 chown 的私有树残留）：线程内自行等待
    // CE 就绪并受完成标记门控，已迁移设备仅多一条 skip 日志。
    crate::owner_migration::spawn_once();
    let config_watch_fd = watcher::init(crate::platform::module_paths::CONFIG_DIR);
    if config_watch_fd < 0 {
        log::warn!("daemon config watcher unavailable, using fingerprint polling");
    }
    // 运行开关（模块目录下的标记文件）没有 IPC 通道，唯一的事件源就是模块目录本身。
    // 加上这个 watch 之后，主循环不再需要任何固定节拍去「看一眼开关」。
    let runtime_switch_watched =
        watcher::add_wakeup_watch(crate::platform::module_paths::MODULE_DIR);
    crate::runtime_control::set_disable_watch_active(runtime_switch_watched);
    if !runtime_switch_watched {
        log::warn!("runtime switch watch unavailable, keep periodic fallback");
    }

    // 建立共享宿主 FUSE 会话。它是**唯一**的 FUSE 载体：失败只记录并继续，应用照常
    // 拿到 namespace bind 视图；后续 reconcile 会在宿主子进程死亡后按需恢复，而不是
    // 继续使用失效句柄。
    //
    // 接入被显式关闭时连宿主都不建立（见 `ensure_global` 的闸门说明）：这条路径必须
    // 单独说清楚，否则日志会把「被开关关掉」和「建立失败」混成同一句 unavailable，
    // 现场无法判断到底是能力缺失还是自己关的。
    if !crate::fuse_host::ensure_global() {
        if crate::fuse_host::host_attach_enabled() {
            log::warn!("fuse host session unavailable, namespace bind remains active");
        } else {
            log::warn!(
                "fuse host disabled by switch env=SRT_FUSE_HOST_ATTACH, namespace bind remains active"
            );
        }
    } else if media_ce_storage_ready() {
        // 宿主就绪后立即全量预登记所有已配置应用：让应用冷启动时无需等待 reconcile
        // 轮询到该进程，就能从宿主快照确认 uid 并接入共享会话，避免 scoped 竞态与
        // 启动窗口。宿主未就绪时跳过（此时预登记必然失败，逐个触发等待反而拖慢启动）。
        pre_register_all_configured_apps(config, config.config_version());
    } else {
        // CE 密钥未就绪的竞态窗口：整批登记必然失败（errno=126），跳过本次全量并
        // 挂起，待密钥就绪后由 reconcile 补跑，避免几十次注定失败的 fork 与拒绝日志。
        BOOT_PRE_REGISTER_PENDING.store(true, Ordering::Release);
        log::warn!("boot pre-register deferred: media CE key not ready");
    }

    // 外部 abort 兜底监控（独立线程）：宿主内停摆看门狗的探测链路自身可能被冻结
    // 拖死（2026-10-29 真机实证），daemon 作为不服务 FUSE 的独立进程保留最后一道
    // 解冻能力。线程自门控：无宿主心跳时空转，有硬证据才动手。
    crate::fuse_host::spawn_external_abort_monitor();

    // 一次性迁移：清掉旧版本遗留的 per-app scoped 会话。
    //
    // scoped 会话形态已退役（见 `fuse_session::attach_shared_host_sessions` 的文档）。
    // 升级后进程表里仍可能出现上一代的 `srx_fuse`：它们是应用命名空间的自持引用，既不会
    // 自己退出，也不受任何账本约束——正是 issue #4 那批常驻进程的来源。这是针对历史残留
    // 的一次性清理，不是周期性收割；当前版本不会再产生这类进程。
    // 一条可长期检索的能力结论：设备节点、宿主会话、能力快照与本次清理量。
    // 现场只要贴这一行，就能判断「这台设备/这个配置下 FUSE 视图到底能不能用」。
    log::info!(
        "fuse backend startup dev_fuse={} host_session={} capability={} legacy_scoped_retired={}",
        crate::fuse_redirect::config::fuse_device_present(),
        crate::fuse_host::read_host_session_view().is_some(),
        crate::fuse_redirect::config::fuse_capability_as_str(
            crate::fuse_redirect::config::fuse_capability()
        ),
        legacy_scoped_retired
    );

    let mut last_version = 0;
    let mut last_fingerprint_check_ms = crate::platform::paths::monotonic_ms();
    let mut last_periodic_reconcile_ms = crate::platform::paths::monotonic_ms();
    let mut round: usize = 0;
    let mut pending_full_reconcile = false;
    let mut reconcile_cursor = ReconcileCursor::default();
    let mut last_host_generation = crate::fuse_host::generation();
    // SAFETY: eventfd 只创建内核对象并返回 fd，不接触调用方内存；标志位均为合法常量。
    let control_wake_fd = unsafe { libc::eventfd(0, libc::EFD_CLOEXEC | libc::EFD_NONBLOCK) };
    crate::log_daemon::set_daemon_wake_eventfd(control_wake_fd);
    crate::mount::own_private_pending::set_daemon_wake_eventfd(control_wake_fd);
    let file_monitor_sync = start_file_monitor_thread();
    let mut fallback_file_monitor = file_monitor_sync.is_none().then(RegularAppMonitor::new);
    spawn_system_pid_scanner();
    loop {
        // legacy scoped 会话清理不依赖运行开关：即使模块停用，历史泄漏的 srx_fuse 仍会占用 pid 与线程预算，启动阶段能清就清。

        if !runtime_control::is_module_runtime_enabled() {
            cleanup_all_mount_states();
            log::info!("daemon stop reason=runtime_disabled");
            return 0;
        }
        // 挂起的开机全量预登记：CE 密钥就绪后立即补跑。放在 should_reconcile 判定
        // 之外，配合挂起态下 1 秒的 poll 上限，密钥就绪后 ~1 秒内完成补登记；
        // 幂等由指纹表保证，未挂起时本块零开销。
        if BOOT_PRE_REGISTER_PENDING.load(Ordering::Acquire) && media_ce_storage_ready() {
            BOOT_PRE_REGISTER_PENDING.store(false, Ordering::Release);
            log::warn!("boot pre-register resumed: media CE key ready");
            pre_register_all_configured_apps(config, config.config_version());
        }
        let before = config.config_version();
        let (mut did_reload, changed_packages, full_change) =
            reload_config_for_daemon(config, &mut last_fingerprint_check_ms);
        // 自有私有目录恢复的重试排期。冷启动首轮挂载可能跑在应用视图覆盖层就位之前，
        // 那一轮恢复会被跳过；周期 reconcile 只处理 missing 挂载，不会回头重挂已挂好的
        // 应用，于是「跳过」会变成永久状态（自有私有目录长期留在直连层 → 两层页缓存
        // 分裂 → SQLite `-shm` 跨不过去 → WAL 回滚空主库）。这里按退避把待重试的包名
        // 并进本轮增量 reconcile（对该包等同一次配置变更 → 重新挂载 → 恢复幂等重试）。
        let mut changed_packages = changed_packages;
        let own_private_retry = crate::mount::own_private_pending::take_due_packages();
        let own_private_retry_due = !own_private_retry.is_empty();
        if own_private_retry_due {
            changed_packages = Some(match changed_packages.take() {
                Some(mut packages) => {
                    packages.extend(own_private_retry);
                    packages
                }
                None => own_private_retry,
            });
        }
        let control_reconcile = crate::log_daemon::take_reconcile_request();
        let mut control_reload_failed = false;
        let mut reconcile_full_change = full_change;
        if let Some(request) = &control_reconcile {
            let reloaded = config.reload_force();
            did_reload |= reloaded;
            control_reload_failed = !reloaded;
            if let Some(requested) = &request.packages {
                pending_full_reconcile |= full_change
                    || changed_packages.as_ref().is_some_and(|changed| {
                        changed.iter().any(|package| !requested.contains(package))
                    });
                reconcile_full_change = false;
            }
        }
        let current = config.config_version();
        // 「监视采集方式」切换：配置变化时把 eBPF 会话同步到请求的后端。
        // 启动路径放后台线程（探针加载秒级）；停止路径同样秒级，完成后置位的
        // FALLBACK_REQUESTED 正好被本轮随后的 reconfigure 消费，强制重建目录树，
        // 切换秒级生效、无监测空窗。重复唤醒无害：sync_backend 内部有启动在途
        // 与已激活的把关，多余调用直接返回。
        if did_reload || current != before {
            match config.monitor_backend() {
                crate::config::MonitorBackendMode::Ebpf if !crate::ebpf_monitor::is_active() => {
                    spawn_ebpf_backend_thread();
                }
                crate::config::MonitorBackendMode::Inotify if crate::ebpf_monitor::is_active() => {
                    crate::ebpf_monitor::sync_backend(crate::config::MonitorBackendMode::Inotify);
                }
                _ => {}
            }
        }
        let policy_register = crate::log_daemon::take_policy_register_request();
        let periodic_reconcile = should_periodic_reconcile(&mut last_periodic_reconcile_ms);
        let host_generation = crate::fuse_host::generation();
        let host_changed = host_generation != last_host_generation;
        if host_changed {
            last_host_generation = host_generation;
        }
        let should_reconcile = !control_reload_failed
            && (host_changed
                || round < INITIAL_RECONCILE_ROUNDS
                || did_reload
                || current != last_version
                || current != before
                || control_reconcile.is_some()
                || own_private_retry_due
                || pending_full_reconcile
                || periodic_reconcile);
        if control_reload_failed && let Some(request) = &control_reconcile {
            let request_id = &request.id;
            crate::logging::write_log(
                crate::logging::Level::Warn,
                crate::logging::STATUS_LOG_TAG,
                &format!(
                    "running app remount rejected request={} reason=config-reload",
                    request_id
                ),
            );
        }
        if let Some(file_monitor) = fallback_file_monitor.as_mut() {
            file_monitor.reconfigure(config, false);
        }
        if should_reconcile {
            // 监视器重建是后台最终一致任务，不能阻塞配置变化对应的挂载应用。
            // 旧路径在这里同步等待最多 2 秒，正是 MT 开关后规则迟迟不生效的主要来源。
            policy::refresh_shared_uid_cache();
            let mode = if control_reconcile.is_some() {
                pending_full_reconcile |= host_changed;
                ReconcileMode::Forced
            } else if host_changed {
                pending_full_reconcile = true;
                ReconcileMode::Full
            } else if full_change {
                // global/filter 变化必须全量，但同批 apps 包会在计划排序时优先处理。
                ReconcileMode::Full
            } else if changed_packages.is_some() {
                // 单个 apps/<package>.json 变化只处理该包；若此前已有未完成全量批次，
                // 保留 pending 标记，待该增量事件完成后继续剩余全量计划。
                ReconcileMode::Full
            } else if pending_full_reconcile {
                pending_full_reconcile = false;
                ReconcileMode::Full
            } else if should_prewarm_reconcile(round, did_reload, current, last_version, before) {
                pending_full_reconcile = true;
                ReconcileMode::Prewarm
            } else if periodic_reconcile {
                ReconcileMode::MissingOnly
            } else {
                ReconcileMode::Full
            };
            // 仅宿主换代清周期头重新完整排空：换代意味着所有接入应用都可能需要重挂，
            // 低频且高价值。全局配置变化不重置——priority 排序已保证变化目标当轮
            // 最先处理，其余应用由本周期轮转自然覆盖；若也在此重置，套件这类连续
            // 触发的场景会把周期头反复清零，绕回判定永不成立，续跑退化为永续轮询
            // （真机实测：含 full_change 时 11 分钟零次 cycle drained）。
            let fresh_batch = host_changed;
            let packages = control_reconcile
                .as_ref()
                .map_or(changed_packages.as_deref(), |request| {
                    request.packages.as_deref()
                });
            let (mounts_changed, reconcile_incomplete, failed) = reconcile_running_apps(
                current,
                mode,
                packages,
                reconcile_full_change,
                fresh_batch,
                &mut reconcile_cursor,
                control_reconcile
                    .as_ref()
                    .map(|request| request.id.as_str()),
            );
            if reconcile_incomplete {
                // 仅全量路径可以安全在下一轮继续；apps/<package>.json 增量路径已限制为
                // 目标包，不把未完成批次升级成全量重挂。
                pending_full_reconcile = true;
            }
            if let Some(request) = &control_reconcile {
                let request_id = &request.id;
                if failed || reconcile_incomplete {
                    crate::logging::write_log(
                        crate::logging::Level::Warn,
                        crate::logging::STATUS_LOG_TAG,
                        &format!(
                            "running app remount rejected request={} reason=mount",
                            request_id
                        ),
                    );
                } else {
                    // 完成行是 srxctl 等待循环的唯一判据（running.log 计数比对），
                    // 走 Status 专用标签避开 verbose 门禁，保证任何日志档位下可观测。
                    crate::logging::write_log(
                        crate::logging::Level::Info,
                        crate::logging::STATUS_LOG_TAG,
                        &format!(
                            "running app remount completed request={} applied={}",
                            request_id, mounts_changed
                        ),
                    );
                }
            }
            if mounts_changed {
                // 挂载生效不改变监视树构成：唤醒监视线程做轻量刷新即可，缺失根由
                // 1 秒级重试补齐、目录内新子树由 IN_CREATE 事件动态扩展。此前这里
                // 强制全量重建，每次应用冷启动都把整棵监视树重走一遍。
                if let Some(sync) = file_monitor_sync.as_ref() {
                    request_file_monitor_refresh(sync, None);
                } else if let Some(file_monitor) = fallback_file_monitor.as_mut() {
                    file_monitor.reconfigure(config, false);
                }
            }
            if did_reload {
                // 配置变化走包级增量重建：仅变化包重建监视根，全局变化传 None 由
                // reconfigure 依据版本差异走全量路径。
                if let Some(sync) = file_monitor_sync.as_ref() {
                    let packages = if full_change {
                        None
                    } else {
                        changed_packages.clone()
                    };
                    request_file_monitor_refresh(sync, packages);
                }
            }
            last_version = current;
        }
        if let Some(token) = policy_register.as_deref() {
            register_policy_for_pid_token(token, current);
        }
        if let Some(file_monitor) = fallback_file_monitor.as_mut() {
            // 无独立监视线程的降级路径：本循环还要承担 reconcile，因此不无限排空，
            // 但也不能只读一轮就睡 RECONCILE_INTERVAL_MS，否则突发写入会大量积压。
            for _ in 0..FALLBACK_DRAIN_ROUNDS {
                if !file_monitor.drain_events() {
                    break;
                }
            }
        }
        round = round.saturating_add(1);
        // 下一次**必须**醒来的时刻：只由真正要做周期工作的两件事决定（周期 reconcile
        // 与指纹兜底）。此外的唤醒全部来自事件：配置目录、运行开关目录、宿主 pidfd、
        // 控制 eventfd。因此这里可以按截止点睡，而不是按固定节拍空转。
        let next_periodic_ms = last_periodic_reconcile_ms
            .saturating_add(PERIODIC_RECONCILE_INTERVAL_MS)
            .min(last_fingerprint_check_ms.saturating_add(CONFIG_FINGERPRINT_FALLBACK_INTERVAL_MS))
            .min(
                crate::mount::own_private_pending::next_due_delay_ms().map_or(i64::MAX, |delay| {
                    crate::platform::paths::monotonic_ms().saturating_add(delay)
                }),
            )
            .min(
                fallback_file_monitor
                    .as_ref()
                    .and_then(RegularAppMonitor::next_wakeup_deadline_ms)
                    .unwrap_or(i64::MAX),
            );
        let (host_exited, control_woken) = wait_for_daemon_events(
            watcher::event_fd(),
            pending_full_reconcile,
            crate::fuse_host::pidfd(),
            control_wake_fd,
            next_periodic_ms,
        );
        if host_exited {
            let cleared = crate::fuse_host::clear_if_dead_with_reason("pidfd");
            pending_full_reconcile = true;
            log::warn!(
                "daemon shared fuse host exit event observed cleared={} recovery scheduled",
                cleared
            );
        }
        if control_woken {
            // eBPF 消费线程死亡等控制事件只置位标志并唤醒本循环；监视树的重建在
            // 监视线程里做。同步监视线程在无 inotify 事件时会长期休眠（eBPF 单
            // 后端接管期间树不存在，永远等不到事件），必须显式转发一次刷新请求；
            // reconfigure 的版本捷径保证无变化时该请求近乎零开销。
            // 顺手拆掉消费线程已死的残留会话：mark_backend_dead 只置位与唤醒，
            // 会话本身（kprobe + perf fd）原样挂在系统调用上、ringbuf 无人消费，
            // 不在这里收就要等下一次「采集方式」配置变更才有人来收。会话健康时
            // 这是锁 + is_finished 的一次廉价检查。
            crate::ebpf_monitor::teardown_dead_session();
            if let Some(sync) = file_monitor_sync.as_ref() {
                request_file_monitor_refresh(sync, None);
            }
        }
    }
}

/// 阻塞等待事件；超时后返回主循环执行下一次周期工作。
///
/// 这里**没有固定节拍**：配置目录、运行开关目录、宿主 pidfd、控制 eventfd 都有事件源，
/// 唯一的「时间驱动」是周期 reconcile 与指纹兜底的截止点（由调用方算出并传进来）。
///
/// 运行开关目录的 watch 不可用（inotify 建不起来）时，才退回固定节拍探询开关文件——
/// 那是纯降级路径，不进稳态。
fn wait_for_daemon_events(
    config_watch_fd: i32,
    reconcile_pending: bool,
    host_pidfd: i32,
    control_wake_fd: i32,
    next_periodic_ms: i64,
) -> (bool, bool) {
    // 返回值：(宿主进程已退出, 控制 eventfd 被唤醒)。控制唤醒需要调用方转发给
    // 监视线程（见主循环），所以必须从 poll 结果里显式带出来。
    let timeout_ms: libc::c_int = if reconcile_pending {
        RECONCILE_CONTINUE_WAIT_MS
    } else if BOOT_PRE_REGISTER_PENDING.load(Ordering::Acquire) {
        // 挂起的开机预登记等待 CE 密钥就绪：1 秒粒度轮询，密钥就绪后 ~1 秒内补跑。
        // 挂起态只存在于开机后一两分钟，且这是内核文件系统状态，没有事件可订阅。
        1_000
    } else {
        // 只有**全部**事件源都在位时才允许长睡：缺一个就必须保留固定节拍，
        // 否则那一类事件（宿主退出、控制请求、运行开关）要等到下一次周期工作
        // （最长 10 分钟）才被发现。
        let all_event_sources_ready = crate::runtime_control::disable_watch_active()
            && config_watch_fd >= 0
            && host_pidfd >= 0
            && control_wake_fd >= 0;
        let max_idle_ms = if all_event_sources_ready {
            IDLE_WAIT_WITH_SWITCH_WATCH_MS
        } else {
            IDLE_WAIT_WITHOUT_SWITCH_WATCH_MS
        };
        next_periodic_ms
            .saturating_sub(crate::platform::paths::monotonic_ms())
            .clamp(1, max_idle_ms) as libc::c_int
    };
    if config_watch_fd < 0 && host_pidfd < 0 && control_wake_fd < 0 {
        if timeout_ms > 0 {
            thread::sleep(Duration::from_millis(timeout_ms as u64));
        }
        return (false, false);
    }
    let mut fds = [
        libc::pollfd {
            fd: config_watch_fd,
            events: libc::POLLIN,
            revents: 0,
        },
        libc::pollfd {
            fd: host_pidfd,
            events: libc::POLLIN,
            revents: 0,
        },
        libc::pollfd {
            fd: control_wake_fd,
            events: libc::POLLIN,
            revents: 0,
        },
    ];
    // 任选 fd 缺席（负值）时 poll 会忽略对应条目；只在两者都缺席时才缩短轮询窗口。
    let nfds = if config_watch_fd >= 0 || control_wake_fd >= 0 {
        3
    } else {
        2
    };
    // SAFETY: fds 指向已初始化 pollfd 数组；超时只是低频兜底，不持有 Rust 借用跨调用。
    let result = unsafe { libc::poll(fds.as_mut_ptr(), nfds, timeout_ms) };
    if result < 0 {
        let error = std::io::Error::last_os_error();
        if error.raw_os_error() == Some(libc::EINTR) {
            return (false, false);
        }
        log::warn!(
            "daemon event poll failed error={} config_fd={} host_pidfd={} control_fd={}",
            error,
            config_watch_fd,
            host_pidfd,
            control_wake_fd
        );
        return (false, false);
    }
    let host_revents = fds[1].revents;
    if host_pidfd >= 0 && host_revents != 0 {
        log::info!(
            "daemon host pidfd event poll_result={} pidfd={} revents={:#x}",
            result,
            host_pidfd,
            host_revents
        );
    }
    let control_woken = control_wake_fd >= 0 && (fds[2].revents & libc::POLLIN) != 0;
    if control_woken {
        let mut value = 0u64;
        // SAFETY: eventfd read buffer固定为8字节；daemon 独占该唤醒 fd。
        unsafe {
            libc::read(
                control_wake_fd,
                (&raw mut value).cast::<libc::c_void>(),
                std::mem::size_of::<u64>(),
            );
        }
    }
    let host_exited = host_pidfd >= 0
        && fds[1].fd == host_pidfd
        && (host_revents & (libc::POLLIN | libc::POLLERR | libc::POLLHUP | libc::POLLNVAL)) != 0;
    (host_exited, control_woken)
}

/// 后台线程内同步 eBPF 会话与配置请求的采集后端。
///
/// 只在「监视采集方式」切到 ebpf 且会话未在跑时真正启动（start 秒级、含重试）；
/// 切回 inotify 的停止路径秒级，由配置变更回调在线程内同步执行。START_INFLIGHT
/// 由 [`crate::ebpf_monitor::sync_backend`] 内部把关，重复唤醒不会重入启动。
fn spawn_ebpf_backend_thread() {
    let _ = std::thread::Builder::new()
        .name("srx-ebpf-start".to_string())
        .spawn(|| {
            let backend = SettingsHub::instance().monitor_backend();
            if backend != crate::config::MonitorBackendMode::Ebpf {
                return;
            }
            crate::ebpf_monitor::sync_backend(backend);
        });
}

fn start_file_monitor_thread() -> Option<Arc<FileMonitorSync>> {
    // SAFETY: eventfd 只创建内核对象并返回 fd，不接触调用方内存；标志位均为合法常量。
    let request_event_fd = unsafe { libc::eventfd(0, libc::EFD_CLOEXEC | libc::EFD_NONBLOCK) };
    let sync = Arc::new(FileMonitorSync {
        pending_packages: Mutex::new(None),
        request_event_fd,
    });
    let thread_sync = Arc::clone(&sync);
    let spawn_result = thread::Builder::new()
        .name("srx-file-monitor".to_string())
        .spawn(move || {
            let config = SettingsHub::instance();
            let mut file_monitor = RegularAppMonitor::new();
            while runtime_control::is_module_runtime_enabled() {
                // 请求只负责唤醒线程及时同步配置；是否重建由 reconfigure 依据配置
                // 版本自行判定，包级变化走增量路径。挂载应用不改变监视树构成——
                // 被挂载应用此前不存在的监视根由 1 秒级缺失重试补齐，目录内新子树
                // 由 IN_CREATE 事件动态扩展。此前挂载生效即强制全量重建，每次应用
                // 冷启动都把 9862~24909 个目录的监视树整棵重走，真机实测产生
                // 30~60 秒 100% 单核阵发（两台真机复现）。
                let pending_packages = thread_sync.take_pending_packages();
                match pending_packages {
                    Some(packages) if !packages.is_empty() => {
                        file_monitor.reconfigure_changed_packages(config, &packages);
                    }
                    _ => file_monitor.reconfigure(config, false),
                }
                // 达到单轮预算时队列里仍有事件，立即进入下一轮继续排空，不等轮询间隔，
                // 避免把"防止饿死重建"变成"事件延迟一个周期"。
                if !file_monitor.drain_events() {
                    wait_for_file_monitor_events(&thread_sync, &file_monitor);
                }
                // eBPF 驻留观察的冲刷兜底：正常冲刷在 eBPF 消费线程里，而消费线程
                // 停止（切回 inotify / 会话死亡）后，停止瞬间还驻留在窗口里的观察
                // 没人再冲，会一直滞留到下次 eBPF 启动才补发——最长可滞后数小时且
                // 乱序。本循环本来就是事件驱动的（poll 等待），这里顺带冲一次；
                // 队列空时只取一次锁、立即返回，不为它增加任何轮询。
                crate::daemon_monitor::flush_due_ebpf_observations();
            }
            log::info!("daemon file monitor stop reason=runtime_disabled");
        });
    if let Err(error) = spawn_result {
        log::warn!("daemon file monitor thread start failed error={}", error);
        return None;
    }
    Some(sync)
}

fn wait_for_file_monitor_events(sync: &FileMonitorSync, monitor: &RegularAppMonitor) {
    // 待裁决观察事件的到期点优先：延迟裁决最长数百毫秒，必须按截止点醒。
    // 没有待裁决事件时，这里**没有**任何需要固定节拍的工作：inotify 与请求 eventfd
    // 都是事件源，运行开关由主循环的目录 watch 负责（主循环检测到停用即返回，
    // 本线程随进程退出）。因此默认超时可以放到分钟级。
    let now_ms = crate::platform::paths::monotonic_ms();
    let poll_timeout_ms = monitor
        .next_wakeup_deadline_ms()
        .map_or(FILE_MONITOR_IDLE_WAIT_MS, |deadline| {
            deadline
                .saturating_sub(now_ms)
                .clamp(1, i64::MAX)
                .cast_unsigned()
        })
        .min(FILE_MONITOR_IDLE_WAIT_MS)
        // eBPF 驻留观察的到期点也并入唤醒：eBPF 停止唤醒监视线程的那一刻只能冲到
        // "已到期"的驻留项，窗口内最后落下的（≤250ms）若不并入到期点，要再等一个
        // 完整空闲超时（最长 300 秒）才被冲。接管期间该函数返回 None——消费线程
        // 自会按到期点收紧自己的 poll，监视线程跟着醒只是空转。
        .min(crate::daemon_monitor::ebpf_flush_wait_ms().unwrap_or(FILE_MONITOR_IDLE_WAIT_MS));
    let mut fds = [
        libc::pollfd {
            fd: monitor.event_fd(),
            events: libc::POLLIN,
            revents: 0,
        },
        libc::pollfd {
            fd: sync.request_event_fd,
            events: libc::POLLIN,
            revents: 0,
        },
    ];
    // inotify 是主事件源，eventfd 唤醒配置重建；超时兜底 runtime disable 与
    // 延迟裁决到期（有待裁决事件时压到到期点）。
    // SAFETY: fds 是本栈帧上的合法 pollfd 数组，poll 只在其中写入 revents；nfds_t 转换由调用方保证不截断。
    let result = unsafe {
        libc::poll(
            fds.as_mut_ptr(),
            fds.len() as libc::nfds_t,
            poll_timeout_ms as libc::c_int,
        )
    };
    if result < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
        return;
    }
    if fds[1].revents & libc::POLLIN != 0 && sync.request_event_fd >= 0 {
        let mut value = 0u64;
        // SAFETY: eventfd read buffer固定为8字节，fd由同步状态持有。
        unsafe {
            libc::read(
                sync.request_event_fd,
                (&raw mut value).cast::<libc::c_void>(),
                std::mem::size_of::<u64>(),
            );
        }
    }
}

fn request_file_monitor_refresh(sync: &FileMonitorSync, packages: Option<Vec<String>>) {
    // 监视树重建只影响后续文件监视，不影响当前应用挂载策略；异步排队后立即返回，
    // 避免把一次 MT 配置切换再阻塞在最多 2 秒的监视器 ACK 上。
    sync.store_pending_packages(packages);
    sync.notify_request();
}

fn should_periodic_reconcile(last_reconcile_ms: &mut i64) -> bool {
    let now_ms = crate::platform::paths::monotonic_ms();
    should_periodic_reconcile_at(last_reconcile_ms, now_ms)
}

fn should_periodic_reconcile_at(last_reconcile_ms: &mut i64, now_ms: i64) -> bool {
    if now_ms.saturating_sub(*last_reconcile_ms) < PERIODIC_RECONCILE_INTERVAL_MS {
        return false;
    }
    *last_reconcile_ms = now_ms;
    true
}

fn should_prewarm_reconcile(
    round: usize,
    did_reload: bool,
    current: u64,
    last_version: u64,
    before: u64,
) -> bool {
    round < PREWARM_RECONCILE_ROUNDS || did_reload || current != last_version || current != before
}

fn reload_config_for_daemon(
    config: &SettingsHub,
    last_fingerprint_check_ms: &mut i64,
) -> (bool, Option<Vec<String>>, bool) {
    match watcher::poll_changed_unthrottled_with_packages() {
        watcher::ChangeKind::Apps(packages) => {
            *last_fingerprint_check_ms = crate::platform::paths::monotonic_ms();
            return (config.reload_force(), Some(packages), false);
        }
        watcher::ChangeKind::Full(priority_packages) => {
            *last_fingerprint_check_ms = crate::platform::paths::monotonic_ms();
            return (config.reload_force(), Some(priority_packages), true);
        }
        watcher::ChangeKind::None => {}
    }

    let now_ms = crate::platform::paths::monotonic_ms();
    if now_ms.saturating_sub(*last_fingerprint_check_ms) < CONFIG_FINGERPRINT_FALLBACK_INTERVAL_MS {
        return (false, None, false);
    }

    *last_fingerprint_check_ms = now_ms;
    let before = config.config_version();
    let _ = config.reload_if_changed();
    (
        config.config_version() != before,
        None,
        config.config_version() != before,
    )
}

/// 按 [`PRUNE_INTERVAL_MS`] 节流执行三类过期记录清理。
///
/// reconcile 是常驻循环里唯一的空闲活动，清理要扫状态目录并对每个记录查一次
/// `/proc/<pid>/stat`；被清理的对象本身不参与挂载正确性，延迟一个窗口没有影响，
/// 因此把这部分开销从每 3 秒一次降到每 30 秒一次。主循环是单线程调用，
/// 这里只用原子量记录上次执行时间即可。
fn prune_stale_states_throttled() {
    static LAST_PRUNE_MS: AtomicI64 = AtomicI64::new(0);
    let now_ms = crate::platform::paths::monotonic_ms();
    if now_ms.saturating_sub(LAST_PRUNE_MS.load(Ordering::Relaxed)) < PRUNE_INTERVAL_MS {
        return;
    }
    LAST_PRUNE_MS.store(now_ms, Ordering::Relaxed);
    prune_stale_mount_states();
    crate::mount_intent::prune_stale();
    crate::mount_identity::prune_stale();
    // reconcile 入口必然是相对静息的时刻（批次排空后或周期兜底轮），顺手按
    // 5 分钟节流把分配器空闲页归还内核，控制突发负载峰值滞留的 RSS。
    crate::platform::allocator::quiescent_purge_throttled();
    dump_malloc_info_if_requested();
}

/// 堆统计导出（诊断专用）：`/data/local/tmp/srx-meminfo.trig` 存在时，把
/// bionic scudo 的 `malloc_info` XML 写到 `/data/local/tmp/srx-meminfo.xml`
/// 并删除触发文件。用于区分「活对象」与「空闲页滞留」——M_PURGE 无法归还
/// 的 RSS 是活对象，需要按尺寸类别定位具体数据结构。文件不存在时只有一次
/// stat 成本。
fn dump_malloc_info_if_requested() {
    const TRIGGER: &str = "/data/local/tmp/srx-meminfo.trig";
    if std::fs::metadata(TRIGGER).is_err() {
        return;
    }
    // SAFETY: fopen/malloc_info/fclose 均为 bionic libc 导出的稳定接口；fp
    // 生命周期限定在本函数内，malloc_info 内部仅短暂持有分配器锁。
    unsafe {
        let fp = libc::fopen(c"/data/local/tmp/srx-meminfo.xml".as_ptr(), c"w".as_ptr());
        if fp.is_null() {
            log::warn!("daemon meminfo dump fopen failed");
            let _ = std::fs::remove_file(TRIGGER);
            return;
        }
        libc::malloc_info(0, fp);
        libc::fclose(fp);
    }
    let _ = std::fs::remove_file(TRIGGER);
    log::info!("daemon meminfo dumped to /data/local/tmp/srx-meminfo.xml");
}

fn reconcile_running_apps(
    config_version: u64,
    mode: ReconcileMode,
    changed_packages: Option<&[String]>,
    full_change: bool,
    fresh_batch: bool,
    cursor: &mut ReconcileCursor,
    request_id: Option<&str>,
) -> (bool, bool, bool) {
    // 共享宿主死亡时先尝试恢复；失败则让各挂载请求继续走 scoped FUSE 回退。
    // 该动作只在 reconcile 入口执行一次，避免每个应用计划重复 fork 宿主。
    let _host_ready = crate::fuse_host::ensure_global();
    let started_ms = crate::platform::paths::monotonic_ms();
    prune_stale_states_throttled();
    // 宿主换代或全局配置变化意味着所有应用都可能需要重新处理：清掉周期头，
    // 让本触发周期从当前轮转位置重新完整排空一轮，而不是沿用旧周期的收尾。
    if fresh_batch {
        cursor.cycle_head = None;
        cursor.cycle_refused.clear();
    }
    let mut seen = HashSet::new();
    let mut observed_packages = HashSet::new();
    let mut applied = 0usize;
    let mut disabled = 0usize;
    let mut skipped = 0usize;
    let mut deferred = 0usize;
    let mut batch_requests = 0usize;
    let mut incomplete_from_batch = false;
    let mut failed = false;
    let mut plans = Vec::new();
    let mut media_processes = Vec::new();
    let mut media_generations = Vec::new();
    let mut media_like_names: Vec<String> = Vec::new();
    let incremental_change = changed_packages.is_some() && !full_change;
    let uses_batch_cursor = !incremental_change && mode != ReconcileMode::Forced;
    let signature = PlanBatchSignature {
        mode_tag: plan_batch_mode_tag(&mode),
        config_version,
        full_change,
        changed_packages: changed_packages.map(|packages| packages.to_vec()),
        config_fingerprint: SettingsHub::instance().config_fingerprint(),
    };
    // 批次上限为 1 的周期要走多轮 200ms 续跑；若续跑每轮都全量扫 /proc 重建
    // 全部计划，一个 N 计划的周期就是 N 次全量枚举（真机实测：每 30s 周期
    // 10~15 轮 × 全量扫描，rchar ~39MB/burst，scudo 滞留 112MB）。除首轮外的
    // 续跑轮直接复用同签名的计划批次；MediaProvider 自愈、全量预登记与逐计划
    // 策略登记都在重建路径执行且自带幂等门禁，续跑轮一并跳过。周期内新出现的
    // 进程由应用自身的 companion 接入路径即时处理，缓存窗口（秒级）不构成
    // 功能缺口。
    let mut cached = cursor.cached_batch.take();
    let mut cache_hit = false;
    if uses_batch_cursor
        && !fresh_batch
        && cached
            .as_ref()
            .is_some_and(|batch| batch.signature == signature)
    {
        // 签名已在上面校验过，unwrap 只可能因并发修改触发；缓存仅主循环可见，
        // 若真的缺失就按缓存未命中走完整枚举，不影响正确性。
        if let Some(batch) = cached.take() {
            plans = batch.plans;
            cache_hit = true;
        }
    }
    drop(cached);
    if !cache_hit {
        let config_snapshot = SettingsHub::instance().get_daemon_reconcile_config_snapshot();
        let Ok(processes) = list_app_processes() else {
            // 查询失败不代表没有运行中的应用；保留待办，不能空耗本轮恢复周期。
            log::warn!(
                "daemon reconcile enumeration failed request={}",
                request_id.unwrap_or("background")
            );
            return (false, true, true);
        };
        for proc in processes {
            // /proc 目录项本身按 pid 唯一，pid 足以去重，无需再拼接包名分配字符串。
            if !seen.insert(proc.pid) {
                continue;
            }
            // 即使该进程随后因 D 状态等条件被跳过，它也仍然“存在”。marker 只能在
            // 包已完全退出/不再枚举到时清理，不能把暂时跳过的运行进程当成卸载。
            observed_packages.insert(proc.package_name.clone());
            if !full_change
                && let Some(packages) = changed_packages
                && !packages.iter().any(|package| package == &proc.package_name)
            {
                continue;
            }
            // MediaProvider 走 hook 而非挂载，会被 should_skip_process 跳过；
            // 这里借本轮已有的枚举结果记下它，避免自愈逻辑重复扫描 /proc。
            if media_hook_heal::is_media_provider_process(&proc.package_name) {
                media_processes.push((proc.pid, proc.uid));
                // PID 可能在重启后复用；连同启动时钟一起比较才是稳定代际。
                media_generations.push((
                    proc.pid,
                    crate::platform::process_start_time_ticks(proc.pid).unwrap_or(0),
                ));
            } else if proc.package_name.contains("providers.media")
                || proc.package_name.contains("process.media")
            {
                // 名字看着像 MediaProvider 却没被判定命中：记下原始包名，
                // 用于区分「MediaProvider 没在跑」与「判定没认出它」。
                media_like_names.push(proc.package_name.clone());
            }
            if should_skip_process(&proc) {
                skipped += 1;
                continue;
            }

            let request = build_request(&proc, config_version, &config_snapshot);
            plans.push(ReconcilePlan::new(
                request,
                mode == ReconcileMode::MissingOnly,
            ));
        }

        // 到期 marker 已并入 changed_packages；若枚举后没有对应计划，说明进程已退出、
        // 配置已停用或当前不满足恢复条件。marker 只在本次进程生命周期有意义，下一次
        // 启动会重新走挂载，此时必须清掉，避免无计划条目永久唤醒 daemon。
        if let Some(packages) = changed_packages {
            let planned_packages: HashSet<&str> = plans
                .iter()
                .map(|plan| plan.request.package_name.as_str())
                .collect();
            for package in packages {
                if !planned_packages.contains(package.as_str())
                    && !observed_packages.contains(package)
                    && crate::mount::own_private_pending::is_pending(package)
                {
                    crate::mount::own_private_pending::clear(package);
                    log::debug!(
                        "own private pending cleared without reconcile plan pkg={}",
                        package
                    );
                }
            }
        }

        // 单个 apps/<package>.json 增量事件不改变 MediaProvider 进程集合；跳过媒体自愈和
        // PID 换代判定，避免一次 MT 配置切换清空全局宿主预登记缓存并触碰媒体视图。
        let media_related_change = full_change
            || changed_packages.is_none()
            || changed_packages.is_some_and(|packages| {
                packages.iter().any(|package| {
                    media_hook_heal::is_media_provider_process(package)
                        || package.contains("providers.media")
                        || package.contains("process.media")
                })
            });
        // MediaProvider 换代检测**不能**放在 `media_related_change` 条件里：没有配置
        // 变化的周期 reconcile 恰恰是 MP 自行重启/崩溃换代的常见时机；放进条件里会让
        // 旧 `Android/media/<pkg>` 恢复 bind 永远停在上一代连接上，直到应用重启。
        // 缓存续跑轮没有重新枚举 /proc，不能把“没有新快照”当成 MP 缺席；代际检测
        // 只在完成本轮进程枚举时执行，真正的换代由下一次完整枚举捕获。
        if !cache_hit {
            // 检测本身只比较 pid 集合；空快照只代表当前不可观测，不能覆盖最后已知代际。
            media_generations.sort_unstable();
            if media_generations.is_empty() {
                // 只有从“已知存在”第一次进入缺席态时才需要失效宿主策略；持续缺席不重复刷。
                if !MEDIA_PROVIDER_ABSENT.swap(true, Ordering::AcqRel) {
                    let had_known_generation = LAST_MEDIA_PROVIDER_GENERATION
                        .lock()
                        .unwrap_or_else(|poisoned| poisoned.into_inner())
                        .is_some();
                    if had_known_generation {
                        invalidate_pre_registered_host_policies();
                        log::warn!(
                            "media provider generation unavailable; preserved last known generation"
                        );
                    }
                }
            } else {
                let previous_generation = LAST_MEDIA_PROVIDER_GENERATION
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .replace(media_generations.clone());
                MEDIA_PROVIDER_ABSENT.store(false, Ordering::Release);
                if previous_generation
                    .as_ref()
                    .is_some_and(|previous| previous != &media_generations)
                {
                    // 已成功的 `Android/media/<pkg>` 恢复 bind 仍指向旧 MP 连接；root
                    // 字符串不变，挂载状态看起来仍然健康。这里只刷新本轮在运行、且确有
                    // media 目录的计划；停用或未启动应用下次启动会重新建立挂载。
                    invalidate_pre_registered_host_policies();
                    let candidates: std::collections::HashSet<String> = plans
                        .iter()
                        .map(|plan| plan.request.package_name.clone())
                        .collect();
                    let mut queued = 0usize;
                    for package in candidates {
                        if !crate::mount::own_private_media_dir_exists(&package) {
                            continue;
                        }
                        crate::mount::own_private_pending::note_refresh(&package);
                        queued += 1;
                    }
                    log::warn!(
                        "media provider generation changed; queued own private refresh count={queued}"
                    );
                }
            }
        }

        let media_ready = if !cache_hit && media_related_change {
            media_hook_heal::heal_if_needed(
                SettingsHub::instance(),
                &media_processes,
                &media_like_names,
            );
            !media_processes.is_empty()
        } else {
            false
        };

        // 开机全量预登记在 boot 早期执行时，MediaProvider 尚未重建应用私有目录、SELinux
        // 标签未就位，沙箱目录 mkdir 会失败（冷启动应用回退 scoped）。等 MediaProvider
        // 进程出现后补登记一次，覆盖首次失败的应用；幂等由 pre_register_host_policy 的
        // 指纹命中保证，已成功者跳过，稳态零开销。
        if media_ready && !PRE_REGISTER_ALL_AFTER_MEDIA_READY.swap(true, Ordering::AcqRel) {
            pre_register_all_configured_apps(SettingsHub::instance(), config_version);
        }

        // 预登记失败重试：开机/media_ready 两波全量登记在竞态窗口失败的应用，由
        // 周期 reconcile 逐轮限量补登记（队列空时零开销）。
        drain_pending_policy_retries(config_version);

        // companion 与 daemon 可能同时为同一应用发起挂载。全量路径先登记本轮 Auto 应用策略，
        // 让 companion 能从宿主快照确认 uid 后直接接入共享会话。单包增量路径由快速热更新或
        // 完整挂载流程各自完成一次策略注册，跳过这里，避免同一 MT 切换重复触碰宿主控制通道。
        if !incremental_change {
            for plan in &plans {
                if crate::daemon_mount::pre_register_host_policy(&plan.request)
                    == crate::daemon_mount::PreRegisterOutcome::Registered
                {
                    log::debug!(
                        "daemon pre-registered fuse host policy pid={} uid={} pkg={}",
                        plan.request.pid,
                        plan.request.uid,
                        plan.request.package_name
                    );
                }
            }
        }

        plans.sort_by_key(|plan| plan.identity());
        if full_change {
            if let Some(priority_packages) = changed_packages {
                plans.sort_by_key(|plan| {
                    (
                        u8::from(
                            !priority_packages
                                .iter()
                                .any(|package| package == &plan.request.package_name),
                        ),
                        plan.identity(),
                    )
                });
            }
        } else if mode == ReconcileMode::Prewarm {
            plans.sort_by_key(|plan| (plan.priority(), plan.identity()));
        }
    } // !cache_hit：续跑轮跳过枚举、MediaProvider 自愈、策略登记与排序

    let identities: Vec<ReconcilePlanIdentity> =
        plans.iter().map(ReconcilePlan::identity).collect();
    let start_index = if uses_batch_cursor && !(full_change && changed_packages.is_some()) {
        cursor.next_start_index(&identities)
    } else {
        0
    };
    let mut cycle_wrapped = false;
    for offset in 0..plans.len() {
        let index = (start_index + offset) % plans.len();
        let plan = &plans[index];
        // 增量配置必须先尝试共享宿主 fast update：companion 可能已经把状态文件指纹
        // 更新为新配置，若先走幂等跳过，会把“策略尚未登记”误判成 current，宿主仍持有旧
        // UID 策略，随后应用访问映射路径只得到 ENOENT。fast update 成功后无需重挂；失败
        // 才继续下面的幂等判定与完整恢复路径。
        let pending_retry =
            crate::mount::own_private_pending::is_pending(&plan.request.package_name);
        // 真实 pending 恢复不能被宿主 fast update 短路，必须让规划器重新检查
        // Android/{data,media,obb} 的恢复层与代际。
        let update = if incremental_change && !pending_retry {
            crate::daemon_mount::try_fast_update_shared_host(&plan.request, plan.start_time_ticks)
        } else {
            crate::daemon_mount::HostUpdate::NotApplicable
        };
        if update == crate::daemon_mount::HostUpdate::Applied {
            applied += 1;
            continue;
        }
        if !pending_retry
            && should_skip_as_current(mode, incremental_change, plan.is_mount_current, update)
        {
            skipped += 1;
            continue;
        }
        if mode == ReconcileMode::Prewarm
            && (offset >= PREWARM_MAX_REQUESTS || !plan.should_run_in_prewarm())
        {
            deferred += 1;
            continue;
        }
        if mode == ReconcileMode::MissingOnly && !plan.should_run_in_missing_only() {
            skipped += 1;
            continue;
        }
        // 本周期已被监督拒绝的计划不再占用批次 slot：拒绝结论在本周期内
        // 不会翻盘，重占 slot 只会把其余非 current 计划挤成 deferred，让
        // 周期收口判定永远无法成立（死循环根因）。静默跳过不计 deferred。
        if uses_batch_cursor && cursor.cycle_refused.contains(&plan.identity()) {
            skipped += 1;
            continue;
        }
        // 轮转回到本周期已尝试过的计划：本轮触发要处理的计划都已尝试过一次，周期收口。
        // 该判据与计划数组中的轮转位置无关，替代原先只在周期头位于数组末尾才成立的
        // `next_index <= head_index`（详见 `cycle_attempted` 字段注释）。
        //
        // 必须附加「本轮没有任何计划被延后」的前提。批次限流下每轮只放行
        // RECONCILE_BATCH_MAX_PLANS 个计划，其余全部走 deferred；此时绕回命中的
        // 已尝试计划是上一轮放行的那一个，中间那一批只是被限流推后、从未尝试过。
        // 只看命中与否就会在第二次绕回时误判排空，把整批未尝试的计划留到下一个
        // 触发周期（CI 实测：planned=36 deferred=35 紧接着 cycle drained，挂载被推迟
        // 到 30 秒兜底才补做）。带延后即说明本轮仍有未处理计划，不收口。
        if uses_batch_cursor && deferred == 0 && cursor.attempted_in_cycle(plan) {
            cycle_wrapped = true;
            break;
        }
        if !incremental_change
            && mode != ReconcileMode::Forced
            && batch_requests >= RECONCILE_BATCH_MAX_PLANS
        {
            deferred += 1;
            incomplete_from_batch = true;
            continue;
        }
        batch_requests += 1;
        // 无论后续快速更新或完整挂载成功与否，都把当前计划记为已尝试；失败计划
        // 登记进拒绝集合，本周期不再占 slot，由下一真实触发再给一次尝试。
        if uses_batch_cursor {
            cursor.advance(plan);
        }
        // 共享宿主 fast update 已在幂等判定之前执行；走到这里表示宿主快速更新失败，
        // 后续完整清理/重建路径负责恢复挂载和策略。
        // 恢复动作由账本归属与端点健康共同决定：被判定为"不摘除"或"已收敛"的命名空间
        // 不能继续注入，否则就是在死连接上叠加新的挂载层。这里在真正执行前取一次监督结论，
        // 既作为执行门禁，也把判定依据写进日志。
        if let Some(snapshot) = crate::daemon_mount::supervise_mount_request(&plan.request)
            && !snapshot.last_action.allows_inject()
        {
            if uses_batch_cursor {
                cursor.cycle_refused.insert(plan.identity());
            }
            // SkipSuperseded 表示目标路径已经由另一个身份接管，按监督语义由接管者
            // 负责，不是本次 remount 的执行失败。把它升级为 failed 会让用户点一次
            // “重新挂载运行中应用”时被无关的旧账本拒绝；真正的 execution / poison
            // 失败仍必须让请求失败。
            if snapshot.last_action != crate::fuse_supervisor::RecoveryAction::SkipSuperseded {
                failed = true;
                if let Some(id) = request_id {
                    log::warn!(
                        "remount failure request={} pkg={} pid={} op={:?} reason={}",
                        id,
                        plan.request.package_name,
                        plan.request.pid,
                        plan.request.operation,
                        snapshot.last_action.as_str()
                    );
                }
            }
            log::warn!(
                "daemon reconcile skip inject {}",
                crate::fuse_supervisor::render_namespace(&snapshot)
            );
            skipped += 1;
            continue;
        }
        let operation = plan.request.operation;
        let had_mount_state = plan.has_mount_state;
        match operation {
            MountOperation::Reload => {
                if execute_mount_request(&plan.request, plan.start_time_ticks, uses_batch_cursor) {
                    if !had_mount_state && has_mount_state(&plan.request) {
                        crate::runtime_stats::record_runtime_activation();
                    }
                    applied += 1;
                    // 执行成功即把计划标记为已落地：续跑轮复用同一批计划对象，
                    // `is_mount_current` 若不更新就会保留枚举时的旧值，让同一计划在
                    // 本周期内被反复卸载重建（真机实测单 pid 代际每 2~3 秒 +1）。
                    plans[index].mark_settled(operation);
                } else {
                    failed = true;
                    if let Some(id) = request_id {
                        log::warn!(
                            "remount failure request={} pkg={} pid={} op=Reload reason=execution",
                            id,
                            plan.request.package_name,
                            plan.request.pid
                        );
                    }
                    // 执行失败的计划登记进周期拒绝集合：永久性失败（如 OEM 内核
                    // 拒绝沙盒目录 mkdir，真机实测一台设备 10+ 应用全部失败）若
                    // 保持 reconcile_incomplete，200ms 续跑会无限重试同一计划，
                    // 持续 24~28% 单核并让每轮 /proc 扫描的分配滞留在 scudo 里
                    // （用户设备 RSS 200MB+）。周期收口后清空拒绝集合，由下一次
                    // 真实触发（30 秒周期兜底等）再给一次尝试。
                    if uses_batch_cursor {
                        cursor.cycle_refused.insert(plan.identity());
                    }
                }
            }
            MountOperation::Disable => {
                if had_mount_state
                    || crate::mount_ledger::load(&plan.request.package_name, plan.request.pid)
                        .is_some()
                    || (mode == ReconcileMode::Forced || incremental_change || full_change)
                        && crate::fuse_host::saved_view_targets(
                            plan.request.pid,
                            platform::user_id_from_uid(plan.request.uid),
                        )
                        .is_err_or(|targets| !targets.is_empty())
                {
                    if execute_mount_request(&plan.request, plan.start_time_ticks, false) {
                        disabled += 1;
                        // 卸载成功后挂载状态已消失，同步清掉，避免续跑轮重复卸载。
                        plans[index].mark_settled(operation);
                    } else {
                        failed = true;
                        if let Some(id) = request_id {
                            log::warn!(
                                "remount failure request={} pkg={} pid={} op=Disable reason=execution",
                                id,
                                plan.request.package_name,
                                plan.request.pid
                            );
                        }
                        if uses_batch_cursor {
                            cursor.cycle_refused.insert(plan.identity());
                        }
                    }
                } else {
                    skipped += 1;
                }
            }
        }
    }

    // 周期完成判定：批次限流只保证「不阻塞主循环」，不能成为永续轮询的理由。
    // 未配置或被监督拒绝的计划既不 applied 也不 current，deferred 永远不归零——
    // 此前这让 pending 长期为真，主循环以约 1Hz 每轮全量扫 /proc 无限续跑。判据：
    // 本周期内已尝试过的计划被再次命中（轮转绕回），说明本轮触发要处理的计划都已
    // 被尝试过一次，本周期收口；被拒绝的计划等下一次真实触发（配置、宿主、控制事件
    // 或 30 秒周期兜底）再进队。执行失败的计划同样登记进拒绝集合，绕回收口后会在
    // 新周期里再得到一次尝试。
    let plans_len = plans.len();
    if cycle_wrapped {
        log::info!(
            "daemon reconcile cycle drained planned={} deferred={} — rest until next event",
            plans_len,
            deferred
        );
        incomplete_from_batch = false;
        cursor.close_cycle();
        // 批次排空即静息：立即把突发期间滞留的分配器空闲页归还内核，
        // 不等下一个节流窗口。
        crate::platform::allocator::release_free_pages();
    } else if incomplete_from_batch {
        if let Some(head) = cursor.cycle_head.clone() {
            let next_index = cursor.next_start_index(&identities);
            let head_index = cursor.position_of(&identities, &head);
            if next_index <= head_index {
                log::info!(
                    "daemon reconcile cycle drained planned={} deferred={} — rest until next event",
                    plans_len,
                    deferred
                );
                incomplete_from_batch = false;
                cursor.close_cycle();
                // 批次排空即静息：立即把突发期间滞留的分配器空闲页归还内核，
                // 不等下一个节流窗口。
                crate::platform::allocator::release_free_pages();
            }
        }
    } else {
        // 本轮没有任何批次限流（所有计划都已处理），周期自然结束。
        cursor.close_cycle();
    }
    if incomplete_from_batch {
        // 周期仍在进行：把本轮计划批次放回缓存，续跑轮直接复用，不再重复
        // 全量 /proc 扫描；排空与自然结束路径已在上方清空缓存。
        cursor.cached_batch = Some(CachedPlanBatch { plans, signature });
    }

    if should_log_reconcile_summary(
        mode,
        config_version,
        plans_len,
        applied,
        disabled,
        skipped,
        deferred,
    ) {
        log::info!(
            "daemon reconcile mode={:?} version={:x} planned={} applied={} disabled={} skipped={} deferred={} ms={}",
            mode,
            config_version,
            plans_len,
            applied,
            disabled,
            skipped,
            deferred,
            crate::platform::paths::monotonic_ms().saturating_sub(started_ms)
        );
        // 监督计数只在确实发生过恢复行为时输出，避免每轮都刷同样的零值。
        let summary = crate::fuse_supervisor::SupervisorSummary::snapshot();
        if summary.has_activity() {
            log::info!("daemon supervisor {}", summary.render());
        }
    }
    (applied > 0 || disabled > 0, incomplete_from_batch, failed)
}

/// 全局强制请求和未确认的策略更新都必须重新核验，只有其余健康计划可跳过。
fn should_skip_as_current(
    mode: ReconcileMode,
    incremental: bool,
    current: bool,
    update: crate::daemon_mount::HostUpdate,
) -> bool {
    current
        && update == crate::daemon_mount::HostUpdate::NotApplicable
        && (mode != ReconcileMode::Forced || incremental)
}

struct ReconcilePlan {
    request: MountRequest,
    start_time_ticks: Option<u64>,
    has_mount_state: bool,
    promote_fallback: bool,
    /// `Android/media/<pkg>` 的恢复 bind 属于上一代 MediaProvider，必须走执行路径。
    media_restore_stale: bool,
    /// 状态健康且记录的配置指纹与当前配置一致：本轮配置已经落地。
    is_mount_current: bool,
}

impl ReconcilePlan {
    fn new(request: MountRequest, check_mount_targets: bool) -> Self {
        let has_mount_state = if check_mount_targets {
            has_healthy_mount_state(&request)
        } else {
            has_mount_state(&request)
        };
        // 无规则请求不会产生任何挂载产物，也就永远不会写下状态文件：daemon 与
        // companion 两侧都在无规则分支短路返回（留下 state=mounted 的假账会让监督与
        // 恢复流程误判"已在场"）。若这里仍按"状态缺失＝未落地"处理，这类应用会被每个
        // reconcile 轮次重新执行一遍完整挂载（fork 子进程 + 清理归属验证）并计成
        // applied：真机实测 8 分钟 308 轮、其中 278 轮 applied=1 全部来自这同一批应用，
        // 同时刷出大量 reason=StateMissing 的重挂日志。
        //
        // 是否真的有事可做由账本判定：账本里还有记录说明上一次挂载没被清掉，必须走一轮
        // 让无规则短路去清理；账本也没有才是真的无事可做。`has_mount_state` 同理保留，
        // 状态文件在而规则已删时也要给一轮清理机会。
        let is_noop = !has_mount_state
            && !crate::fuse_redirect::config::mount_request_has_policy_rules(&request)
            && crate::mount_ledger::load(&request.package_name, request.pid).is_none();
        // 临时 bind 降级后，宿主策略可能晚于进程启动就绪；在周期检查时重新验证接入条件。
        let promote = check_mount_targets
            && has_mount_state
            && crate::daemon_mount::shared_host_ready_for_fallback(&request);
        // 状态文件与配置指纹只能证明模块挂载还在，不能证明 Android/media/<pkg>
        // 的恢复 bind 仍属于当前 MP 代际。代际已变时必须让计划走执行路径，否则
        // execute_mount_request 里的 stale 检查永远不会被调用。
        // 无状态/无规则的计划本来就会执行，不需要为每个应用额外读取 mountinfo。
        let media_restore_stale = has_mount_state
            && !is_noop
            && crate::mount::own_private_media_restore_is_stale(
                request.pid,
                request.uid,
                &request.package_name,
            );
        let is_mount_current = is_noop
            || (!promote
                && !media_restore_stale
                && crate::daemon_mount::has_current_mount_state(&request));
        let start_time_ticks = crate::platform::process_start_time_ticks(request.pid);
        Self {
            request,
            start_time_ticks,
            has_mount_state,
            promote_fallback: promote,
            media_restore_stale,
            is_mount_current,
        }
    }

    fn identity(&self) -> ReconcilePlanIdentity {
        ReconcilePlanIdentity {
            package_name: self.request.package_name.clone(),
            pid: self.request.pid,
            uid: self.request.uid,
            start_time_ticks: self.start_time_ticks,
        }
    }

    fn should_run_in_prewarm(&self) -> bool {
        self.request.operation == MountOperation::Reload || self.has_mount_state
    }

    fn should_run_in_missing_only(&self) -> bool {
        self.request.operation == MountOperation::Reload
            && (!self.has_mount_state || self.promote_fallback || self.media_restore_stale)
    }

    /// 计划已被本轮执行落地：续跑轮复用同一批计划对象，必须就地更新判定字段，
    /// 否则枚举时的旧值会让同一计划在周期内被反复卸载重建。
    fn mark_settled(&mut self, operation: MountOperation) {
        match operation {
            MountOperation::Reload => {
                self.is_mount_current = true;
                self.has_mount_state = true;
                self.promote_fallback = false;
                self.media_restore_stale = false;
            }
            MountOperation::Disable => {
                self.is_mount_current = false;
                self.has_mount_state = false;
            }
        }
    }

    fn priority(&self) -> u8 {
        match (self.request.operation, self.has_mount_state) {
            (MountOperation::Reload, false) => 0,
            (MountOperation::Reload, true) => 1,
            (MountOperation::Disable, true) => 2,
            (MountOperation::Disable, false) => 3,
        }
    }
}

fn build_request(
    proc: &AppProcess,
    config_version: u64,
    snapshot: &crate::config::DaemonReconcileConfigSnapshot,
) -> MountRequest {
    let is_monitor_only = snapshot
        .resolve_profile(&proc.package_name, proc.uid)
        .is_none()
        && crate::config::should_capture_unconfigured_app(
            &proc.package_name,
            proc.uid,
            snapshot.is_file_monitor_enabled,
        );
    let (
        operation,
        user_id,
        redirect_target,
        allowed_real_paths,
        excluded_real_paths,
        path_mappings,
        sandboxed_paths,
        read_only_paths,
        is_mapping_mode_only,
    ) = match snapshot.resolve_profile(&proc.package_name, proc.uid) {
        Some(resolved) => (
            MountOperation::Reload,
            resolved.user_id,
            resolved.redirect_target,
            resolved.allowed_real_paths,
            resolved.excluded_real_paths,
            resolved.path_mappings,
            resolved.sandboxed_paths,
            resolved.read_only_paths,
            resolved.is_mapping_mode_only,
        ),
        None if is_monitor_only => (
            MountOperation::Reload,
            platform::user_id_from_uid(proc.uid),
            platform::paths::storage_user_root_for_user(platform::user_id_from_uid(proc.uid)),
            Vec::new(),
            Vec::new(),
            Vec::new(),
            Vec::new(),
            Vec::new(),
            false,
        ),
        None => (
            MountOperation::Disable,
            platform::user_id_from_uid(proc.uid),
            String::new(),
            Vec::new(),
            Vec::new(),
            Vec::new(),
            Vec::new(),
            Vec::new(),
            false,
        ),
    };

    let mut request = MountRequest {
        operation,
        pid: proc.pid,
        uid: proc.uid,
        package_name: proc.package_name.clone(),
        app_data_dir: format!("/data/user/{}/{}", user_id, proc.package_name),
        redirect_target,
        allowed_real_paths,
        excluded_real_paths,
        path_mappings,
        sandboxed_paths,
        read_only_paths,
        is_mapping_mode_only,
        is_monitor_only,
        storage_backend_mode: if is_monitor_only {
            crate::config::StorageBackendMode::Fuse
        } else {
            snapshot.storage_backend_mode
        },
        is_file_monitor_enabled: snapshot.is_file_monitor_enabled,
        config_version,
        policy_fingerprint: 0,
    };
    request.policy_fingerprint = crate::fuse_redirect::request_policy_fingerprint(&request);
    request
}

/// 名册维护周期：**只在长期没有任何人询问时**才走到的一次全量对账。
///
/// 唯一职责是兜住「表文件被外部删掉」与「噪声条目长期累积」这两种退化，因此可以放到
/// 10 分钟级（0.0017 Hz）。刷新本身完全由需求驱动：`answer_query` 每回答一次询问就写
/// 一次需求信号，扫描线程随即刷新一轮——有人问才刷，没人问就不动。
const SYSTEM_PID_MAINTENANCE_INTERVAL_MS: i64 = 600_000;
/// 需求信号的合并窗口：一次新应用冷启动会连续触发多次询问，若每次全量重建就是自找
/// CPU 峰值，这里把窗口内的重复需求合并成一次刷新。
const SYSTEM_PID_DEMAND_COALESCE_MS: i64 = 2_000;
/// 新进程身份的稳定窗口：fork 之后的 exec、zygote specialize 会在这段时间内改写
/// cmdline 与 uid，窗口内每轮重读身份，过窗口后改用缓存。
const SYSTEM_PID_IDENTITY_SETTLE_MS: i64 = 5_000;
/// 已稳定身份的复核周期：兜底覆盖进程运行中途 exec / setuid 的少见情形。
const SYSTEM_PID_IDENTITY_REVALIDATE_MS: i64 = 60_000;

/// pid 表扫描器对单个进程的身份缓存。
struct ScannedProcess {
    /// `(uid, 身份串)`；内核线程、已退出或无可读身份的进程为 None。
    identity: Option<(i32, String)>,
    /// 身份随时可能被改写、不能缓存：zygote 家族（含 USAP 池里预先 fork、可存活
    /// 数分钟才被特化的 `usap64`）与有 cmdline 却解析不出身份的进程
    /// （`<pre-initialized>`）。这类进程每轮重读，数量通常只有个位数。
    volatile: bool,
    first_seen_ms: i64,
    checked_ms: i64,
}

impl ScannedProcess {
    fn read(pid: i32, now_ms: i64) -> Self {
        let (identity, volatile) = read_scanned_identity(pid);
        Self {
            identity,
            volatile,
            first_seen_ms: now_ms,
            checked_ms: now_ms,
        }
    }

    fn needs_recheck(&self, now_ms: i64) -> bool {
        self.volatile
            || now_ms.saturating_sub(self.first_seen_ms) < SYSTEM_PID_IDENTITY_SETTLE_MS
            || now_ms.saturating_sub(self.checked_ms) >= SYSTEM_PID_IDENTITY_REVALIDATE_MS
    }

    fn recheck(&mut self, pid: i32, now_ms: i64) {
        let (identity, volatile) = read_scanned_identity(pid);
        self.identity = identity;
        self.volatile = volatile;
        self.checked_ms = now_ms;
    }

    /// 只有系统 uid 的进程进表。全部消费方（MP hook 的系统 uid FUSE 请求归因、binder
    /// 系统调用方解析、监视记录系统调用方反查）都要求「表内 uid == 请求 uid 且 < 10000」，
    /// 应用 uid 的行永远不会命中，登记它们只会让表与 MP 侧的重读成本翻倍。
    fn system_identity(&self) -> Option<(i32, &str)> {
        match &self.identity {
            Some((uid, package)) if *uid < ANDROID_APP_UID_START => Some((*uid, package.as_str())),
            _ => None,
        }
    }
}

/// 系统进程 pid 表（tmp/system_pids，「tid uid 包名」行）的增量扫描器。
///
/// 早期实现把「进程集合有变化」当成全量扫描的触发条件：繁忙设备上 kworker 与
/// 短命进程几乎每 500ms 都在增减，于是每轮都对全部约 1000 个进程重读 cmdline 与
/// status、两遍逐进程 task readdir 并重写整张表（真机实测 srx-syspid 稳态约
/// 11% 单核）。现在按进程缓存身份，只有**系统进程名册**变化才立即重建；与表内容
/// 无关的增减（内核线程、应用进程、启动即退出的进程）只付一次 /proc readdir。
struct SystemPidScanner {
    target: String,
    staging: String,
    processes: HashMap<i32, ScannedProcess>,
    roster_digest: Option<u64>,
    last_rebuild_ms: i64,
    last_written_digest: Option<u64>,
    last_table_len: usize,
    last_pid: Option<i32>,
    /// 最近一次刷新的时刻（用于合并短时间内的重复需求）。
    last_tick_ms: i64,
}

impl SystemPidScanner {
    fn new(target: String) -> Self {
        let staging = format!("{}.tmp", target);
        Self {
            target,
            staging,
            processes: HashMap::new(),
            roster_digest: None,
            last_rebuild_ms: -1,
            last_written_digest: None,
            last_table_len: 0,
            last_pid: None,
            last_tick_ms: i64::MIN / 2,
        }
    }

    /// 刷新一轮名册（只在「有需求」或「到维护周期」时被调用）。
    ///
    /// 节拍由调用方决定，这里不再自己给出间隔：空闲期这个函数根本不会被调用。
    ///
    /// `force_rebuild` 由「有人问过身份」置位。它必须强制重建，因为**线程增减不进
    /// 名册指纹**：`roster_digest` 只看 (pid, uid, 包名)，而表里还要登记每个系统进程
    /// 的全部 tid（内核 FUSE 请求头里的 pid 其实是发起线程的 tid）。若只在名册变化时
    /// 重建，一个已有进程新建线程后表里查不到该 tid，归因就只能一直走按需询问——
    /// 询问又会再次触发需求信号，于是「越问越不刷」。因此需求驱动的刷新一律重建；
    /// 频率由调用方的合并窗口（[`SYSTEM_PID_DEMAND_COALESCE_MS`]）约束，最坏与旧实现
    /// 的 2 秒固定周期同量级，但只在真有人查表时才付。
    fn tick(&mut self, now_ms: i64, force_rebuild: bool) {
        self.last_tick_ms = now_ms;
        let interval_ms = SYSTEM_PID_MAINTENANCE_INTERVAL_MS;
        let due =
            self.last_rebuild_ms < 0 || now_ms.saturating_sub(self.last_rebuild_ms) >= interval_ms;
        // 内核最近分配的 pid 没变 = 这段时间没有新建任何进程或线程，此时直接沿用已知
        // pid 列表，省掉 /proc readdir（本线程最大的单项开销，真机 simpleperf 约 43%）。
        // 进程退出不影响表的正确性：死 pid 不会再发请求，复用前必然先分配新 pid；
        // 已退出条目在下一次 readdir 时清掉。exec / 特化不产生新 pid，由下面的逐条
        // 复查覆盖（只读需要复查的那几个进程）。
        let last_pid = read_last_allocated_pid();
        let no_new_tasks = !due && last_pid.is_some() && last_pid == self.last_pid;
        self.last_pid = last_pid;
        let pids = if no_new_tasks {
            let mut known: Vec<i32> = self.processes.keys().copied().collect();
            known.sort_unstable();
            known
        } else {
            let Some(pids) = list_proc_pids() else {
                // /proc 不可读：本轮放弃，不能因此退出扫描线程（下一次需求或维护再试）。
                return;
            };
            let alive: HashSet<i32> = pids.iter().copied().collect();
            self.processes.retain(|pid, _| alive.contains(pid));
            pids
        };
        for &pid in &pids {
            match self.processes.get_mut(&pid) {
                Some(entry) => {
                    if entry.needs_recheck(now_ms) {
                        entry.recheck(pid, now_ms);
                    }
                }
                None => {
                    self.processes
                        .insert(pid, ScannedProcess::read(pid, now_ms));
                }
            }
        }
        let roster_digest = self.roster_digest(&pids);
        let roster_changed = self.roster_digest != Some(roster_digest);
        if roster_changed || due || force_rebuild {
            self.roster_digest = Some(roster_digest);
            self.last_rebuild_ms = now_ms;
            self.rebuild(&pids);
        }
    }

    /// 最近一次刷新的时刻。
    fn last_tick_ms(&self) -> i64 {
        self.last_tick_ms
    }

    /// 系统进程名册（按 pid 排序的 pid/uid/身份）的指纹，不含线程。
    fn roster_digest(&self, pids: &[i32]) -> u64 {
        let mut hasher = std::collections::hash_map::DefaultHasher::new();
        for pid in pids {
            if let Some((uid, package)) = self
                .processes
                .get(pid)
                .and_then(ScannedProcess::system_identity)
            {
                std::hash::Hash::hash(&(*pid, uid, package), &mut hasher);
            }
        }
        std::hash::Hasher::finish(&hasher)
    }

    /// 按缓存身份重建并原子落盘整张表（进程 pid + 其全部线程 tid）。
    ///
    /// 内容指纹与上次落盘相同且文件仍在时跳过写入，避免稳定期每个刷新周期都重写一份
    /// 数百 KB 的表（真机实测 455KB/19.8k 行，早期实现每 2 秒一次 rename）。
    fn rebuild(&mut self, pids: &[i32]) {
        use std::fmt::Write as _;
        let mut lines = String::with_capacity(self.last_table_len + 4096);
        for &pid in pids {
            let Some((uid, package)) = self
                .processes
                .get(&pid)
                .and_then(ScannedProcess::system_identity)
            else {
                continue;
            };
            let _ = writeln!(lines, "{pid} {uid} {package}");
            if let Ok(tasks) = std_fs::read_dir(format!("/proc/{pid}/task")) {
                for task in tasks.flatten() {
                    if let Ok(tid) = i32::from_ascii_bytes(task.file_name().as_encoded_bytes())
                        && tid != pid
                    {
                        let _ = writeln!(lines, "{tid} {uid} {package}");
                    }
                }
            }
        }
        self.last_table_len = lines.len();
        if lines.is_empty() {
            return;
        }
        let mut hasher = std::collections::hash_map::DefaultHasher::new();
        std::hash::Hash::hash(&lines, &mut hasher);
        let digest = std::hash::Hasher::finish(&hasher);
        let changed = self.last_written_digest != Some(digest);
        // 内容相同且文件仍在：跳过写入。文件被清理时靠存在性检查兜底重写。
        if !changed && std_fs::metadata(&self.target).is_ok() {
            return;
        }
        if std_fs::write(&self.staging, lines.as_bytes()).is_ok()
            && std_fs::rename(&self.staging, &self.target).is_ok()
        {
            let _ = std_fs::set_permissions(&self.target, std_fs::Permissions::from_mode(0o644));
            self.last_written_digest = Some(digest);
        }
    }
}

/// 周期扫描 /proc 并落盘「tid uid 包名」表（tmp/system_pids）。
///
/// 用途：MediaProvider（mediaprovider SELinux 域）读 platform 应用（如
/// com.xiaomi.mirror）的 `/proc/<pid>/cmdline` 被 SELinux 拒绝，系统 uid 的
/// FUSE 请求（内核请求头带发起任务 id）在进程内无法归因出包名。daemon 以
/// root 运行无此限制，把系统 uid 进程及其线程的身份表写给 hook 进程按任务
/// id 反查。内核 FUSE 请求头的 pid 是发起线程的 TID（current->pid），因此每个
/// 进程除自身 pid 外还要登记其全部线程 tid。
///
/// 该表不随文件监视开关停用：MediaProvider 是系统代写者，系统 uid 请求的归因
/// 结果会写入当前调用方并参与重定向决策（见 `runtime::should_resolve_caller_context`），
/// binder 系统调用方解析同样不看监视开关。
///
/// 内核没有可供 daemon 订阅的进程创建事件源（proc connector 需 `CONFIG_PROC_EVENTS`，
/// GKI 不保证开启；`/proc` 也不产生 inotify 事件），因此这张表的**新鲜度由需求驱动**：
/// 每回答一次身份询问就刷新一轮，没人问的时候只按 [`SYSTEM_PID_MAINTENANCE_INTERVAL_MS`]
/// 做维护对账。表本身是缓存性质，未命中由 hook 的按需询问兜底，所以「空闲期不刷新」
/// 不会影响任何决策正确性——这正是把兜底从「持续轮询」改成「被需要时才动」的关键。
fn spawn_system_pid_scanner() {
    // 需求信号：daemon 内部 eventfd，`answer_query` 每回答一次就写一字节。
    // SAFETY: eventfd 只创建内核对象并返回 fd，标志位均为合法常量。
    let demand_fd = unsafe { libc::eventfd(0, libc::EFD_CLOEXEC | libc::EFD_NONBLOCK) };
    if demand_fd >= 0 {
        crate::daemon_identity_query::set_demand_eventfd(demand_fd);
    } else {
        log::warn!("system pid scanner demand eventfd unavailable; periodic only");
    }
    let spawn_result = std::thread::Builder::new()
        .name("srx-syspid".into())
        .spawn(move || {
            let target = format!(
                "{}/tmp/system_pids",
                crate::platform::module_paths::MODULE_DIR
            );
            let mut scanner = SystemPidScanner::new(target);
            // 下一次等待的长度：默认是维护周期，需求合并窗口内则缩到窗口剩余时间。
            let mut wait_ms = SYSTEM_PID_MAINTENANCE_INTERVAL_MS;
            // 合并窗口内被推迟（而不是丢弃）的需求。
            let mut demand_pending = false;
            loop {
                // 空闲期无限期睡在这里：唯一的唤醒源是「有人问过身份」或维护周期。
                let woken_by_demand = wait_for_identity_demand(demand_fd, wait_ms);
                let now_ms = crate::platform::paths::monotonic_ms();
                if woken_by_demand {
                    // 合并窗口：一次冷启动会连续问很多次，逐次全量重扫是自找 CPU 峰值。
                    // 但需求**不能丢**——丢掉意味着表要等到 10 分钟维护周期才更新，期间
                    // 每个 miss 都要走一次按需询问。所以窗口内只把它记下来，并把下一次
                    // 等待缩到窗口剩余时间，到点补一次。
                    let since_last = now_ms.saturating_sub(scanner.last_tick_ms());
                    if since_last < SYSTEM_PID_DEMAND_COALESCE_MS {
                        wait_ms = SYSTEM_PID_DEMAND_COALESCE_MS - since_last;
                        demand_pending = true;
                        continue;
                    }
                }
                scanner.tick(now_ms, woken_by_demand || demand_pending);
                demand_pending = false;
                wait_ms = SYSTEM_PID_MAINTENANCE_INTERVAL_MS;
            }
        });
    if let Err(error) = spawn_result {
        log::warn!("system pid scanner spawn failed err={}", error);
    }
}

/// 等待「有人问过身份」的需求信号，或等到维护周期。返回是否由需求信号唤醒。
///
/// 这个线程在空闲期**只有一处**唤醒源之外的等待：需求信号（来自 `answer_query`）与
/// 10 分钟一次的维护周期，此外没有任何周期性动作。没有可用 eventfd 时退化为纯周期
/// 等待，功能不受影响。
fn wait_for_identity_demand(demand_fd: i32, timeout_ms: i64) -> bool {
    if demand_fd < 0 {
        thread::sleep(Duration::from_millis(timeout_ms.max(1).cast_unsigned()));
        return false;
    }
    let mut poll_fd = libc::pollfd {
        fd: demand_fd,
        events: libc::POLLIN,
        revents: 0,
    };
    let timeout = timeout_ms.clamp(1, i64::from(i32::MAX)) as libc::c_int;
    // SAFETY: 传给 poll 的地址指向一个已初始化的 pollfd，数量为 1，内核可写回 revents。
    let ready = unsafe { libc::poll(&raw mut poll_fd, 1, timeout) };
    if ready <= 0 {
        return false;
    }
    let mut value: u64 = 0;
    // SAFETY: value 是本栈帧可写的 u64，eventfd 读契约正是 8 字节计数。
    unsafe {
        libc::read(
            demand_fd,
            (&raw mut value).cast::<libc::c_void>(),
            std::mem::size_of::<u64>(),
        );
    }
    true
}

/// 读取扫描器使用的进程身份，并判定该身份是否可缓存（返回 `(身份, volatile)`）。
///
/// cmdline 为空的是内核线程（或已退出进程），身份永远为 None，可以缓存。
fn read_scanned_identity(pid: i32) -> (Option<(i32, String)>, bool) {
    match std_fs::read(format!("/proc/{pid}/cmdline")) {
        Ok(cmdline) if !cmdline.is_empty() => {}
        _ => return (None, false),
    }
    let identity = read_proc_identity(pid).map(|(uid, name)| {
        // native 进程（应用 exec 出来的 shell / helper）的命令名不是包名：按内核进程组
        // 换算成发起应用写进表里。决策侧读表命中时就直接拿到包名，不必再走同步询问；
        // 追溯不到（组首已退出、非应用派生）保留命令名，不猜。
        if name.contains('.') {
            return (uid, name);
        }
        let launched_by =
            crate::platform::proc_identity::resolve_launching_app_by_process_group(pid, uid);
        (uid, launched_by.unwrap_or(name))
    });
    let volatile = identity
        .as_ref()
        .is_none_or(|(_, name)| is_pre_specialized_process_name(name));
    (identity, volatile)
}

/// zygote 家族进程名：特化前的进程以这些名字存活，特化后才改写为真实身份。
fn is_pre_specialized_process_name(name: &str) -> bool {
    name.starts_with("usap") || name.ends_with("zygote") || name.ends_with("zygote64")
}

/// 内核最近分配的 pid（`/proc/loadavg` 第 5 字段），读不到返回 None。
///
/// 线程与进程共用 pid 空间，该值不变即说明期间没有新建任何任务。
fn read_last_allocated_pid() -> Option<i32> {
    let text = std_fs::read_to_string("/proc/loadavg").ok()?;
    text.split_whitespace().nth(4)?.parse().ok()
}

/// 按 pid 升序列出 /proc 下的全部进程（含内核线程），仅一次 readdir。
fn list_proc_pids() -> Option<Vec<i32>> {
    let entries = std_fs::read_dir("/proc").ok()?;
    let mut pids: Vec<i32> = entries
        .flatten()
        .filter_map(|entry| i32::from_ascii_bytes(entry.file_name().as_encoded_bytes()).ok())
        .collect();
    pids.sort_unstable();
    Some(pids)
}

/// 开机一次性预登记所有已配置应用的宿主策略。
///
/// 只写策略、不创建挂载，不依赖应用进程是否运行。它与 reconcile 的逐轮预登记、
/// companion 的 register-policy 定点登记构成三层覆盖：开机全量兜底 + 运行期轮询 +
/// 冷启动定点，使应用任何时刻启动都能从宿主快照确认 uid 并直接接入共享会话，
/// 不再因「宿主快照还没这个 uid」回退 scoped、也不再经历 scoped 挂载竞态。
fn pre_register_all_configured_apps(config: &SettingsHub, config_version: u64) {
    let snapshot = config.get_daemon_reconcile_config_snapshot();
    let package_uids = match platform::packages::read_uids() {
        Ok(packages) => packages,
        Err(error) => {
            BOOT_PRE_REGISTER_PENDING.store(true, Ordering::Release);
            log::warn!(
                "package query unavailable during pre-register error={}",
                error
            );
            return;
        }
    };
    let configured: std::collections::HashSet<String> =
        snapshot.configured_package_names().cloned().collect();
    for (uid, packages) in package_uids {
        if uid < ANDROID_APP_UID_START {
            continue;
        }
        for package_name in packages {
            if !configured.contains(&package_name) {
                continue;
            }
            let proc = AppProcess {
                pid: 0,
                uid,
                package_name,
                is_uninterruptible: false,
            };
            let request = build_request(&proc, config_version, &snapshot);
            if request.operation != MountOperation::Reload {
                continue;
            }
            if crate::daemon_mount::pre_register_host_policy(&request)
                == crate::daemon_mount::PreRegisterOutcome::NotApplicable
            {
                // 竞态窗口失败（典型：FBE 密钥未就绪 errno=126 整批被拒）：进重试队列，
                // 由周期 reconcile 逐轮补登记，避免应用永久落入 deny_all 空视图。
                enqueue_policy_retry(&request.package_name, request.uid);
            }
        }
    }
}

/// 处理 companion 的 `register-policy:<pkg>:<pid>` 请求：定点完成宿主策略预登记。
///
/// companion 发起挂载时 daemon 可能还没轮询到该应用；周期 reconcile 最坏 3s+，
/// 应用侧裸视图窗口随之拉长。这里按 pid 定位进程后走与 reconcile 完全相同的
/// build_request + pre_register_host_policy 路径，只登记不挂载，单次开销毫秒级。
fn register_policy_for_pid_token(token: &str, config_version: u64) {
    let Some((package_name, pid)) = token
        .rsplit_once(':')
        .and_then(|(package, pid)| pid.parse::<i32>().ok().map(|pid| (package, pid)))
    else {
        log::warn!("register-policy token invalid token={}", token);
        return;
    };
    let proc = match list_app_processes()
        .unwrap_or_default()
        .into_iter()
        .find(|proc| proc.pid == pid && proc.package_name == package_name)
    {
        Some(proc) => proc,
        None => {
            // companion 在 specialize 早期就发 token，此时进程尚未 setArgV0，
            // /proc/<pid>/cmdline 还是 zygote——按 cmdline 匹配必然 miss（真机实测：
            // token 秒达时 100% 命中这条路径）。token 本身来自模块注入的可信通道，
            // 包名与 pid 语义以 token 为准，这里只从 status 复核 uid 归属即可。
            match read_process_status(pid) {
                Some((uid, _)) if uid >= ANDROID_APP_UID_START => AppProcess {
                    pid,
                    uid,
                    package_name: package_name.to_string(),
                    is_uninterruptible: false,
                },
                _ => {
                    log::debug!(
                        "register-policy process gone pkg={} pid={}",
                        package_name,
                        pid
                    );
                    return;
                }
            }
        }
    };
    if should_skip_process(&proc) {
        return;
    }
    let snapshot = SettingsHub::instance().get_daemon_reconcile_config_snapshot();
    let request = build_request(&proc, config_version, &snapshot);
    let outcome = crate::daemon_mount::pre_register_host_policy(&request);
    log::info!(
        "register-policy applied pkg={} pid={} outcome={:?} fingerprint={:016x}",
        request.package_name,
        request.pid,
        outcome,
        request.policy_fingerprint
    );
}

fn should_skip_process(proc: &AppProcess) -> bool {
    if proc.pid <= 0 || proc.uid < ANDROID_APP_UID_START {
        return true;
    }
    if proc.is_uninterruptible {
        log_uninterruptible_skip(proc);
        return true;
    }
    if platform::is_isolated_uid(proc.uid) {
        return true;
    }
    if policy::is_system_writer_package(&proc.package_name)
        || policy::is_shared_uid_process(proc.uid)
    {
        return true;
    }
    false
}

#[derive(Clone)]
struct AppProcess {
    pid: i32,
    uid: i32,
    package_name: String,
    is_uninterruptible: bool,
}

fn list_app_processes() -> io::Result<Vec<AppProcess>> {
    let mut processes = Vec::new();
    let registered = crate::mount_intent::registered_processes();
    let package_uids = match platform::packages::read_uids() {
        Ok(packages) => packages,
        Err(error) => {
            log::warn!(
                "package query unavailable during process scan error={}",
                error
            );
            return Err(error);
        }
    };
    let entries = std_fs::read_dir("/proc")?;

    for entry in entries.flatten() {
        let file_name = entry.file_name();
        // /proc 每轮都有数百个目录项，这里只借用文件名判断，不再为每个目录项分配 String。
        let name = file_name.as_encoded_bytes();
        if !name.iter().all(u8::is_ascii_digit) {
            continue;
        }
        let Ok(pid) = i32::from_ascii_bytes(name) else {
            continue;
        };
        // 先读 status 取 uid：/proc 中绝大多数是内核线程与系统进程。
        // MediaProvider 在部分 Android 版本启动时会先以系统 UID 建立进程，
        // 再切换到应用 UID；因此不能在读取 cmdline 前用应用 UID 门槛过滤，
        // 否则 daemon 会漏掉未安装 Java hook 的 Provider，无法触发自愈重启。
        let Some((uid, is_uninterruptible)) = read_process_status(pid) else {
            continue;
        };
        let package_name = read_process_package(pid)
            .filter(|package| {
                package_uids
                    .get(&uid)
                    .is_some_and(|names| names.contains(package))
            })
            .or_else(|| {
                let mut candidates = registered.iter().filter(|record| {
                    record.pid == pid
                        && record.matches(
                            uid,
                            platform::process_start_time_ticks(pid),
                            if package_uids
                                .get(&uid)
                                .is_some_and(|names| names.contains(&record.package))
                            {
                                uid
                            } else {
                                -1
                            },
                        )
                });
                let record = candidates.next()?;
                if candidates.next().is_some() {
                    return None;
                }
                // native 进程可能在登记后 fork；重载时重新拒绝共享视图。
                let _namespace = platform::mount_namespace::private_mount_namespace(pid)?;
                Some(record.package.clone())
            });
        let Some(package_name) = package_name else {
            continue;
        };
        if uid < ANDROID_APP_UID_START && !policy::is_media_provider_package(&package_name) {
            continue;
        }
        processes.push(AppProcess {
            pid,
            uid,
            package_name,
            is_uninterruptible,
        });
    }

    Ok(processes)
}

fn read_process_package(pid: i32) -> Option<String> {
    let data = std_fs::read(format!("/proc/{}/cmdline", pid)).ok()?;
    let first = data.split(|ch| *ch == 0).next()?;
    let raw = std::str::from_utf8(first).ok()?.trim();
    if raw.is_empty() || raw.starts_with('/') || !raw.contains('.') {
        return None;
    }
    let package = raw.split(':').next().unwrap_or(raw).trim();
    if package.is_empty() || !package.contains('.') {
        return None;
    }
    Some(package.to_string())
}

fn read_process_status(pid: i32) -> Option<(i32, bool)> {
    let status = std_fs::read_to_string(format!("/proc/{}/status", pid)).ok()?;
    let mut uid = None;
    let mut is_uninterruptible = false;
    let mut state_found = false;
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix("Uid:") {
            uid = rest.split_whitespace().next()?.parse::<i32>().ok();
        } else if let Some(state) = line.strip_prefix("State:") {
            is_uninterruptible = state.trim_start().starts_with('D');
            state_found = true;
        } else {
            continue;
        }
        // status 后续还有几十行内存与信号字段，两个字段都拿到后不必继续扫描。
        if uid.is_some() && state_found {
            break;
        }
    }
    uid.map(|uid| (uid, is_uninterruptible))
}

fn log_uninterruptible_skip(proc: &AppProcess) {
    let count = UNINTERRUPTIBLE_SKIP_LOG_COUNT.fetch_add(1, Ordering::Relaxed) + 1;
    if count <= 8 || count.is_multiple_of(UNINTERRUPTIBLE_SKIP_LOG_STEP) {
        // 该计数按日志节流统计全部被跳过的进程，不是单个进程被跳过的次数。
        log::warn!(
            "daemon skip uninterruptible process pid={} pkg={} skipped_total={}",
            proc.pid,
            proc.package_name,
            count
        );
    }
}
