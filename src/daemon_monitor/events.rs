use super::inotify::{cstring_path, last_errno};
use crate::config::SettingsHub;
use crate::monitor::{infer_public_path_package_name, infer_recent_path_caller_identity};
use crate::platform::paths;
use crate::redirect::policy;
use libc::{IN_ATTRIB, IN_CLOSE_WRITE, IN_DELETE, IN_MODIFY, IN_MOVED_FROM, IN_MOVED_TO, mode_t};
use std::os::unix::fs::MetadataExt;

const LOGCAT_OP_TAG: &str = "FileMonitorOp";
const ANDROID_APP_UID_START: i32 = 10000;
const MEDIA_RW_UID: u32 = 1023;
const MEDIA_RW_GID: u32 = 1023;
/// 共享公共目录被**后端**访问所需的最小能力位（属主/属组可读写进入；others 位不
/// 要求，应用看到的是 FUSE 合成属性），以及真缺位时追加的位（含 setgid）。
///
/// 只做"够不够用"的判定，不做归一：系统既有目录按 MediaProvider 语义可能是 `02773`、
/// `02771`，也可能是 `02770`，都覆盖这组位，一律不动。硬归一（例如把 `02770` 补成
/// `02771`）会在用户磁盘上留下模块痕迹。
const REQUIRED_PUBLIC_DIR_ACCESS_MODE: mode_t = crate::platform::fs::REAL_PUBLIC_DIR_MODE & 0o770;
const PUBLIC_DIR_REPAIR_MODE: mode_t = crate::platform::fs::REAL_PUBLIC_DIR_MODE & 0o2770;
const REDIRECT_BACKEND_DIR_REQUIRED_MODE: mode_t = 0o2773;
const PRIVATE_CHILD_DIR_REQUIRED_MODE: mode_t = 0o2751;
const PRIVATE_CHILD_FILE_REQUIRED_MODE: mode_t = 0o664;

pub(super) struct MonitorIdentity {
    pub(super) package_name: String,
    pub(super) identify_method: &'static str,
    pub(super) identify_reliability: &'static str,
    pub(super) correlation_id: String,
}

pub(super) struct MonitorEventPaths {
    pub(super) backend_path: String,
    pub(super) display_path: String,
    pub(super) from_path: String,
}

pub(super) fn should_skip_ambiguous_allowed_real_path_event(
    identity: &MonitorIdentity,
    source: &str,
    _display_path: &str,
    watch_package_name: &str,
) -> bool {
    if source != "allowed_real_path" {
        return false;
    }

    if is_media_provider_fallback_identity(identity) {
        return false;
    }

    if identity.identify_method == "public_path_package"
        || is_exact_provider_caller_identity(identity)
    {
        return false;
    }

    if should_keep_system_intermediate_owner_identity(identity, source, watch_package_name) {
        return false;
    }

    if identity.package_name != watch_package_name {
        return true;
    }

    !matches!(identity.identify_method, "owner_uid" | "path_owner")
}

pub(super) fn should_skip_ambiguous_read_only_path_event(
    identity: &MonitorIdentity,
    source: &str,
    watch_package_name: &str,
) -> bool {
    if source != "read_only_path" {
        return false;
    }

    if is_media_provider_fallback_identity(identity) {
        return false;
    }

    if identity.identify_method == "public_path_package"
        || is_exact_provider_caller_identity(identity)
    {
        return false;
    }

    if should_keep_system_intermediate_owner_identity(identity, source, watch_package_name) {
        return false;
    }

    if identity.package_name != watch_package_name {
        return true;
    }

    !matches!(identity.identify_method, "owner_uid" | "path_owner")
}

