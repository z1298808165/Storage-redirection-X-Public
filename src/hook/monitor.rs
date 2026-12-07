use super::stats::InterceptHub;
use crate::monitor::{AuditTrail, OpKind};
use crate::platform::log_fields::encode;
use crate::platform::{self, paths};
use crate::redirect::policy;
use libc::{AT_REMOVEDIR, O_APPEND, O_CREAT, O_PATH, O_RDWR, O_TMPFILE, O_TRUNC, O_WRONLY};

const ANDROID_APP_UID_START: i32 = 10_000;
const SHOULD_MONITOR_LOG_DIR_CREATE: bool = true;
const READ_ONLY_DENY_REASON: &str = "deny_reason=read_only_rule|action=deny|rule=read_only";

pub(super) struct OpenResultRecord<'a> {
    pub(super) op_name: &'a str,
    pub(super) flags: i32,
    pub(super) pathname: &'a str,
    pub(super) original_pathname: &'a str,
    pub(super) is_mapping: bool,
    pub(super) result: i32,
    pub(super) error_no: i32,
    pub(super) existed_before: bool,
}

pub(super) struct RenameResultRecord<'a> {
    pub(super) op_name: &'a str,
    pub(super) new_pathname: &'a str,
    pub(super) old_pathname: &'a str,
    pub(super) result: i32,
    pub(super) error_no: i32,
    pub(super) flags: i32,
}

pub fn has_write_intent_flags(flags: i32) -> bool {
    if flags < 0 {
        return false;
    }
    if (flags & O_PATH) != 0 {
        return false;
    }

    let write_mask = O_WRONLY | O_RDWR | O_CREAT | O_TRUNC | O_APPEND;
    (flags & write_mask) != 0 || (flags & O_TMPFILE) == O_TMPFILE
}

fn has_create_intent_flags(flags: i32) -> bool {
    if flags < 0 {
        return false;
    }
    if (flags & O_PATH) != 0 {
        return false;
    }

    (flags & O_CREAT) != 0 || (flags & O_TMPFILE) == O_TMPFILE
}

pub fn record_open_result(hub: &InterceptHub, record: OpenResultRecord<'_>) {
    record_open_result_with_extra(hub, &record, None);
}

pub fn record_read_only_open_result(
    hub: &InterceptHub,
    op_name: &str,
    flags: i32,
    pathname: &str,
    original_pathname: &str,
    read_only_path: &str,
) {
    let extra_tail = read_only_extra_tail(pathname, read_only_path);
    let record = OpenResultRecord {
        op_name,
        flags,
        pathname,
        original_pathname,
        is_mapping: false,
        result: -1,
        error_no: libc::EROFS,
        existed_before: false,
    };
    record_open_result_with_extra(hub, &record, Some(extra_tail.as_str()));
}

fn record_open_result_with_extra(
    hub: &InterceptHub,
    record: &OpenResultRecord<'_>,
    extra_tail: Option<&str>,
) {
    if !hub.is_monitor_enabled() {
        return;
    }
    if should_skip_media_provider_pending_probe(
        &hub.get_package_name(),
        record.flags,
        record.pathname,
        record.original_pathname,
        record.is_mapping,
        record.result,
        record.error_no,
    ) {
        return;
    }

    if record.result >= 0
        && record_saf_bridge_provider_path(
            hub,
            record.pathname,
            saf_provider_open_filter(record.flags),
        )
    {
        return;
    }

    let record_existed_before = record.existed_before;
    let display_path = media_store_pending_open_display_path(
        &hub.get_package_name(),
        record.flags,
        record.pathname,
        record.result,
    );
    let display_original_path = display_path
        .as_ref()
        .and_then(|_| media_store_pending_display_path(record.original_pathname));
    let record_path = display_path.as_deref().unwrap_or(record.pathname);
    let record_original_path = display_original_path
        .as_deref()
        .unwrap_or(record.original_pathname);

    remember_private_path_caller_hint_for_monitor(hub, record_path);

    let caller_package = hub.get_current_caller_package();
    let caller_uid = hub.get_current_caller_uid();
    let mut extra = build_open_result_extra(
        record.op_name,
        record.flags,
        record_path,
        record_original_path,
        record.is_mapping,
        record_existed_before,
        (&caller_package, caller_uid),
    );
    // record_operation_with_caller 统一补 caller_uid / caller_pid，供 daemon 登记
    // 写入路径线索与追踪未配置应用经原生 FUSE 的请求。
    append_extra_tail(&mut extra, extra_tail);
    record_operation_with_caller(
        hub,
        OpKind::Open,
        &caller_package,
        record_path,
        record.result,
        record.error_no,
        &extra,
    );
}

