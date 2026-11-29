pub const MODULE_DIR: &str = "/data/adb/modules/storage.redirect.x";
/// daemon 二进制与 pid 文件：companion 在软重启后自拉起 daemon 时使用，
/// 路径口径与 service.sh 的 start_srx_daemon 保持一致。
pub const DAEMON_BIN_FILE: &str = "/data/adb/modules/storage.redirect.x/bin/srx_daemon";
/// Companion 软重启自恢复的并发互斥锁，与 daemon 长持有的实例锁分开。
pub const DAEMON_RESPAWN_LOCK_FILE: &str = "/data/adb/storage.redirect.x/.srx_daemon_respawn.lock";
/// `fuse-bpf` 实际启用状态（开机/首次判定写入，0644 供伴生进程读取）。
pub const FUSE_BPF_STATE_FILE: &str = "/data/adb/modules/storage.redirect.x/logs/.fuse_bpf_state";
pub const MOUNT_STATE_DIR: &str = "/data/adb/modules/storage.redirect.x/tmp/mount_state";
pub const MOUNT_INTENT_DIR: &str = "/data/adb/modules/storage.redirect.x/tmp/mount_intent";
pub const REAL_STORAGE_TMP_DIR: &str = "/data/adb/modules/storage.redirect.x/tmp/real_storage";
/// 自有私有目录恢复专用的系统视图锚点根（`tmp/system_view/<user>`）。
///
/// 该锚点由应用命名空间内的 `/mnt/user/<user>/emulated` **整根** bind 而来，用于把
/// `Android/{data,media,obb}/<pkg>` 绑回系统 MediaProvider FUSE 视图（单一缓存层）。
/// 与 [`REAL_STORAGE_TMP_DIR`] 分开存放：后者的锚点语义是「存储根结构」
/// （`<anchor>/Android/...`），而整根 bind 之后还要多一层 `<user>`
/// （`<anchor>/<user>/Android/...`），两者混用会拼出错误路径。
pub const SYSTEM_VIEW_TMP_DIR: &str = "/data/adb/modules/storage.redirect.x/tmp/system_view";
/// MediaProvider FUSE 视图的**临时**挂载点目录。
///
/// 毒化 `-shm` 自愈需要经 MediaProvider 自己的视图删一遍文件（见
/// `fuse_redirect::media_view`）。该视图不长期存在：每次用到时由一个一次性子进程在自己的
/// 私有 mount namespace 里克隆当前一代的 MP 挂载到这里、删除、随即随进程消失，因此
/// 目录本身只是一块空地，磁盘上不会留下任何跨调用的挂载状态。
pub const FUSE_HOST_MEDIA_VIEW_DIR: &str =
    "/data/adb/modules/storage.redirect.x/tmp/fuse_host_media";
// quality-allow(lint-suppression): 该常量保留给外部挂载状态检查与兼容脚本使用。
#[allow(dead_code)]
pub const REAL_STORAGE_TMP_PREFIX: &str = "/data/adb/modules/storage.redirect.x/tmp/real_storage/";
pub const CONFIG_DIR: &str = "/data/adb/modules/storage.redirect.x/config";
pub const RUNTIME_DISABLE_FILE: &str = "/data/adb/modules/storage.redirect.x/.runtime_disabled";
/// 存在即整体关闭共享宿主 FUSE 会话（等价于把 `SRT_FUSE_HOST_ATTACH` 设成 `0`）。
///
/// 环境变量只有 daemon 及其 fork 的 worker 读得到，而设备上 daemon 由 `service.sh`
/// 直接拉起、没有注入环境变量的地方，因此现场排障实际需要一条落盘开关：创建本文件
/// 并重启 daemon 即可让模块彻底不建立宿主会话（应用全部回到 namespace bind），
/// 用来做「宿主是不是故障来源」的 A/B 归因。
pub const HOST_ATTACH_DISABLE_FILE: &str =
    "/data/adb/modules/storage.redirect.x/.disable_fuse_host";
pub const FUSE_PROBE_FILE: &str = "/data/adb/modules/storage.redirect.x/.fuse_probe";
/// 存在即禁用内核 FUSE passthrough（所有会话回退纯用户态读写）。
/// 用途：OEM 内核 passthrough 实现缺陷的 A/B 定位与逃生口——实测某 ColorOS 设备
/// 上 QQ 打开 chatpic 文件收到 EIO，嫌疑集中在 passthrough backing 路径。
pub const FUSE_PASSTHROUGH_DISABLE_FILE: &str =
    "/data/adb/modules/storage.redirect.x/.fuse_passthrough_disabled";
/// passthrough 探针结果快照（boot 绑定）：daemon 从宿主进程 root 只读检查请求用户的既有标记；
/// 只有核对宿主设备后重开或读取返回 EIO，才触发降级。
pub const FUSE_PASSTHROUGH_STATE_FILE: &str =
    "/data/adb/modules/storage.redirect.x/.fuse_passthrough_state";