pub(super) fn should_skip_public_root_event_identity(
    identity: &MonitorIdentity,
    source: &str,
    watch_package_name: &str,
) -> bool {
    // fallback 身份（媒体提供器/系统 uid 反查不出的维护动作）在公共根链丢弃：
    // MP 打开互传目录这类自身维护动作不是「谁动了用户存储」的来源，显示出来
    // 只会与相邻已归属真实调用方的记录冲突（2026-12-05 ishtar：Mirror/MainCache）。
    // 与 emit_ebpf_observation 中间层"归属不出即丢弃"的语义对齐。
    // allowed_real_path / read_only_path 链不经过本函数，fallback 行为不变。
    if is_media_provider_fallback_identity(identity) {
        return true;
    }

    if identity.identify_method == "public_path_package"
        || is_exact_provider_caller_identity(identity)
    {
        return false;
    }

    if should_keep_system_intermediate_owner_identity(identity, source, watch_package_name) {
        return false;
    }

    source == "public_root"
        && !is_exact_provider_caller_identity(identity)
        && (identity.identify_method != "owner_uid" || identity.package_name != watch_package_name)
}

fn is_exact_provider_caller_identity(identity: &MonitorIdentity) -> bool {
    matches!(
        identity.identify_method,
        "provider_open" | "provider_mkdir" | "saf_provider"
    ) && identity.identify_reliability == "high"
        && !identity.correlation_id.is_empty()
}

/// FUSE 会话自举锚点的顶层路径判定：`/storage/emulated`、`/storage/emulated/<user>`、
/// `/storage/emulated/<user>/Android`。与解析层 `MonitorBootstrapDirPathRegex` 同源，
/// 仅作用于 mkdir 观察；请求侧与更深层路径不受影响。
fn is_fuse_session_bootstrap_mkdir(operation_name: &str, display_path: &str) -> bool {
    if operation_name != "mkdir" {
        return false;
    }
    let Some(rest) = display_path.strip_prefix("/storage/emulated") else {
        return false;
    };
    if rest.is_empty() {
        return true;
    }
    let Some(rest) = rest.strip_prefix('/') else {
        return false;
    };
    let (user, anchor) = match rest.split_once('/') {
        Some((user, anchor)) => (user, Some(anchor)),
        None => (rest, None),
    };
    !user.is_empty()
        && user.bytes().all(|byte| byte.is_ascii_digit())
        && anchor.is_none_or(|value| value == "Android")
}

/// 零副作用失败判定：kretprobe 带回的真实失败返回（ret=-errno）中，EEXIST /
/// ENOENT / ENOTDIR 三类环境性失败不产生任何文件系统变化；规则拒绝类
/// （EACCES/EPERM/EROFS）不在其列，记录语义保持不变。判据与管理端解析层
/// MonitorLogParser.kt 的 MonitorEnvironmentalFailureErrnos 同源（解析层兜
/// 发射层过滤上线前的旧日志），一致性由 .github/tests/test_monitor_errno_parity.py
/// 守卫，两侧必须同步修改。
fn is_zero_side_effect_ebpf_failure(ret: i32, ret_verified: bool) -> bool {
    ret_verified
        && ret < 0
        && matches!(
            ret.wrapping_neg(),
            libc::EEXIST | libc::ENOENT | libc::ENOTDIR
        )
}