fn build_open_result_extra(
    op_name: &str,
    flags: i32,
    pathname: &str,
    original_pathname: &str,
    is_mapping: bool,
    existed_before: bool,
    caller: (&str, i32),
) -> String {
    let (caller_package, caller_uid) = caller;
    let operation_filter_name = open_operation_filter_name(op_name, flags, existed_before);
    let mut extra = format!(
        "op={}|op_filter={}|flags=0x{:x}",
        op_name, operation_filter_name, flags
    );
    if !original_pathname.is_empty() && original_pathname != pathname {
        extra.push_str("|from=");
        extra.push_str(&encode(original_pathname));
        extra.push_str("|backend=");
        extra.push_str(&encode(pathname));
        extra.push_str("|source=");
        extra.push_str(redirect_source_name(pathname, is_mapping));
        // 路径被改写 = 这次操作走了重定向；命中显式映射时 source 已标明来源。
        extra.push_str("|action=redirect");
    } else {
        // 三级判定，避免把「路径本来就不在规则范围」误报成规则失效：
        //   passthrough = 这个应用没有任何规则
        //   allow       = 有规则，但这次路径不在规则范围（正常放行）
        //   rule_miss   = 路径落在规则范围里，却没被重定向（真正的异常）
        let has_app_rules = caller_uid >= 10_000
            // 系统写者与归因中间层不走应用规则，判断它们只会制造噪音。
            && !crate::redirect::policy::is_system_writer_package(caller_package)
            && !crate::redirect::policy::is_attribution_intermediate_package(caller_package)
            && !crate::redirect::writer::caller_has_no_path_rules(caller_package, caller_uid);
        if !has_app_rules {
            extra.push_str("|action=passthrough");
        } else if crate::redirect::writer::is_path_in_caller_mapping_request_for_caller(
            pathname,
            caller_package,
            caller_uid,
        ) {
            extra.push_str("|action=rule_miss");
        } else {
            extra.push_str("|action=allow");
        }
    }
    extra
}

fn should_skip_media_provider_pending_probe(
    package_name: &str,
    flags: i32,
    pathname: &str,
    original_pathname: &str,
    is_mapping: bool,
    result: i32,
    error_no: i32,
) -> bool {
    result == -1
        && error_no == libc::ENOENT
        && has_create_intent_flags(flags)
        && !is_mapping
        && (original_pathname.is_empty() || original_pathname == pathname)
        && crate::redirect::policy::is_media_provider_package(package_name)
        && is_media_store_pending_file(pathname)
}

fn is_media_store_pending_file(pathname: &str) -> bool {
    media_store_pending_display_path(pathname).is_some()
}

fn media_store_pending_open_display_path(
    package_name: &str,
    flags: i32,
    pathname: &str,
    result: i32,
) -> Option<String> {
    if result < 0
        || !has_create_intent_flags(flags)
        || !policy::is_media_provider_package(package_name)
    {
        return None;
    }
    media_store_pending_display_path(pathname)
}

/// 与 `paths::media_store_pending_display_path` 相同，但先把 `/data/media/` 形态
/// 归一为 `/storage/emulated/` 别名：hook 侧拿到的是应用实际传入的原始路径。
fn media_store_pending_display_path(pathname: &str) -> Option<String> {
    let normalized = normalize_storage_alias_for_monitor(pathname);
    paths::media_store_pending_display_path(&normalized)
}

fn normalize_storage_alias_for_monitor(pathname: &str) -> String {
    let normalized = paths::normalize(pathname);
    if paths::starts_with(&normalized, "/data/media/") {
        return paths::data_media_to_storage_path(&normalized);
    }
    normalized
}