/// daemon 写入、普通应用只读的 FUSE 能力快照。
pub const FUSE_CAPABILITY_FILE: &str = "/data/adb/modules/storage.redirect.x/.fuse_capability";
/// daemon 写入、companion（Zygisk companion 进程，与 daemon 无共享内存）只读的
/// 共享宿主会话快照：宿主身份 + 已登记 uid 集合，companion 据此跨进程发现会话并接入。
pub const FUSE_HOST_SNAPSHOT_FILE: &str =
    "/data/adb/modules/storage.redirect.x/tmp/fuse_host.snapshot";
pub const MEDIA_HOOK_DEFERRED_FILE: &str =
    "/data/adb/modules/storage.redirect.x/logs/.media_hook_deferred";
/// MediaProvider Java hook 安装结果的落盘记录。
///
/// 系统代写进程只输出 logcat、不写模块日志文件，而 MediaProvider 的
/// specialize 发生在测试流清空 logcat 之前，因此安装结果在事后排查时
/// 两边都取不到。追加 `.<pid>` 的文件供就绪判断读取；记录还包含 boot id 和进程启动时钟，
/// 无后缀文件保留最新诊断。
pub const MEDIA_HOOK_INSTALL_STATE_FILE: &str =
    "/data/adb/modules/storage.redirect.x/logs/.media_hook_install_state";
/// MediaProvider 进程内热重载请求与确认文件。
pub const MEDIA_PROVIDER_HOT_RELOAD_REQUEST_FILE: &str =
    "/data/adb/modules/storage.redirect.x/logs/.media_provider_hot_reload.request";
// quality-allow(lint-suppression): ack 由 daemon（bin 目标）代 MP 落盘，lib 目标仅共享编译该模块。
#[allow(dead_code)]
pub const MEDIA_PROVIDER_HOT_RELOAD_ACK_FILE: &str =
    "/data/adb/modules/storage.redirect.x/logs/.media_provider_hot_reload.ack";
pub const RECENT_SOURCE_HINT_FILE: &str =
    "/data/adb/modules/storage.redirect.x/logs/.recent_source_hint";
pub const RECENT_PATH_CALLER_HINT_FILE: &str =
    "/data/adb/modules/storage.redirect.x/logs/.recent_path_caller_hint";
pub const SYSTEM_WRITER_UIDS_FILE: &str =
    "/data/adb/modules/storage.redirect.x/config/system_writer_uids.list";
pub const LOG_DIR: &str = "/data/adb/modules/storage.redirect.x/logs";
/// daemon 单实例锁位于模块目录之外，避免模块升级替换目录时丢失锁语义。
// quality-allow(lint-suppression): 该路径由 daemon 二进制通过跨 crate 模块引用使用。
#[allow(dead_code)]
pub const DAEMON_INSTANCE_LOCK_FILE: &str = "/data/adb/storage.redirect.x/.srx_daemon.lock";
/// daemon pid 文件：由 daemon 在取得实例锁后自写（watchdog 拉起的新实例同样生效），
/// service.sh 的写入仅覆盖 daemon 启动前的窗口。
pub const DAEMON_PID_FILE: &str = "/data/adb/modules/storage.redirect.x/logs/.srx_daemon.pid";

pub const GLOBAL_CONFIG_FILE: &str = "/data/adb/modules/storage.redirect.x/config/global.json";
pub const APPS_CONFIG_DIR: &str = "/data/adb/modules/storage.redirect.x/config/apps";

/// 共享宿主 FUSE 会话的挂载点：放在模块私有目录下，不落在任何存储别名上，
/// 避免与应用命名空间发生传播耦合。
// quality-allow(lint-suppression): 引用方在宿主 spawn 路径，lib 目标仅共享编译该模块。
#[allow(dead_code)]
pub const FUSE_HOST_MOUNT_DIR: &str = "/data/adb/modules/storage.redirect.x/tmp/fuse_host";
/// 宿主子进程就绪阶段的取证文件。
// quality-allow(lint-suppression): 引用方在宿主 spawn 路径，lib 目标仅共享编译该模块。
#[allow(dead_code)]
pub const FUSE_HOST_STAGE_FILE: &str = "/data/adb/modules/storage.redirect.x/tmp/fuse_host.stage";
/// 宿主会话心跳文件：宿主进程每 2 秒原子覆写一行（waiting/最后完成时刻等），
/// daemon 侧外部 abort 兜底监控据此判定宿主内看门狗是否已失效。
// quality-allow(lint-suppression): 引用方在宿主 spawn 路径与 daemon 兜底监控，lib 目标仅共享编译。
#[allow(dead_code)]
pub const FUSE_HOST_HEARTBEAT_FILE: &str =
    "/data/adb/modules/storage.redirect.x/tmp/fuse_host.beat";