/// eBPF 后端的观察记录入口：归属优先用调用者 uid 直接解析出的包名
/// （`identify_method=ebpf_uid`）；uid 落在媒体链路中间层（代写执行者）时走
/// 反查链归属真实请求方，归属不出则丢弃；uid 解析不出（root/系统进程）或
/// 共享 uid 组时，沿用与 inotify 完全一致的反查链（path_owner → 请求提示 →
/// owner_uid → 公共路径归属）；反查链也失败时按执行者身份记录（完整 cmdline
/// 优先，comm 兜底），不构造伪造包名。
// quality-allow(lint-suppression): 参数随真实结果与磁盘实据透传增长，打包重构波及面不抵收益。
#[allow(clippy::too_many_arguments)]
pub(super) fn emit_ebpf_observation(
    package_name: &str,
    display_path: &str,
    backend_path: &str,
    operation_name: &str,
    mask: u32,
    tgid: u32,
    uid: i32,
    ret: i32,
    ret_verified: bool,
) {
    // 总开关优先：inotify 侧在关闭监视时根本不建树，eBPF 也必须停笔，
    // 否则"关掉文件监控"之后日志还在长。
    if !SettingsHub::instance().is_file_monitor_enabled() {
        return;
    }
    // 与 inotify 路径共用同一套过滤器：否则 `excluded_operations`（如 `delete*`、
    // `rename*`）和 `excluded_paths`（如 `Android/data`）对 eBPF 记录不生效，
    // 用户会看到"明明过滤了却还是冒出来的记录"。
    if should_filter_display_path(display_path, operation_name) {
        return;
    }
    // 源侧清洗（2026-12-07 ishtar 实测 411 行监视记录中 86% 为噪音，用户拍板
    // 「不能只靠 UI 层过滤」）：
    // 1. FUSE 会话自举锚点——MediaProvider 每次 FUSE 会话 attach 都按标准 mkdirs
    //    自举 /storage/emulated、/<user>、/<user>/Android 三层，目标早已存在、
    //    不产生任何真实变化。监视记录只关心用户内容，锚点 mkdir 观察一律不落盘；
    //    请求侧（真实创建顶层目录）与更深层路径不受影响。解析层的同源过滤
    //    （MonitorBootstrapDirPathRegex）保留，兜住旧日志。
    // 2. 零副作用失败——kretprobe 带回真实返回（ret_verified=1）且 errno 属于
    //    环境性失败（EEXIST=目标已存在、ENOENT=父目录缺失、ENOTDIR=路径组件
    //    非目录）时，动作没有产生任何文件系统变化，逐条落盘只会污染记录。
    //    规则拒绝类 errno（EACCES/EPERM/EROFS）不受影响：只读规则与 scope 拒绝
    //    的记录语义保持不变；请求行（fuse_redirect 等）不走本链路，天然不受影响。
    if is_fuse_session_bootstrap_mkdir(operation_name, display_path)
        || is_zero_side_effect_ebpf_failure(ret, ret_verified)
    {
        return;
    }
    let identity = if package_name.is_empty() {
        let resolved = resolve_monitor_identity("", display_path, backend_path, "ebpf");
        if resolved.package_name.is_empty() {
            // 反查链也给不出包名（典型：root / 系统进程写公共路径）。此时不要丢弃：
            // 按执行者身份记录，与 inotify 对特权域的处置一致——记录语义是
            // 「谁做的、做了什么、哪个路径」，只是主键不是应用包名。
            // Android 的 /proc/<pid>/comm 只有进程名尾 15 字符（TASK_COMM_LEN=16 含
            // 结尾 NUL），直接当来源会显示成 "ndroid.systemui"、"rage.redirect.x"
            // 这类尾截形态；先读完整 cmdline 解析执行者身份，comm 只作最终兜底。
            // uid 过滤防 pid 复用：tgid 对应进程退出后被新进程占用时，
            // /proc 里读到的是别人的身份，不能冒充本次事件的执行者。
            // exe 路径优先：root 执行者（如文件管理器的 su 常驻子进程）cmdline
            // 只有工具短名（`mtio`），但 exe 落在发起应用数据目录下
            // （/data/user/0/bin.mt.plus/mtio），包形目录段才是真实发起应用。
            // uid 过滤防 pid 复用：tgid 进程的真实 uid 必须等于事件 uid，
            // 进程退出后被新进程占用时 /proc 里读到的是别人的身份。整条兜底链
            // （exe → cmdline → comm）都必须在该校验之内：comm 若放在校验之外，
            // 复用后的新进程名会以 executor/high 落盘，恰是本过滤要防的误归属。
            let executor = crate::platform::proc_identity::read_proc_uid(tgid as i32)
                .filter(|proc_uid| *proc_uid == uid)
                .and_then(|_| {
                    crate::platform::proc_identity::read_proc_exe_package(tgid as i32)
                        .or_else(|| {
                            crate::platform::proc_identity::read_proc_identity(tgid as i32)
                                .map(|(_, package)| package)
                        })
                        .filter(|package| !package.is_empty())
                        .or_else(|| {
                            std::fs::read_to_string(format!("/proc/{tgid}/comm"))
                                .ok()
                                .map(|text| text.trim().to_string())
                                .filter(|text| !text.is_empty())
                        })
                });
            let Some(package) = executor else {
                return;
            };
            // 模块自身组件（daemon / zygisk companion）初始化时建公共目录的动作
            // 不是「谁动了用户存储」的观察对象，记进监视页只会淹没真实记录。
            if package.contains("storage.redirect.x") || package == "srx_daemon" {
                return;
            }
            MonitorIdentity {
                package_name: package,
                identify_method: "executor",
                identify_reliability: "high",
                correlation_id: String::new(),
            }
        } else {
            resolved
        }
    } else if policy::is_attribution_intermediate_package(package_name) {
        // 中间层 uid（媒体提供器/外置存储桥接）是**代写执行者**，不是来源：
        // uid 直接命中的包名只说明谁动了磁盘，不说明谁发起。只走反查链归属
        // 相邻请求登记的真实调用方；反查链未命中即丢弃——绝不能落到
        // resolve_monitor_identity 的兜底链：owner_uid 反查的是 backend 文件
        // 属主（历史上谁创建的），不是本次代写的发起者，归属必与相邻
        // provider_open/caller 记录冲突（2026-12-05 ishtar：result_reason 同时
        // 归属 com.miui.daemon 与文件属主 com.miui.miservice）。丢弃后归属
        // 信息不丢——公共根 watch 链稍晚处理同一动作时会命中 hint 产出
        // provider_open 归属记录。媒体提供器自身维护动作（.thumbnails/.nomedia、
        // 打开互传目录）本就无请求提示，丢弃即第四轮"归属不出即丢弃"的本意。
        let resolved = resolve_recent_path_caller_identity(display_path, "ebpf");
        match resolved {
            Some(identity) if !identity.package_name.is_empty() => identity,
            _ => return,
        }
    } else {
        MonitorIdentity {
            package_name: package_name.to_string(),
            identify_method: "ebpf_uid",
            identify_reliability: "high",
            correlation_id: String::new(),
        }
    };
    let paths = MonitorEventPaths {
        backend_path: backend_path.to_string(),
        display_path: display_path.to_string(),
        from_path: display_path.to_string(),
    };
    emit_monitor_event(
        &identity,
        &paths,
        &identity.package_name,
        "ebpf",
        mask,
        operation_name,
        ret,
        ret_verified,
    );
}

