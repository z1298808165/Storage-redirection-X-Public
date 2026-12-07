use super::hint_file::{
    is_valid_package_name, normalize_hint_confidence, normalize_path_hint_op_filter,
    normalize_path_hint_source, read_hint_file, read_path_hint_file, write_hint_file,
    write_path_hint_file,
};
use crate::platform::{self, paths};
use crate::redirect::policy;
use std::collections::{HashSet, VecDeque};
use std::sync::{
    LazyLock, Mutex,
    atomic::{AtomicU64, Ordering},
};

const RECENT_PRIVATE_OWNER_HINT_WINDOW_MS: i64 = 30_000;
const RECENT_PRIVATE_CALLER_HINT_WINDOW_MS: i64 = 300_000;
const RECENT_PRIVATE_TOKEN_HINT_WINDOW_MS: i64 = 300_000;
const RECENT_PATH_CALLER_HINT_WINDOW_MS: i64 = 30_000;
const RECENT_PUBLIC_PATH_PACKAGE_ALIAS_WINDOW_MS: i64 = 120_000;
const MAX_RECENT_PRIVATE_OWNER_HINTS: usize = 8;
const MAX_RECENT_PATH_CALLER_HINTS: usize = 16;
const ANDROID_APP_UID_START: i32 = 10_000;
const MAX_PROC_PACKAGE_CANDIDATES: usize = 512;

#[derive(Clone, Debug)]
pub(super) struct PrivateOwnerHint {
    pub(super) user_id: i32,
    pub(super) updated_ms: i64,
    pub(super) owner_package: String,
    pub(super) package_name: String,
    pub(super) caller_uid: i32,
    pub(super) tokens: Vec<String>,
    pub(super) source: &'static str,
    pub(super) confidence: &'static str,
}

#[derive(Clone, Debug)]
pub(super) struct PathCallerHint {
    pub(super) user_id: i32,
    pub(super) updated_ms: i64,
    pub(super) package_name: String,
    pub(super) path: String,
    pub(super) source: &'static str,
    pub(super) confidence: &'static str,
    pub(super) op_filter: &'static str,
    pub(super) correlation_id: String,
}

static RECENT_PRIVATE_OWNER_HINT: LazyLock<Mutex<VecDeque<PrivateOwnerHint>>> =
    LazyLock::new(|| Mutex::new(VecDeque::new()));
static RECENT_PATH_CALLER_HINT: LazyLock<Mutex<VecDeque<PathCallerHint>>> =
    LazyLock::new(|| Mutex::new(VecDeque::new()));
static NEXT_PATH_CORRELATION_ID: AtomicU64 = AtomicU64::new(1);

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct RecentPrivateOwnerIdentity {
    pub(crate) package_name: String,
    pub(crate) source: &'static str,
    pub(crate) confidence: &'static str,
    pub(crate) correlation_id: String,
}

struct PrivatePathHintRequest<'a> {
    normalized_path: &'a str,
    affinity_owner_package: &'a str,
    package_name: &'a str,
    user_id: i32,
    source: &'static str,
    confidence: &'static str,
    caller_uid: i32,
    persist: bool,
}

pub(crate) fn remember_private_path_owner_hint(
    normalized_path: &str,
    package_name: &str,
    user_id: i32,
) {
    remember_private_path_hint(
        normalized_path,
        package_name,
        package_name,
        user_id,
        "recent_private_owner",
        "medium",
        -1,
    );
}

pub(crate) fn remember_private_path_caller_hint(
    normalized_path: &str,
    owner_package: &str,
    caller_package: &str,
    caller_uid: i32,
    user_id: i32,
) {
    if caller_uid < ANDROID_APP_UID_START || platform::user_id_from_uid(caller_uid) != user_id {
        return;
    }

    remember_private_path_hint(
        normalized_path,
        owner_package,
        caller_package,
        user_id,
        "recent_private_caller",
        "medium",
        caller_uid,
    );
}

pub(crate) fn remember_private_path_caller_hint_in_memory(
    normalized_path: &str,
    owner_package: &str,
    caller_package: &str,
    caller_uid: i32,
    user_id: i32,
) {
    if caller_uid < ANDROID_APP_UID_START || platform::user_id_from_uid(caller_uid) != user_id {
        return;
    }

    remember_private_path_hint_inner(PrivatePathHintRequest {
        normalized_path,
        affinity_owner_package: owner_package,
        package_name: caller_package,
        user_id,
        source: "recent_private_caller",
        confidence: "medium",
        caller_uid,
        persist: false,
    });
}

pub(crate) fn remember_private_path_caller_uid_hint_in_memory(
    normalized_path: &str,
    owner_package: &str,
    caller_uid: i32,
    user_id: i32,
) {
    if caller_uid < ANDROID_APP_UID_START || platform::user_id_from_uid(caller_uid) != user_id {
        return;
    }

    remember_private_path_hint_inner(PrivatePathHintRequest {
        normalized_path,
        affinity_owner_package: owner_package,
        package_name: "",
        user_id,
        source: "recent_private_caller",
        confidence: "medium",
        caller_uid,
        persist: false,
    });
}