fn is_media_store_pending_commit(
    package_name: &str,
    old_pathname: &str,
    new_pathname: &str,
    result: i32,
) -> bool {
    if result < 0 || !policy::is_media_provider_package(package_name) {
        return false;
    }
    if is_media_store_pending_file(new_pathname) {
        return false;
    }

    media_store_pending_display_path(old_pathname).is_some_and(|display_path| {
        display_path == normalize_storage_alias_for_monitor(new_pathname)
    })
}

fn record_media_store_pending_commit_if_needed(
    hub: &InterceptHub,
    record: &RenameResultRecord<'_>,
    extra_tail: Option<&str>,
) -> bool {
    if !is_media_store_pending_commit(
        &hub.get_package_name(),
        record.old_pathname,
        record.new_pathname,
        record.result,
    ) {
        return false;
    }

    let mut extra = if record.flags >= 0 {
        format!(
            "op={}|op_filter=open:create|flags=0x{:x}|from={}|source=media_store_pending_commit",
            record.op_name,
            record.flags,
            encode(record.old_pathname)
        )
    } else {
        format!(
            "op={}|op_filter=open:create|from={}|source=media_store_pending_commit",
            record.op_name,
            encode(record.old_pathname)
        )
    };
    append_extra_tail(&mut extra, extra_tail);
    let caller_package = hub.get_current_caller_package();
    record_operation_with_caller(
        hub,
        OpKind::Open,
        &caller_package,
        record.new_pathname,
        record.result,
        record.error_no,
        &extra,
    );
    true
}

fn open_operation_filter_name(op_name: &str, flags: i32, existed_before: bool) -> String {
    if has_create_intent_flags(flags) && !existed_before {
        return format!("{}:create", op_name);
    }
    if has_write_intent_flags(flags) {
        return format!("{}:write", op_name);
    }
    format!("{}:read", op_name)
}

fn saf_provider_open_filter(flags: i32) -> &'static str {
    if has_create_intent_flags(flags) {
        return "provider_open:create";
    }
    if has_write_intent_flags(flags) {
        return "provider_open:write";
    }
    "provider_open:read"
}

fn remember_private_path_caller_hint_for_monitor(hub: &InterceptHub, pathname: &str) {
    let Some((normalized_path, owner_package, user_id)) = private_storage_owner_path(pathname)
    else {
        return;
    };

    let process_package = hub.get_package_name();
    let caller_uid = hub.get_effective_caller_uid_for_monitor();
    let caller_package = hub.get_current_caller_package();
    if !should_remember_monitor_private_path_caller_hint(
        &process_package,
        &owner_package,
        &caller_package,
        caller_uid,
        user_id,
    ) {
        return;
    }

    crate::monitor::remember_private_path_caller_hint_in_memory(
        &normalized_path,
        &owner_package,
        &caller_package,
        caller_uid,
        user_id,
    );
}

fn private_storage_owner_path(pathname: &str) -> Option<(String, String, i32)> {
    if pathname.is_empty() {
        return None;
    }

    let normalized = paths::normalize(pathname);
    let normalized = if paths::starts_with(&normalized, "/storage/emulated/") {
        normalized
    } else if paths::starts_with(&normalized, "/data/media/") {
        paths::data_media_to_storage_path(&normalized)
    } else {
        return None;
    };

    let user_id = paths::extract_user_id_from_storage_path(&normalized);
    if user_id < 0 {
        return None;
    }
    let owner_package = paths::extract_android_private_path_owner(&normalized);
    if owner_package.is_empty()
        || policy::is_system_writer_package(&owner_package)
        || policy::is_attribution_intermediate_package(&owner_package)
    {
        return None;
    }

    Some((normalized, owner_package, user_id))
}

fn should_remember_monitor_private_path_caller_hint(
    process_package: &str,
    owner_package: &str,
    caller_package: &str,
    caller_uid: i32,
    user_id: i32,
) -> bool {
    if user_id < 0
        || caller_uid < ANDROID_APP_UID_START
        || platform::user_id_from_uid(caller_uid) != user_id
    {
        return false;
    }
    if owner_package.is_empty()
        || caller_package.is_empty()
        || caller_package == owner_package
        || policy::is_system_writer_package(caller_package)
        || policy::is_attribution_intermediate_package(caller_package)
    {
        return false;
    }

    policy::is_system_writer_package(process_package)
        || policy::is_file_monitor_bridge_package(process_package)
}