// quality-allow(lint-suppression): 请求行与观察行共用落盘入口，参数为两链路字段的并集。
#[allow(clippy::too_many_arguments)]
pub(super) fn emit_monitor_event(
    identity: &MonitorIdentity,
    paths: &MonitorEventPaths,
    watch_package_name: &str,
    source: &str,
    mask: u32,
    operation_name: &str,
    ret: i32,
    ret_verified: bool,
) {
    if identity.package_name.is_empty() || paths.display_path.is_empty() {
        return;
    }

    let event_kind = if operation_name.starts_with("open") {
        "OPEN"
    } else if operation_name.starts_with("delete") {
        "DELETE"
    } else if operation_name.starts_with("rename") {
        "RENAME"
    } else if operation_name.starts_with("attrib") {
        "ATTRIB"
    } else {
        "CREATE"
    };
    // 短窗去重：同一物理写入会被多条 watch 链路（映射源 watch 与公共根 watch）
    // 各上报一条观察记录，backend 相同、from 不同；窗口内只保留首条。
    if crate::platform::paths::should_suppress_duplicate_monitor_record(
        "observation",
        event_kind,
        &paths.backend_path,
        identity.package_name.as_str(),
    ) {
        return;
    }
    // 结果字段：请求行/观察行共用同一套编码（成功 ret=<fd 或 0>、errno=0；
    // 失败 ret=-1、errno=<具体值>）。`ret_verified=1` 显式声明这两个值来自
    // 内核真实返回（kretprobe 配对探针，仅 mkdir/mkdirat）；缺省时仍是
    // 入口占位值，解析层据该字段决定结果可信与否，旧日志不受影响。
    // exists=：上报时刻对落盘路径的一次 stat 实据（仅 eBPF 观察行携带）。
    // eBPF 挂在系统调用层，「调用发生过」不等于「文件落下了」——解析层以该
    // 字段区分真实落地（exists=1）与探测空转（exists=0），未验证且实测无文件
    // 的行默认隐藏（用户拍板的磁盘实据判据）。事件驱动零轮询，挂在过滤后
    // 的低频 emit 路径上。
    // 时点差异（2026-12-06 模拟器实测）：mkdir/mkdirat 由 kretprobe 出口上报，
    // stat 是事后实据，exists=1 即「已落地」；open 系在入口上报（无返回探针，
    // 高频配对已否决），stat 是事前实况——即将创建的文件此刻还不存在，exists=0
    // 只说明「上报前无文件」，不代表不会落地。因此解析层可见性只采信
    // exists=1 与 ret_verified，exists=0 与字段缺失同为隐藏：真实落地的 open
    // 行会与同秒的 MP 请求行归并（可见），或被后续重开行为以 exists=1 再证。
    let exists_field = if source == "ebpf" && !paths.backend_path.is_empty() {
        format!(
            "|exists={}",
            i32::from(std::path::Path::new(&paths.backend_path).metadata().is_ok())
        )
    } else {
        String::new()
    };
    let result_fields = if ret_verified {
        if ret < 0 {
            format!("ret=-1|errno={}|ret_verified=1", -ret)
        } else {
            format!("ret={ret}|errno=0|ret_verified=1")
        }
    } else {
        "ret=0|errno=0".to_string()
    };
    let mut line = format!(
        "{}|{}|{}|{}|{}|field_encoding=percent|{}|identify_method={}|identify_reliability={}|event_role=observation|op={}|source={}|mask=0x{:x}|backend={}{}",
        crate::logging::monitor_timestamp(),
        identity.package_name,
        identity.package_name,
        event_kind,
        crate::platform::log_fields::encode(&paths.display_path),
        result_fields,
        identity.identify_method,
        identity.identify_reliability,
        operation_name,
        source,
        mask,
        crate::platform::log_fields::encode(&paths.backend_path),
        exists_field
    );
    if watch_package_name != identity.package_name {
        line.push_str("|watch_package=");
        line.push_str(watch_package_name);
    }
    if !identity.correlation_id.is_empty() {
        line.push_str("|correlation_id=");
        line.push_str(&identity.correlation_id);
    }
    line.push_str("|observer_package=srx_daemon");
    if !paths.from_path.is_empty() && paths.from_path != paths.display_path {
        line.push_str("|from=");
        line.push_str(&crate::platform::log_fields::encode(&paths.from_path));
    }
    log::info!(target: LOGCAT_OP_TAG, "{}", line);
}