fn remember_private_path_hint(
    normalized_path: &str,
    affinity_owner_package: &str,
    package_name: &str,
    user_id: i32,
    source: &'static str,
    confidence: &'static str,
    caller_uid: i32,
) {
    remember_private_path_hint_inner(PrivatePathHintRequest {
        normalized_path,
        affinity_owner_package,
        package_name,
        user_id,
        source,
        confidence,
        caller_uid,
        persist: true,
    });
}

fn remember_private_path_hint_inner(request: PrivatePathHintRequest<'_>) {
    if super::is_caller_attribution_stopped() {
        return;
    }
    let has_package_name = is_valid_package_name(request.package_name);
    let has_caller_uid = request.source == "recent_private_caller"
        && request.caller_uid >= ANDROID_APP_UID_START
        && platform::user_id_from_uid(request.caller_uid) == request.user_id;
    if request.user_id < 0
        || request.normalized_path.is_empty()
        || !is_valid_package_name(request.affinity_owner_package)
        || (!has_package_name && !has_caller_uid)
    {
        return;
    }

    let affinity_text =
        private_owner_affinity_text(request.normalized_path, request.affinity_owner_package);
    let tokens = extract_affinity_tokens(&affinity_text);
    if tokens.is_empty() {
        return;
    }

    let hint = PrivateOwnerHint {
        user_id: request.user_id,
        updated_ms: paths::monotonic_ms(),
        owner_package: request.affinity_owner_package.to_string(),
        package_name: request.package_name.to_string(),
        caller_uid: request.caller_uid,
        tokens,
        source: request.source,
        confidence: request.confidence,
    };

    let hints_to_write = RECENT_PRIVATE_OWNER_HINT.lock().map_or_else(
        |_| {
            if request.persist {
                Some(vec![hint.clone()])
            } else {
                None
            }
        },
        |mut hints| {
            remember_hint_locked(&mut hints, hint.clone());
            request
                .persist
                .then(|| hints.iter().cloned().collect::<Vec<_>>())
        },
    );
    if let Some(hints_to_write) = hints_to_write {
        write_hint_file(&hints_to_write);
    }
}

pub(crate) fn infer_recent_private_owner_identity(
    normalized_path: &str,
    user_id: i32,
) -> Option<RecentPrivateOwnerIdentity> {
    if user_id < 0 || !is_public_download_path(normalized_path) {
        return None;
    }

    let path_tokens = extract_affinity_tokens(normalized_path);
    if path_tokens.is_empty() {
        return None;
    }

    let persisted_hints = read_hint_file();
    let recent_hints = RECENT_PRIVATE_OWNER_HINT
        .lock()
        .ok()
        .map_or_default(|hints| hints.iter().cloned().collect::<Vec<_>>());
    infer_from_hints(
        recent_hints.iter().chain(persisted_hints.iter()),
        user_id,
        &path_tokens,
    )
}

pub(crate) fn remember_public_path_caller_hint(
    normalized_path: &str,
    package_name: &str,
    caller_uid: i32,
    source: &'static str,
    confidence: &'static str,
) -> String {
    remember_public_path_caller_hint_with_op_filter(
        normalized_path,
        package_name,
        caller_uid,
        source,
        confidence,
        "provider_open",
        "",
    )
}

pub(crate) fn remember_public_path_caller_hint_with_op_filter(
    normalized_path: &str,
    package_name: &str,
    caller_uid: i32,
    source: &'static str,
    confidence: &'static str,
    op_filter: &str,
    correlation_id: &str,
) -> String {
    // 系统 uid（platform 1000 等）的公共目录操作同样登记归属：uid 属于大型
    // 共享组时具体包名已由 caller pid 归因得出，这里只要求 uid 有效；user_id
    // 一致性检查（uid/100000）对系统 uid 同样成立。
    if super::is_caller_attribution_stopped()
        || caller_uid < 0
        || matches!(caller_uid, 0 | 2000)
        || !is_valid_package_name(package_name)
        || normalize_path_hint_source(source).is_none()
        || normalize_hint_confidence(confidence).is_none()
    {
        return String::new();
    }
    let user_id = paths::extract_user_id_from_storage_path(normalized_path);
    if user_id < 0 || platform::user_id_from_uid(caller_uid) != user_id {
        return String::new();
    }
    if !is_public_storage_hint_path(normalized_path, user_id) {
        return String::new();
    }
    let Some(op_filter) = normalize_path_hint_op_filter(op_filter) else {
        return String::new();
    };
    let correlation_id = if correlation_id.is_empty() {
        new_path_correlation_id()
    } else {
        correlation_id.to_string()
    };

    let updated_ms = paths::monotonic_ms();
    let hint = PathCallerHint {
        user_id,
        updated_ms,
        package_name: package_name.to_string(),
        path: normalized_path.to_string(),
        source,
        confidence,
        op_filter,
        correlation_id: correlation_id.clone(),
    };
    // 只登记调用方实际访问过的完整路径。
    // 不把 `.gs/<包名>/...` 的证据向上投射到同级 `.gs` 或 `.gs_fs0`：
    // 同一父目录下可能同时存在多个应用的隐藏子目录，向上投射会制造错误归因。
    publish_path_hint(hint);
    correlation_id
}