/// 停摆取证独立文件：不参与 running.log 轮转，冻结现场双写落此，超过 2 MiB 就地截断。
///
/// 挂载风暴期 running.log 每秒可产生数千行（gen4 冻结现场 3 秒 19684 行），会话
/// 启动期记录（含锚点建立结果）数分钟内即被轮出——归因被迫依赖推断。独立文件
/// 保证停摆取证与锚点状态变迁永远可回溯。
// quality-allow(lint-suppression): 引用方在宿主与 daemon 停摆取证路径，lib 目标仅共享编译。
#[allow(dead_code)]
pub const STALL_FORENSICS_LOG: &str =
    "/data/adb/modules/storage.redirect.x/logs/stall-forensics.log";

// quality-allow(lint-suppression): 引用方 log_daemon 仅由 daemon 二进制编译。
#[allow(dead_code)]
pub const RUNNING_LOG_FILE: &str = "/data/adb/modules/storage.redirect.x/logs/running.log";
/// daemon 主进程 panic 落盘文件。running.log 由 collector 进程按 socket 事件维护，
/// panic 钩子在 abort 前直接写独立文件，避免与 collector 的文件偏移竞争。
// quality-allow(lint-suppression): 引用方 daemon 仅由 daemon 二进制编译。
#[allow(dead_code)]
pub const DAEMON_PANIC_LOG: &str = "/data/adb/modules/storage.redirect.x/logs/daemon_panic.log";
// quality-allow(lint-suppression): 引用方 log_daemon 仅由 daemon 二进制编译。
#[allow(dead_code)]
pub const FILE_MONITOR_LOG_FILE: &str =
    "/data/adb/modules/storage.redirect.x/logs/file_monitor.log";

/// 模块目录之外的持久数据目录：模块管理器开机时先删旧模块目录再换新，
/// 升级敏感的累计数据必须放在这里才能跨升级保留。
// quality-allow(lint-suppression): 引用方 log_daemon 仅由 daemon 二进制编译。
#[allow(dead_code)]
pub const PERSISTENT_DATA_DIR: &str = "/data/adb/storage.redirect.x";
// quality-allow(lint-suppression): 引用方 log_daemon 仅由 daemon 二进制编译。
#[allow(dead_code)]
pub const STATS_FILE: &str = "/data/adb/storage.redirect.x/stats";
// quality-allow(lint-suppression): 引用方 log_daemon 仅由 daemon 二进制编译。
#[allow(dead_code)]
pub const STATS_TEMP_FILE: &str = "/data/adb/storage.redirect.x/.stats.tmp";
// quality-allow(lint-suppression): 引用方 log_daemon 仅由 daemon 二进制编译。
#[allow(dead_code)]
pub const STATS_RESET_ACK_FILE: &str = "/data/adb/storage.redirect.x/.stats.reset.ok";
/// 文件监视日志清理完成确认文件；由 daemon 原子写入，srxctl 等待对应令牌。
// quality-allow(lint-suppression): 引用方 log_daemon 仅由 daemon 二进制编译。
#[allow(dead_code)]
pub const MONITOR_CLEAR_ACK_FILE: &str = "/data/adb/storage.redirect.x/.file_monitor.clear.ok";

/// 过滤并归一化挂载点清单。
///
/// daemon 挂载与 companion 挂载都需要把挂载目标写入同一份状态文件格式，
/// 因此排序规则必须保持一致：先按路径长度降序，再按字典序降序，
/// 保证子目录排在父目录之前，卸载时可以从最深层开始，随后去重。
pub fn normalize_mount_targets(targets: &[String]) -> Vec<String> {
    let mut normalized: Vec<String> = targets
        .iter()
        .filter(|target| is_safe_mount_target(target))
        .cloned()
        .collect();
    normalized.sort_by(|a, b| b.len().cmp(&a.len()).then_with(|| b.cmp(a)));
    normalized.dedup();
    normalized
}

/// 判断挂载目标是否位于本模块允许操作的目录范围内。
///
/// 允许共享存储、挂载别名以及应用私有数据目录作为状态目标；
/// 系统根、伪文件系统和模块目录不作为可清理的映射目标，避免状态文件
/// 被污染后卸载到无关目录。
pub fn is_safe_mount_target(target: &str) -> bool {
    if target.is_empty() || target == "/" || target.contains('\0') {
        return false;
    }
    if !target.starts_with('/')
        || target
            .split('/')
            .any(|segment| segment == "." || segment == "..")
    {
        return false;
    }
    ["/proc", "/sys", "/dev", "/data/adb"]
        .iter()
        .all(|prefix| target != *prefix && !target.starts_with(&format!("{prefix}/")))
}

/// 把任意字符串转换为可安全用于文件名的形式。
///
/// 仅保留 ASCII 字母数字与 `.`、`_`、`-`，其余字符替换为 `_`，
/// 用于按包名生成挂载状态文件名。
pub fn sanitize_name(value: &str) -> String {
    value
        .chars()
        .map(|ch| {
            if ch.is_ascii_alphanumeric() || ch == '.' || ch == '_' || ch == '-' {
                ch
            } else {
                '_'
            }
        })
        .collect()
}