pub(super) fn resolve_monitor_identity(
    watch_package_name: &str,
    display_path: &str,
    backend_path: &str,
    source: &str,
) -> MonitorIdentity {
    let owner = paths::extract_android_private_path_owner(display_path);
    if !owner.is_empty() {
        return MonitorIdentity {
            package_name: owner,
            identify_method: "path_owner",
            identify_reliability: "high",
            correlation_id: String::new(),
        };
    }

    if let Some(identity) = resolve_recent_path_caller_identity(display_path, source) {
        return identity;
    }

    if let Some(package_name) = resolve_package_by_owner_uid(backend_path) {
        if should_prefer_watch_package_for_system_writer_owner(source, &package_name) {
            return watch_package_identity(watch_package_name, "watch_package", "medium");
        }
        return MonitorIdentity {
            package_name,
            identify_method: "owner_uid",
            identify_reliability: "high",
            correlation_id: String::new(),
        };
    }

    let user_id = paths::extract_user_id_from_storage_path(display_path);
    if let Some(package_name) = infer_public_path_package_name(display_path, user_id) {
        return MonitorIdentity {
            package_name,
            identify_method: "public_path_package",
            identify_reliability: "high",
            correlation_id: String::new(),
        };
    }

    if should_use_media_provider_fallback_identity(source, backend_path) {
        return media_provider_fallback_identity();
    }

    watch_package_identity(watch_package_name, "daemon_inotify", "medium")
}

fn resolve_recent_path_caller_identity(
    display_path: &str,
    source: &str,
) -> Option<MonitorIdentity> {
    // "ebpf"：内核写盘动作与 FUSE 请求是同一动作的两面——MediaProvider 代写时
    // （uid 属于媒体链路中间层）靠这里把观察记录归属到相邻请求登记的真实调用方。
    if !matches!(
        source,
        "allowed_real_path" | "read_only_path" | "public_root" | "ebpf"
    ) {
        return None;
    }

    let user_id = paths::extract_user_id_from_storage_path(display_path);
    let identity = infer_recent_path_caller_identity(display_path, user_id)?;
    if identity.confidence != "high"
        || !matches!(
            identity.source,
            "provider_open" | "provider_mkdir" | "saf_provider"
        )
        || identity.package_name.is_empty()
        || policy::is_attribution_intermediate_package(&identity.package_name)
        || policy::is_system_writer_package(&identity.package_name)
    {
        return None;
    }

    Some(MonitorIdentity {
        package_name: identity.package_name,
        identify_method: identity.source,
        identify_reliability: identity.confidence,
        correlation_id: identity.correlation_id,
    })
}