fn publish_path_hint(hint: PathCallerHint) {
    static PUBLISH: Mutex<()> = Mutex::new(());
    let _writer = PUBLISH.lock().unwrap_or_else(|err| err.into_inner());
    let snapshot = {
        let mut hints = RECENT_PATH_CALLER_HINT
            .lock()
            .unwrap_or_else(|err| err.into_inner());
        remember_path_hint_locked(&mut hints, hint);
        hints.iter().cloned().collect::<Vec<_>>()
    };
    write_path_hint_file(&snapshot);
}

pub(crate) fn new_path_correlation_id() -> String {
    let sequence = NEXT_PATH_CORRELATION_ID.fetch_add(1, Ordering::Relaxed);
    format!("p{}-{}", paths::monotonic_ms(), sequence)
}

pub(crate) fn remember_saf_path_caller_hint(
    normalized_path: &str,
    package_name: &str,
    caller_uid: i32,
    source: &'static str,
    confidence: &'static str,
    op_filter: &str,
) -> String {
    if caller_uid < ANDROID_APP_UID_START
        || !is_valid_package_name(package_name)
        || normalize_path_hint_source(source) != Some("saf_provider")
        || normalize_hint_confidence(confidence).is_none()
    {
        return String::new();
    }
    let user_id = paths::extract_user_id_from_storage_path(normalized_path);
    if user_id < 0 || platform::user_id_from_uid(caller_uid) != user_id {
        return String::new();
    }
    if !is_public_storage_hint_path(normalized_path, user_id) {
        return String::new();
    }
    let Some(op_filter) = normalize_path_hint_op_filter(op_filter) else {
        return String::new();
    };

    let correlation_id = new_path_correlation_id();
    let hint = PathCallerHint {
        user_id,
        updated_ms: paths::monotonic_ms(),
        package_name: package_name.to_string(),
        path: normalized_path.to_string(),
        source,
        confidence,
        op_filter,
        correlation_id: correlation_id.clone(),
    };

    publish_path_hint(hint);
    correlation_id
}

pub(crate) fn infer_recent_path_caller_identity(
    normalized_path: &str,
    user_id: i32,
) -> Option<RecentPrivateOwnerIdentity> {
    if user_id < 0 || !is_public_storage_hint_path(normalized_path, user_id) {
        return None;
    }

    let persisted_hints = read_path_hint_file();
    let recent_hints = RECENT_PATH_CALLER_HINT
        .lock()
        .ok()
        .map_or_default(|hints| hints.iter().cloned().collect::<Vec<_>>());
    infer_from_path_hints(
        recent_hints.iter().chain(persisted_hints.iter()),
        user_id,
        normalized_path,
        false,
    )
}

pub(crate) fn infer_recent_saf_caller_identity(
    normalized_path: &str,
    user_id: i32,
) -> Option<RecentPrivateOwnerIdentity> {
    if user_id < 0 || !is_public_storage_hint_path(normalized_path, user_id) {
        return None;
    }

    let persisted_hints = read_path_hint_file();
    let recent_hints = RECENT_PATH_CALLER_HINT
        .lock()
        .ok()
        .map_or_default(|hints| hints.iter().cloned().collect::<Vec<_>>());
    infer_from_path_hints(
        recent_hints.iter().chain(persisted_hints.iter()),
        user_id,
        normalized_path,
        true,
    )
}

/// 观察记录相对请求记录的抑制窗口。
///
/// 请求侧（MediaProvider 进程）写台账时会同步登记 path hint；daemon 的 inotify
/// 观察事件如果命中窗口内的同路径写请求 hint，说明请求台账已经记录过这次写入，
/// 再发一条观察记录只会让同一次操作在监视记录里出现两条。窗口需覆盖「mkdir/open
/// 先于 inotify 回调送达」的毫秒级时差与下载器批量打开的小幅延迟，但应明显短于
/// hint 归因窗口（30s），避免把明显晚于请求的独立写入也一并吞掉。
// quality-allow(lint-suppression): 消费方 daemon_monitor 仅被 bin #[path] 再编译，
// lib 视角本组判定为死代码（两侧编译差异，非真实残留）。
#[allow(dead_code)]
const RECENT_REQUEST_RECORD_WINDOW_MS: i64 = 10_000;