fn record_saf_bridge_provider_path(hub: &InterceptHub, pathname: &str, op_filter: &str) -> bool {
    if !hub.with_package_name(policy::is_saf_native_monitor_bridge_package) {
        return false;
    }
    let caller_uid = hub.get_effective_caller_uid_for_monitor();
    let caller_package = hub.get_current_caller_package();
    AuditTrail::instance().record_saf_provider_path(
        pathname,
        caller_uid,
        &caller_package,
        op_filter,
    )
}

pub fn record_mkdir_result(
    hub: &InterceptHub,
    op_name: &str,
    pathname: &str,
    result: i32,
    error_no: i32,
) {
    // 没有 original 路径 = 没有发生改写；仍要写 action，否则这条记录在
    // 「是否走了规则」的筛选里是盲区。
    record_mkdir_result_with_extra(
        hub,
        op_name,
        pathname,
        result,
        error_no,
        Some("action=passthrough"),
    );
}

pub fn record_mkdir_result_from(
    hub: &InterceptHub,
    op_name: &str,
    pathname: &str,
    original_pathname: &str,
    result: i32,
    error_no: i32,
) {
    if !original_pathname.is_empty() && original_pathname != pathname {
        let extra_tail = format!(
            "from={}|backend={}|source={}|action=redirect",
            encode(original_pathname),
            encode(pathname),
            redirect_source_name(pathname, false)
        );
        record_mkdir_result_with_extra(hub, op_name, pathname, result, error_no, Some(&extra_tail));
    } else {
        record_mkdir_result_with_extra(
            hub,
            op_name,
            pathname,
            result,
            error_no,
            Some("action=passthrough"),
        );
    }
}

pub fn record_read_only_mkdir_result(
    hub: &InterceptHub,
    op_name: &str,
    pathname: &str,
    read_only_path: &str,
) {
    let extra_tail = read_only_extra_tail(pathname, read_only_path);
    record_mkdir_result_with_extra(hub, op_name, pathname, -1, libc::EROFS, Some(&extra_tail));
}

fn record_mkdir_result_with_extra(
    hub: &InterceptHub,
    op_name: &str,
    pathname: &str,
    result: i32,
    error_no: i32,
    extra_tail: Option<&str>,
) {
    if !hub.is_monitor_enabled() {
        return;
    }

    if !SHOULD_MONITOR_LOG_DIR_CREATE {
        return;
    }
    if result >= 0 && record_saf_bridge_provider_path(hub, pathname, "provider_open:create") {
        return;
    }
    // mkdir 家族的写语义由 op 自身决定（open 才需要按 flags 区分读写），这里把
    // op_filter 归一成 mkdir/mknod。该字段是 daemon 侧请求 hint 登记
    // （register_request_path_hint）与观察抑制（is_write_request_hint_op_filter）
    // 的判据字段：缺了它 FUSE 请求行的 mkdir 永远登记不了 hint，请求行与
    // 观察行的 10 秒窗口去重随之失效（2026-12-07 真机：com.xiaomi.mirror
    // MainCache 同秒请求行+观察行重复）。
    let op_filter = if op_name == "mknod" || op_name == "mknodat" {
        "mknod"
    } else {
        "mkdir"
    };
    let mut extra = format!("op={}|op_filter={}", op_name, op_filter);
    append_extra_tail(&mut extra, extra_tail);
    let caller_package = hub.get_current_caller_package();
    let kind = if op_name == "mknod" || op_name == "mknodat" {
        OpKind::Mknod
    } else {
        OpKind::Mkdir
    };
    record_operation_with_caller(
        hub,
        kind,
        &caller_package,
        pathname,
        result,
        error_no,
        &extra,
    );
}

pub fn record_rename_result(
    hub: &InterceptHub,
    op_name: &str,
    new_pathname: &str,
    old_pathname: &str,
    result: i32,
    error_no: i32,
    flags: i32,
) {
    let record = RenameResultRecord {
        op_name,
        new_pathname,
        old_pathname,
        result,
        error_no,
        flags,
    };
    record_rename_result_with_extra(hub, &record, None);
}