fn watch_package_identity(
    watch_package_name: &str,
    identify_method: &'static str,
    identify_reliability: &'static str,
) -> MonitorIdentity {
    MonitorIdentity {
        package_name: watch_package_name.to_string(),
        identify_method,
        identify_reliability,
        correlation_id: String::new(),
    }
}

fn resolve_package_by_owner_uid(path: &str) -> Option<String> {
    let uid = std::fs::metadata(path).ok()?.uid().cast_signed();
    if uid < ANDROID_APP_UID_START {
        return None;
    }

    let mut packages = policy::get_packages_for_uid(uid);
    if packages.is_empty() {
        policy::refresh_shared_uid_cache();
        packages = policy::get_packages_for_uid(uid);
    }
    if packages.len() == 1 {
        packages.into_iter().next()
    } else {
        None
    }
}

fn should_use_media_provider_fallback_identity(source: &str, backend_path: &str) -> bool {
    if !matches!(
        source,
        "allowed_real_path" | "read_only_path" | "public_root"
    ) {
        return false;
    }

    let Ok(metadata) = std::fs::metadata(backend_path) else {
        return false;
    };
    let uid = metadata.uid();
    let gid = metadata.gid();
    uid < ANDROID_APP_UID_START as u32 || gid == MEDIA_RW_GID
}

fn media_provider_fallback_identity() -> MonitorIdentity {
    MonitorIdentity {
        package_name: policy::media_provider_record_package(),
        identify_method: "media_provider_fallback",
        identify_reliability: "fallback",
        correlation_id: String::new(),
    }
}

fn is_media_provider_fallback_identity(identity: &MonitorIdentity) -> bool {
    identity.identify_method == "media_provider_fallback"
        && policy::is_media_provider_package(&identity.package_name)
}

fn should_keep_system_intermediate_owner_identity(
    identity: &MonitorIdentity,
    source: &str,
    watch_package_name: &str,
) -> bool {
    matches!(
        source,
        "allowed_real_path" | "read_only_path" | "public_root"
    ) && identity.package_name != watch_package_name
        && matches!(identity.identify_method, "owner_uid" | "path_owner")
        && !policy::is_media_provider_package(&identity.package_name)
        && policy::is_attribution_intermediate_package(&identity.package_name)
}

pub(super) fn should_prefer_watch_package_for_system_writer_owner(
    source: &str,
    owner_package: &str,
) -> bool {
    matches!(source, "path_mapping" | "sandbox_path" | "redirect_root")
        && (policy::is_system_writer_package(owner_package)
            || policy::is_attribution_intermediate_package(owner_package))
}

pub(super) fn repair_monitored_backend_owner(
    source: &str,
    _watch_package_name: &str,
    display_path: &str,
    backend_path: &str,
) {
    if !crate::metadata_repair::enabled() {
        return;
    }
    // 私有树属主修复链已随根因修复（CE 窗口公共归一误判门控）移除：
    // 解锁后目录名明文可辨，MP 原生所有权管理即可维持私有树属主。
    if source == "public_owner" {
        repair_public_directory_owner(display_path, backend_path);
    }
}