/// 判断路径是否存在窗口内的请求侧写记录（mkdir / 创建或写入类 provider open /
/// 选择器确认的 saf_select，见 [`is_write_request_hint_op_filter`]）。
///
/// 同时查内存 hint 队列与持久化 hint 文件：hint 登记方（daemon 日志线程）先更新
/// 内存队列再落盘文件，监视线程处理 inotify 事件时查内存可以消除「请求行已送达
/// 而 hint 文件尚未写完」的毫秒级竞态——该竞态会让首批观察 CREATE 抢在抑制生效
/// 前漏出。文件查询仍保留，覆盖跨进程写入方（兜底直写）。`updated_ms` 取自系统
/// 级 CLOCK_MONOTONIC，跨进程可比。`provider_open:read` 与只读查询不算写请求，
/// 不抑制观察记录。
// quality-allow(lint-suppression): 消费方 daemon_monitor 仅被 bin #[path] 再编译，
// lib 视角死代码（与上方常量同组，两侧编译差异）。
#[allow(dead_code)]
pub(crate) fn has_recent_public_path_request(normalized_path: &str, user_id: i32) -> bool {
    if user_id < 0 || !is_public_storage_hint_path(normalized_path, user_id) {
        return false;
    }
    let now_ms = paths::monotonic_ms();
    if RECENT_PATH_CALLER_HINT.lock().is_ok_and(|hints| {
        hints
            .iter()
            .any(|hint| is_recent_write_request_hint(hint, user_id, normalized_path, now_ms))
    }) {
        return true;
    }
    read_path_hint_file()
        .iter()
        .any(|hint| is_recent_write_request_hint(hint, user_id, normalized_path, now_ms))
}

// quality-allow(lint-suppression): 与 has_recent_public_path_request 同组，仅 bin 侧 daemon_monitor 消费。
#[allow(dead_code)]
fn is_recent_write_request_hint(
    hint: &PathCallerHint,
    user_id: i32,
    normalized_path: &str,
    now_ms: i64,
) -> bool {
    hint.user_id == user_id
        && hint.path == normalized_path
        && is_write_request_hint_op_filter(hint.op_filter)
        && (0..=RECENT_REQUEST_RECORD_WINDOW_MS).contains(&now_ms.saturating_sub(hint.updated_ms))
}

/// 写请求的 op_filter 形态：命中即视为「这次写入已经有请求侧台账」。
///
/// `saf_select` 单独列入的原因：SAF 保存流程里，选择器确认目标路径的那一刻是
/// **写入之前唯一可知的信号**——此时 MediaProvider 侧还没有任何请求行（create/open
/// 要等应用真正落笔才出现，而且往往是 `caller_pid`/medium 可靠度，过不了日志守护
/// 侧 `can_register_request_path_hint` 的 high 门槛登不上 hint）。2026-12-07 真机实录：
/// documentsui 的 SELECT 行登记了 `saf_select` hint，同秒到达的 eBPF 观察行因为找不到
/// 写形态 hint 而多发一条，直到约 1 秒后中间层代写请求行才补上 `provider_open:write`
/// （已超出 250ms 驻留窗）。
///
/// 安全性：公共目录的写入必经 MediaProvider 的 FUSE，所以被抑制的观察行不会丢记录——
/// 同一路径的写入一定对应一条请求行（哪怕是 medium 可靠度的 create-open）。
// quality-allow(lint-suppression): 与 has_recent_public_path_request 同组，仅 bin 侧 daemon_monitor 消费。
#[allow(dead_code)]
fn is_write_request_hint_op_filter(op_filter: &str) -> bool {
    matches!(
        op_filter,
        "mkdir" | "provider_open" | "provider_open:create" | "provider_open:write" | "saf_select"
    )
}

pub(crate) fn infer_public_path_token_identity(
    normalized_path: &str,
    user_id: i32,
) -> Option<RecentPrivateOwnerIdentity> {
    if user_id < 0 || !is_public_download_path(normalized_path) {
        return None;
    }

    let path_tokens = extract_affinity_tokens(normalized_path);
    if path_tokens.is_empty() {
        return None;
    }

    let mut packages = policy::get_all_package_names();
    if packages.is_empty() {
        policy::refresh_shared_uid_cache();
        packages = policy::get_all_package_names();
    }
    best_public_path_token_package(packages, &path_tokens, user_id)
        .or_else(|| infer_running_package_by_public_path_tokens(&path_tokens, user_id))
        .map(|package_name| RecentPrivateOwnerIdentity {
            package_name,
            source: "public_path_token",
            confidence: "medium",
            correlation_id: String::new(),
        })
}

/// 从公开存储中的隐藏目录层级提取应用包名。
///
/// 部分媒体选择流程会把真实应用名保留在 `.gs/<package>/...` 层级，
/// 但最终由 MediaProvider 在公开目录创建或观察 `.gs`、`.gs_fs0` 节点。
/// 只有在包名格式有效且 UID 属于同一 Android 用户时才接受该线索，
/// 避免把任意路径片段当成调用方。
pub(crate) fn infer_public_path_package_name(
    normalized_path: &str,
    user_id: i32,
) -> Option<String> {
    if user_id < 0 || !is_public_storage_hint_path(normalized_path, user_id) {
        return None;
    }

    let storage_root = paths::storage_user_root_for_user(user_id);
    let relative = paths::relative_child_path(normalized_path, &storage_root)?;
    let mut matches = relative
        .split('/')
        .filter(|component| !component.is_empty())
        .map_windows(|&[parent, package]| {
            (parent == ".gs" && is_valid_public_path_package(package, user_id))
                .then(|| package.to_owned())
        })
        .flatten()
        .collect::<Vec<_>>();
    matches.sort();
    matches.dedup();
    (matches.len() == 1).then(|| matches.remove(0))
}