pub fn record_rename_result_with_display_paths(
    hub: &InterceptHub,
    record: RenameResultRecord<'_>,
    display_new_pathname: &str,
    display_old_pathname: &str,
) {
    let extra_tail = if record.new_pathname != display_new_pathname
        || record.old_pathname != display_old_pathname
    {
        Some(format!(
            "display_from={}|display_to={}",
            encode(display_old_pathname),
            encode(display_new_pathname)
        ))
    } else {
        None
    };
    record_rename_result_with_extra(hub, &record, extra_tail.as_deref());
}

pub fn record_read_only_rename_result(
    hub: &InterceptHub,
    op_name: &str,
    new_pathname: &str,
    old_pathname: &str,
    flags: i32,
    read_only_path: &str,
) {
    let extra_tail = read_only_extra_tail(new_pathname, read_only_path);
    let record = RenameResultRecord {
        op_name,
        new_pathname,
        old_pathname,
        result: -1,
        error_no: libc::EROFS,
        flags,
    };
    record_rename_result_with_extra(hub, &record, Some(&extra_tail));
}

fn record_rename_result_with_extra(
    hub: &InterceptHub,
    record: &RenameResultRecord<'_>,
    extra_tail: Option<&str>,
) {
    if !hub.is_monitor_enabled() {
        return;
    }

    if record_media_store_pending_commit_if_needed(hub, record, extra_tail) {
        return;
    }

    if record.result >= 0
        && record_saf_bridge_provider_path(hub, record.new_pathname, "provider_open:create")
    {
        return;
    }

    let mut extra = if record.flags >= 0 {
        format!(
            "op={}|flags=0x{:x}|from={}",
            record.op_name,
            record.flags,
            encode(record.old_pathname)
        )
    } else {
        format!("op={}|from={}", record.op_name, encode(record.old_pathname))
    };
    append_extra_tail(&mut extra, extra_tail);
    // 这里不写 action：rename 的 from= 是「旧路径」，属于语义必需字段，
    // 无法像 open/mkdir/unlink 那样用「有没有 from」判断路径是否被改写。
    // 要判定 rename 的走向需要引擎回传决策，当前不引入。
    let caller_package = hub.get_current_caller_package();
    record_operation_with_caller(
        hub,
        OpKind::Rename,
        &caller_package,
        record.new_pathname,
        record.result,
        record.error_no,
        &extra,
    );
}

pub fn record_unlink_result(
    hub: &InterceptHub,
    op_name: &str,
    pathname: &str,
    result: i32,
    error_no: i32,
    flags: i32,
) {
    // 同 mkdir：无 original 路径也要标 action，避免这类记录在筛选里成为盲区。
    record_unlink_result_with_extra(
        hub,
        op_name,
        pathname,
        result,
        error_no,
        flags,
        Some("action=passthrough"),
    );
}

pub fn record_unlink_result_from(
    hub: &InterceptHub,
    op_name: &str,
    pathname: &str,
    original_pathname: &str,
    result: i32,
    error_no: i32,
    flags: i32,
) {
    if !original_pathname.is_empty() && original_pathname != pathname {
        let extra_tail = format!("from={}|action=redirect", encode(original_pathname));
        record_unlink_result_with_extra(
            hub,
            op_name,
            pathname,
            result,
            error_no,
            flags,
            Some(&extra_tail),
        );
    } else {
        record_unlink_result_with_extra(
            hub,
            op_name,
            pathname,
            result,
            error_no,
            flags,
            Some("action=passthrough"),
        );
    }
}

pub fn record_read_only_unlink_result(
    hub: &InterceptHub,
    op_name: &str,
    pathname: &str,
    flags: i32,
    read_only_path: &str,
) {
    let extra_tail = read_only_extra_tail(pathname, read_only_path);
    record_unlink_result_with_extra(
        hub,
        op_name,
        pathname,
        -1,
        libc::EROFS,
        flags,
        Some(&extra_tail),
    );
}