fn repair_public_directory_owner(display_path: &str, backend_path: &str) {
    // 与周期扫描同源的 CE 防护：解锁窗口内的目录名是密文，任何公共归一都不执行。
    if !crate::daemon::media_ce_storage_ready() {
        return;
    }
    let normalized = paths::normalize(display_path);
    let user_id = paths::extract_user_id_from_storage_path(&normalized);
    if user_id < 0 {
        return;
    }
    let storage_root = paths::storage_user_root_for_user(user_id);
    let Some(relative) = paths::relative_child_path(&normalized, &storage_root) else {
        return;
    };
    if relative.is_empty() || is_android_app_private_relative_path(relative) {
        return;
    }
    let expected_backend = paths::storage_to_data_media_path(&normalized);
    if !paths::eq_ignore_case(&expected_backend, backend_path) {
        return;
    }

    let Some(c_path) = cstring_path(backend_path) else {
        return;
    };
    let mut st = std::mem::MaybeUninit::<libc::stat>::uninit();
    // SAFETY: c_path 以 NUL 结尾，st 指向可供 lstat 写入的存储空间。
    if unsafe { libc::lstat(c_path.as_ptr(), st.as_mut_ptr()) } != 0 {
        return;
    }
    // SAFETY: lstat 已成功返回并完整初始化 stat 值。
    let st = unsafe { st.assume_init() };
    if st.st_mode & libc::S_IFMT as mode_t != libc::S_IFDIR as mode_t {
        return;
    }

    if st.st_uid != MEDIA_RW_UID || st.st_gid != MEDIA_RW_GID {
        // 原生属主放行：标准公共目录由 MediaProvider 首次挂卷时以自身 uid 直接建在
        // 后端，组经父目录 setgid 继承为 media_rw（2026-12-04 全新 wipe-data A15
        // 实测 10152:1023 2770；经 FUSE 的目录创建同样落在 MP uid）。这一状态是
        // 原生结果而非漂移，不再强制归一到 media_rw——eBPF 接管后公共归一链不
        // 运行，回退路径必须与其语义一致，否则同一台设备在两种后端下表现分裂。
        let native_mp_owner = st.st_gid == MEDIA_RW_GID
            && policy::get_media_provider_uid_in_user(user_id) == st.st_uid.cast_signed();
        if !native_mp_owner {
            // SAFETY: c_path 在调用期间保持有效，并指向已验证的公共目录。
            let ret = unsafe { libc::lchown(c_path.as_ptr(), MEDIA_RW_UID, MEDIA_RW_GID) };
            if ret != 0 {
                log::warn!(
                    "daemon public owner fix failed path={} errno={}",
                    backend_path,
                    last_errno()
                );
                return;
            }
            log::info!("daemon public owner fix path={}", backend_path);
        }
    }

    let current_mode = st.st_mode & 0o7777;
    if current_mode & REQUIRED_PUBLIC_DIR_ACCESS_MODE != REQUIRED_PUBLIC_DIR_ACCESS_MODE {
        let fixed_mode = current_mode | PUBLIC_DIR_REPAIR_MODE;
        // SAFETY: c_path 在调用期间保持有效，并指向已验证的公共目录；chmod 只改权限位，
        // 不改变文件内容与归属，失败通过返回值报告。
        let ret = unsafe { libc::chmod(c_path.as_ptr(), fixed_mode) };
        if ret != 0 {
            log::warn!(
                "daemon public chmod fix failed path={} errno={}",
                backend_path,
                last_errno()
            );
        } else {
            log::info!(
                "daemon public chmod fix path={} mode={:o} fixed={:o}",
                backend_path,
                current_mode,
                fixed_mode
            );
        }
    }
}

fn is_android_app_private_relative_path(relative: &str) -> bool {
    let mut parts = relative.split('/').filter(|part| !part.is_empty());
    parts.next() == Some("Android") && matches!(parts.next(), Some("data" | "media" | "obb"))
}

pub(super) fn path_is_same_or_child(path: &str, root: &str) -> bool {
    paths::is_same_or_child(path, root)
}

pub(super) fn should_filter_display_path(path: &str, operation_name: &str) -> bool {
    paths::is_filtered_media_provider_path(path)
        || SettingsHub::instance().should_filter_monitor_record(path, operation_name)
}

pub(super) fn monitor_operation_from_mask(mask: u32) -> &'static str {
    if (mask & (IN_MOVED_TO | IN_MOVED_FROM)) != 0 {
        "rename"
    } else if (mask & IN_DELETE) != 0 {
        "delete"
    } else if (mask & IN_ATTRIB) != 0 {
        "attrib"
    } else if (mask & (IN_MODIFY | IN_CLOSE_WRITE)) != 0 {
        "open:write"
    } else {
        "inotify"
    }
}