fn remember_hint_locked(hints: &mut VecDeque<PrivateOwnerHint>, hint: PrivateOwnerHint) {
    hints.retain(|existing| {
        !(existing.user_id == hint.user_id
            && existing.owner_package == hint.owner_package
            && existing.package_name == hint.package_name
            && existing.caller_uid == hint.caller_uid
            && existing.source == hint.source
            && existing.tokens == hint.tokens)
    });
    hints.push_back(hint);
    let now_ms = paths::monotonic_ms();
    hints.retain(|existing| {
        (0..=private_hint_window_ms(existing)).contains(&now_ms.saturating_sub(existing.updated_ms))
    });
    while hints.len() > MAX_RECENT_PRIVATE_OWNER_HINTS {
        hints.pop_front();
    }
}

fn remember_path_hint_locked(hints: &mut VecDeque<PathCallerHint>, hint: PathCallerHint) {
    hints.retain(|existing| {
        !(existing.user_id == hint.user_id
            && existing.package_name == hint.package_name
            && existing.source == hint.source
            && existing.path == hint.path
            && existing.op_filter == hint.op_filter)
    });
    hints.push_back(hint);
    let now_ms = paths::monotonic_ms();
    hints.retain(|existing| {
        (0..=path_caller_hint_window_ms(existing))
            .contains(&now_ms.saturating_sub(existing.updated_ms))
    });
    while hints.len() > MAX_RECENT_PATH_CALLER_HINTS {
        hints.pop_front();
    }
}

fn infer_from_hints<'a>(
    hints: impl Iterator<Item = &'a PrivateOwnerHint>,
    user_id: i32,
    path_tokens: &[String],
) -> Option<RecentPrivateOwnerIdentity> {
    let now_ms = paths::monotonic_ms();
    let mut snapshot = PackageInferenceSnapshot::default();
    hints
        .filter_map(|hint| {
            resolve_matching_hint(hint, user_id, path_tokens, now_ms, &mut snapshot)
                .map(|package_name| (hint, package_name))
        })
        .max_by(|(left, _), (right, _)| {
            hint_rank(left)
                .cmp(&hint_rank(right))
                .then_with(|| left.updated_ms.cmp(&right.updated_ms))
        })
        .map(|(hint, package_name)| {
            let (source, confidence) =
                if hint.source == "recent_private_owner" && package_name != hint.package_name {
                    ("recent_private_token", "medium")
                } else {
                    (hint.source, hint.confidence)
                };
            RecentPrivateOwnerIdentity {
                package_name,
                source,
                confidence,
                correlation_id: String::new(),
            }
        })
}

fn infer_from_path_hints<'a>(
    hints: impl Iterator<Item = &'a PathCallerHint>,
    user_id: i32,
    normalized_path: &str,
    saf_only: bool,
) -> Option<RecentPrivateOwnerIdentity> {
    let now_ms = paths::monotonic_ms();
    let matching = hints
        .filter(|hint| !saf_only || hint.source == "saf_provider")
        .filter(|hint| path_hint_matches(hint, user_id, normalized_path, now_ms))
        .collect::<Vec<_>>();
    let package_name = matching.first()?.package_name.as_str();
    if matching
        .iter()
        .any(|hint| hint.package_name != package_name)
    {
        return None;
    }
    matching
        .into_iter()
        .max_by(|left, right| {
            path_hint_rank(left)
                .cmp(&path_hint_rank(right))
                .then_with(|| left.updated_ms.cmp(&right.updated_ms))
        })
        .map(|hint| RecentPrivateOwnerIdentity {
            package_name: hint.package_name.clone(),
            source: hint.source,
            confidence: hint.confidence,
            correlation_id: hint.correlation_id.clone(),
        })
}

#[derive(Default)]
struct PackageInferenceSnapshot {
    configured_packages: Option<Vec<String>>,
    running_packages: Option<Vec<String>>,
    shared_uid_cache_refreshed: bool,
}

fn resolve_matching_hint(
    hint: &PrivateOwnerHint,
    user_id: i32,
    path_tokens: &[String],
    now_ms: i64,
    snapshot: &mut PackageInferenceSnapshot,
) -> Option<String> {
    if hint.user_id != user_id || !has_token_overlap(&hint.tokens, path_tokens) {
        return None;
    }
    let token_package = infer_package_by_private_path_tokens(hint, path_tokens, snapshot);
    let age_ms = now_ms.saturating_sub(hint.updated_ms);
    let max_age_ms = if token_package.is_some() {
        RECENT_PRIVATE_TOKEN_HINT_WINDOW_MS
    } else {
        private_hint_window_ms(hint)
    };
    if !(0..=max_age_ms).contains(&age_ms) {
        return None;
    }
    resolve_hint_package(hint, snapshot).or(token_package)
}