fn record_unlink_result_with_extra(
    hub: &InterceptHub,
    op_name: &str,
    pathname: &str,
    result: i32,
    error_no: i32,
    flags: i32,
    extra_tail: Option<&str>,
) {
    if !hub.is_monitor_enabled() {
        return;
    }

    let is_rmdir = flags >= 0 && (flags & AT_REMOVEDIR) != 0;
    let kind = if is_rmdir {
        OpKind::Rmdir
    } else {
        OpKind::Unlink
    };
    let mut extra = if flags >= 0 {
        if is_rmdir {
            format!("op={}|op_filter=rmdir|flags=0x{:x}", op_name, flags)
        } else {
            format!("op={}|flags=0x{:x}", op_name, flags)
        }
    } else {
        format!("op={}", op_name)
    };
    append_extra_tail(&mut extra, extra_tail);
    let caller_package = hub.get_current_caller_package();
    record_operation_with_caller(
        hub,
        kind,
        &caller_package,
        pathname,
        result,
        error_no,
        &extra,
    );
}

pub fn record_path_operation_result(
    hub: &InterceptHub,
    kind: OpKind,
    op_name: &str,
    pathname: &str,
    result: i32,
    error_no: i32,
    extra_tail: Option<&str>,
) {
    if !hub.is_monitor_enabled() {
        return;
    }

    let mut extra = format!("op={}", op_name);
    if let Some(tail) = extra_tail
        && !tail.is_empty()
    {
        extra.push('|');
        extra.push_str(tail);
    }
    // 这条通用路径承接 remove/rename 等没有专用构造函数的操作：调用方可能不传
    // extra_tail，此时记录在「是否走了规则」的筛选里是盲区，按已有字段兜底：
    // 带 from=/backend= 说明路径被改写，应记 redirect，其余记 passthrough。
    if !extra_tail.is_some_and(|tail| tail.contains("action=")) {
        if extra.contains("|from=") || extra.contains("|backend=") {
            extra.push_str("|action=redirect");
        } else {
            extra.push_str("|action=passthrough");
        }
    }
    let caller_package = hub.get_current_caller_package();
    record_operation_with_caller(
        hub,
        kind,
        &caller_package,
        pathname,
        result,
        error_no,
        &extra,
    );
}

pub fn record_read_only_path_operation_result(
    hub: &InterceptHub,
    kind: OpKind,
    op_name: &str,
    pathname: &str,
    extra_tail: Option<&str>,
) {
    let mut extra = String::new();
    append_extra_tail(&mut extra, extra_tail);
    append_extra_tail(&mut extra, Some(READ_ONLY_DENY_REASON));
    let extra_tail = if extra.is_empty() {
        None
    } else {
        Some(extra.as_str())
    };
    record_path_operation_result(hub, kind, op_name, pathname, -1, libc::EROFS, extra_tail);
}

fn append_extra_tail(extra: &mut String, extra_tail: Option<&str>) {
    if let Some(tail) = extra_tail
        && !tail.is_empty()
    {
        if !extra.is_empty() {
            extra.push('|');
        }
        extra.push_str(tail);
    }
}

/// 按同一次捕获的 UID/PID 与任务快照记录结果；附加路径不提供身份字段。
fn record_operation_with_caller(
    hub: &InterceptHub,
    kind: OpKind,
    caller_package: &str,
    pathname: &str,
    result: i32,
    error_no: i32,
    extra: &str,
) {
    let (uid, pid, captured) = hub.record_caller_identity_with_evidence();
    let caller_package = captured
        .as_ref()
        .map(|identity| identity.package.as_str())
        .filter(|_| {
            caller_package.is_empty() || policy::is_attribution_intermediate_package(caller_package)
        })
        .unwrap_or(caller_package);
    AuditTrail::instance().record_operation_result(
        kind,
        caller_package,
        pathname,
        (result, error_no),
        extra,
        (uid, pid, captured.as_ref()),
    );
}
fn redirect_source_name(pathname: &str, is_mapping: bool) -> &'static str {
    if is_mapping {
        return "path_mapping";
    }
    if pathname.contains("/Android/data/") && pathname.contains("/sdcard") {
        "sandbox_path"
    } else {
        "redirect_root"
    }
}

fn read_only_extra_tail(record_path: &str, read_only_path: &str) -> String {
    if !read_only_path.is_empty() && read_only_path != record_path {
        format!(
            "read_only_path={}|{}",
            encode(read_only_path),
            READ_ONLY_DENY_REASON
        )
    } else {
        READ_ONLY_DENY_REASON.to_string()
    }
}