fn private_hint_window_ms(hint: &PrivateOwnerHint) -> i64 {
    if hint.source == "recent_private_caller" {
        RECENT_PRIVATE_CALLER_HINT_WINDOW_MS
    } else {
        RECENT_PRIVATE_OWNER_HINT_WINDOW_MS
    }
}

fn resolve_hint_package(
    hint: &PrivateOwnerHint,
    snapshot: &mut PackageInferenceSnapshot,
) -> Option<String> {
    if is_valid_package_name(&hint.package_name) {
        return Some(hint.package_name.clone());
    }
    if hint.source != "recent_private_caller" || hint.caller_uid < ANDROID_APP_UID_START {
        return None;
    }

    let mut packages = policy::get_packages_for_uid(hint.caller_uid);
    if packages.is_empty() && !snapshot.shared_uid_cache_refreshed {
        policy::refresh_shared_uid_cache();
        snapshot.shared_uid_cache_refreshed = true;
        packages = policy::get_packages_for_uid(hint.caller_uid);
    }
    packages.sort();
    packages.dedup();
    if packages.len() != 1 {
        return None;
    }
    packages.into_iter().next().filter(|package| {
        is_valid_package_name(package)
            && package != &hint.owner_package
            && !policy::is_system_writer_package(package)
            && !policy::is_attribution_intermediate_package(package)
    })
}

fn infer_package_by_private_path_tokens(
    hint: &PrivateOwnerHint,
    path_tokens: &[String],
    snapshot: &mut PackageInferenceSnapshot,
) -> Option<String> {
    if hint.source != "recent_private_owner" {
        return None;
    }
    if snapshot.configured_packages.is_none() {
        if !snapshot.shared_uid_cache_refreshed {
            policy::refresh_shared_uid_cache();
            snapshot.shared_uid_cache_refreshed = true;
        }
        snapshot.configured_packages = Some(policy::get_all_package_names());
    }
    let configured_match = best_private_path_token_package(
        snapshot.configured_packages.as_deref().unwrap_or_default(),
        hint,
        path_tokens,
    );
    if configured_match.is_some() {
        return configured_match;
    }
    if snapshot.running_packages.is_none() {
        snapshot.running_packages = Some(read_running_packages());
    }
    best_private_path_token_package(
        snapshot.running_packages.as_deref().unwrap_or_default(),
        hint,
        path_tokens,
    )
}

fn read_running_packages() -> Vec<String> {
    let mut packages = Vec::new();
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return packages;
    };
    for entry in entries.flatten() {
        if packages.len() >= MAX_PROC_PACKAGE_CANDIDATES {
            break;
        }
        let file_name = entry.file_name();
        let Some(pid_text) = file_name.to_str() else {
            continue;
        };
        if !pid_text.chars().all(|ch| ch.is_ascii_digit()) {
            continue;
        }
        let cmdline_path = entry.path().join("cmdline");
        let Some(package) = read_proc_cmdline_package(&cmdline_path) else {
            continue;
        };
        packages.push(package);
    }
    packages
}

fn read_proc_cmdline_package(path: &std::path::Path) -> Option<String> {
    let content = std::fs::read(path).ok()?;
    let first = content.split(|byte| *byte == 0).next()?;
    let text = std::str::from_utf8(first).ok()?;
    normalize_process_package_text(text)
}

fn normalize_process_package_text(text: &str) -> Option<String> {
    let mut value = text.trim();
    if value.is_empty() || value.starts_with('/') {
        return None;
    }
    if let Some((package, _suffix)) = value.split_once(':') {
        value = package;
    }
    if is_valid_package_name(value) {
        Some(value.to_string())
    } else {
        None
    }
}

fn best_private_path_token_package(
    packages: &[String],
    hint: &PrivateOwnerHint,
    path_tokens: &[String],
) -> Option<String> {
    packages
        .iter()
        .filter(|package| is_valid_private_token_package(package, hint))
        .filter_map(|package| {
            let score = private_path_token_package_score(package, &hint.tokens, path_tokens);
            (score > 0).then_some((score, package.clone()))
        })
        .max_by(|left, right| left.0.cmp(&right.0).then_with(|| right.1.cmp(&left.1)))
        .map(|(_, package)| package)
}

fn is_valid_private_token_package(package: &str, hint: &PrivateOwnerHint) -> bool {
    is_valid_package_name(package)
        && package != hint.owner_package
        && package != hint.package_name
        && !policy::is_system_writer_package(package)
        && !policy::is_attribution_intermediate_package(package)
        && !policy::is_overlay_or_rro_package(package)
}

fn private_path_token_package_score(
    package_name: &str,
    hint_tokens: &[String],
    path_tokens: &[String],
) -> i32 {
    let package_name = package_name.to_ascii_lowercase();
    hint_tokens
        .iter()
        .filter(|token| {
            path_tokens.contains(token)
                && token.len() >= 5
                && package_name
                    .split(['.', '_', '-'])
                    .any(|part| part == token.as_str())
        })
        .map(|token| token.len() as i32)
        .sum()
}

fn infer_running_package_by_public_path_tokens(
    path_tokens: &[String],
    user_id: i32,
) -> Option<String> {
    let mut packages = Vec::new();
    let entries = std::fs::read_dir("/proc").ok()?;
    for entry in entries.flatten() {
        if packages.len() >= MAX_PROC_PACKAGE_CANDIDATES {
            break;
        }
        let file_name = entry.file_name();
        let Some(pid_text) = file_name.to_str() else {
            continue;
        };
        if !pid_text.chars().all(|ch| ch.is_ascii_digit()) {
            continue;
        }
        let cmdline_path = entry.path().join("cmdline");
        let Some(package) = read_proc_cmdline_package(&cmdline_path) else {
            continue;
        };
        if running_package_matches_user(entry.path().join("status").as_path(), user_id) {
            packages.push(package);
        }
    }
    best_public_path_token_package(packages, path_tokens, user_id)
}

fn running_package_matches_user(path: &std::path::Path, user_id: i32) -> bool {
    let Some(uid) = read_proc_status_uid(path) else {
        return false;
    };
    uid >= ANDROID_APP_UID_START && platform::user_id_from_uid(uid) == user_id
}

fn read_proc_status_uid(path: &std::path::Path) -> Option<i32> {
    let content = std::fs::read_to_string(path).ok()?;
    content.lines().find_map(|line| {
        let value = line.strip_prefix("Uid:")?;
        value
            .split_whitespace()
            .next()
            .and_then(|uid| uid.parse::<i32>().ok())
    })
}

fn best_public_path_token_package(
    packages: Vec<String>,
    path_tokens: &[String],
    user_id: i32,
) -> Option<String> {
    // 只接受能唯一指向某个包的词元：像 `platform` 这样的常见英文词会同时出现在
    // 多个包名里（真机：`srx-platform-probe*.txt` 被归到
    // `com.android.carrierconfig.overlay.product.platform`）。唯一性把"猜"收敛成
    // "唯一解"，仍然失败时交给上层继续找更强的证据，而不是给一个确定答案。
    let unique_tokens = unique_public_path_tokens(&packages, path_tokens);
    if unique_tokens.is_empty() {
        return None;
    }
    packages
        .into_iter()
        .filter(|package| is_valid_public_path_token_package(package, user_id))
        .filter_map(|package| {
            let score = public_path_token_package_score(&package, &unique_tokens);
            (score > 0).then_some((score, package))
        })
        .max_by(|left, right| left.0.cmp(&right.0).then_with(|| right.1.cmp(&left.1)))
        .map(|(_, package)| package)
}

/// 从路径词元里挑出在给定包名集合中**只出现一次**的那些。
fn unique_public_path_tokens(packages: &[String], path_tokens: &[String]) -> Vec<String> {
    let mut unique = Vec::new();
    for token in path_tokens {
        if token.len() < 5 {
            continue;
        }
        let mut hits = 0usize;
        for package in packages {
            let name = package.to_ascii_lowercase();
            if name
                .split(['.', '_', '-'])
                .any(|part| part == token.as_str())
            {
                hits += 1;
                if hits > 1 {
                    break;
                }
            }
        }
        if hits == 1 {
            unique.push(token.clone());
        }
    }
    unique
}

fn is_valid_public_path_token_package(package: &str, user_id: i32) -> bool {
    if !is_valid_package_name(package)
        || policy::is_system_writer_package(package)
        || policy::is_attribution_intermediate_package(package)
        || policy::is_overlay_or_rro_package(package)
    {
        return false;
    }
    let uid = policy::get_uid_for_package_in_user(package, user_id);
    uid < 0 || platform::user_id_from_uid(uid) == user_id
}

fn is_valid_public_path_package(package: &str, user_id: i32) -> bool {
    if !is_valid_package_name(package)
        || policy::is_system_writer_package(package)
        || policy::is_attribution_intermediate_package(package)
        || policy::is_overlay_or_rro_package(package)
    {
        return false;
    }
    let uid = policy::get_uid_for_package_in_user(package, user_id);
    uid >= ANDROID_APP_UID_START && platform::user_id_from_uid(uid) == user_id
}

fn public_path_token_package_score(package_name: &str, path_tokens: &[String]) -> i32 {
    let package_name = package_name.to_ascii_lowercase();
    path_tokens
        .iter()
        .filter(|token| {
            token.len() >= 5
                && package_name
                    .split(['.', '_', '-'])
                    .any(|part| part == token.as_str())
        })
        .map(|token| token.len() as i32)
        .sum()
}

fn path_caller_hint_window_ms(hint: &PathCallerHint) -> i64 {
    if hint.source == "public_path_package" {
        RECENT_PUBLIC_PATH_PACKAGE_ALIAS_WINDOW_MS
    } else {
        RECENT_PATH_CALLER_HINT_WINDOW_MS
    }
}

fn path_hint_matches(
    hint: &PathCallerHint,
    user_id: i32,
    normalized_path: &str,
    now_ms: i64,
) -> bool {
    if hint.user_id != user_id || !is_valid_package_name(&hint.package_name) {
        return false;
    }
    // 兼容旧台账时仍要求 `public_path_package` 指向包含该包名的完整路径，
    // 彻底屏蔽旧版本曾写入的 `.gs` / `.gs_fs0` 父目录别名。
    if hint.source == "public_path_package"
        && infer_public_path_package_name(&hint.path, user_id).as_deref()
            != Some(hint.package_name.as_str())
    {
        return false;
    }
    let age_ms = now_ms.saturating_sub(hint.updated_ms);
    if !(0..=path_caller_hint_window_ms(hint)).contains(&age_ms) {
        return false;
    }
    if hint.path == normalized_path {
        return true;
    }

    if paths::media_store_pending_display_path(normalized_path)
        .as_deref()
        .is_some_and(|display_path| hint.path == display_path)
    {
        return true;
    }

    if hint.source != "saf_provider" {
        return false;
    }

    saf_hint_path_matches(&hint.path, normalized_path)
}

fn saf_hint_path_matches(hint_path: &str, normalized_path: &str) -> bool {
    if hint_path.is_empty() || normalized_path.is_empty() {
        return false;
    }
    if paths::is_child(normalized_path, hint_path) {
        return true;
    }
    if let Some(display_path) = paths::media_store_pending_display_path(normalized_path)
        && paths::is_child(&display_path, hint_path)
    {
        return true;
    }
    let Some(hint_name) = path_file_name(hint_path) else {
        return false;
    };
    let Some(path_name) = path_file_name(normalized_path) else {
        return false;
    };
    !hint_name.is_empty() && hint_name.eq_ignore_ascii_case(path_name)
}

fn path_file_name(path: &str) -> Option<&str> {
    path.trim_end_matches('/').rsplit('/').next()
}

fn hint_rank(hint: &PrivateOwnerHint) -> i32 {
    let source_rank = match hint.source {
        "recent_private_caller" => 300,
        "recent_private_token" => 250,
        "recent_private_owner" => 200,
        _ => 0,
    };
    let confidence_rank = match hint.confidence {
        "high" => 30,
        "medium" => 20,
        "fallback" => 10,
        _ => 0,
    };
    source_rank + confidence_rank
}

fn path_hint_rank(hint: &PathCallerHint) -> i32 {
    let source_rank = match hint.source {
        "saf_provider" => 400,
        "public_path_package" => 350,
        "provider_open" => 300,
        "query_access" => 200,
        _ => 0,
    };
    let confidence_rank = match hint.confidence {
        "high" => 30,
        "medium" => 20,
        "fallback" => 10,
        _ => 0,
    };
    source_rank + confidence_rank
}

fn private_owner_affinity_text(normalized_path: &str, package_name: &str) -> String {
    let marker = format!("/{package_name}");
    normalized_path
        .find(&marker)
        .map(|index| normalized_path[index + marker.len()..].to_string())
        .filter(|suffix| !suffix.is_empty())
        .unwrap_or_else(|| normalized_path.to_string())
}

fn is_public_download_path(path: &str) -> bool {
    let user_id = paths::extract_user_id_from_storage_path(path);
    if user_id < 0 || !paths::extract_android_private_path_owner(path).is_empty() {
        return false;
    }
    let storage_root = paths::storage_user_root_for_user(user_id);
    let Some(relative) = paths::relative_child_path(path, &storage_root) else {
        return false;
    };
    paths::matches("Download", relative, true)
}

pub(super) fn is_public_storage_hint_path(path: &str, user_id: i32) -> bool {
    if path.is_empty()
        || path.contains('|')
        || path.contains('\n')
        || path.contains('\r')
        || !paths::extract_android_private_path_owner(path).is_empty()
    {
        return false;
    }
    let storage_root = paths::storage_user_root_for_user(user_id);
    paths::relative_child_path(path, &storage_root).is_some()
}

fn has_token_overlap(left: &[String], right: &[String]) -> bool {
    let right: HashSet<&str> = right.iter().map(String::as_str).collect();
    left.iter().any(|token| right.contains(token.as_str()))
}

fn extract_affinity_tokens(value: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    for ch in value.chars() {
        if ch.is_ascii_alphanumeric() {
            current.push(ch.to_ascii_lowercase());
        } else {
            flush_token(&mut current, &mut tokens);
        }
    }
    flush_token(&mut current, &mut tokens);
    tokens.sort();
    tokens.dedup();
    tokens
}

fn flush_token(current: &mut String, tokens: &mut Vec<String>) {
    if current.len() >= 4
        && current.len() <= 48
        && !current.chars().all(|ch| ch.is_ascii_digit())
        && !is_generic_token(current)
    {
        tokens.push(current.clone());
    }
    current.clear();
}

fn is_generic_token(token: &str) -> bool {
    matches!(
        token,
        "android"
            | "backup"
            | "cache"
            | "config"
            | "data"
            | "download"
            | "emulated"
            | "export"
            | "file"
            | "files"
            | "json"
            | "media"
            | "module"
            | "obb"
            | "setting"
            | "settings"
            | "storage"
            | "temp"
            | "tmp"
    )
}

#[cfg(test)]
#[path = "../../tests/native-unit/source_hint.rs"]
mod tests;
