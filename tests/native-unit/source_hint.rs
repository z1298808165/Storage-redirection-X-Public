use super::{PathCallerHint, infer_from_path_hints};
use crate::platform::paths;

#[test]
fn known_root_and_shell_uids_cannot_publish_application_path_hints_without_a_scope() {
    for uid in [0, 2000] {
        assert!(
            super::remember_public_path_caller_hint_with_op_filter(
                "/storage/emulated/0/Download/terminal-hint.txt",
                "com.android.shell",
                uid,
                "provider_open",
                "high",
                "provider_open:create",
                "",
            )
            .is_empty()
        );
    }
}

fn hint(package_name: &str, updated_ms: i64) -> PathCallerHint {
    PathCallerHint {
        user_id: 0,
        updated_ms,
        package_name: package_name.to_string(),
        path: "/storage/emulated/0/Download/shared.txt".to_string(),
        source: "provider_open",
        confidence: "high",
        op_filter: "provider_open:create",
        correlation_id: format!("{package_name}-{updated_ms}"),
    }
}

#[test]
fn conflicting_packages_for_one_path_remain_unresolved() {
    let now_ms = paths::monotonic_ms();
    let first = hint("com.example.first", now_ms);
    let second = hint("com.example.second", now_ms.saturating_sub(1));

    assert!(
        infer_from_path_hints(
            [&first, &second].into_iter(),
            0,
            "/storage/emulated/0/Download/shared.txt",
            false,
        )
        .is_none()
    );
}

#[test]
fn repeated_hints_for_one_package_keep_the_best_record() {
    let now_ms = paths::monotonic_ms();
    let older = hint("com.example.owner", now_ms.saturating_sub(1));
    let newer = hint("com.example.owner", now_ms);

    assert_eq!(
        infer_from_path_hints(
            [&older, &newer].into_iter(),
            0,
            "/storage/emulated/0/Download/shared.txt",
            false,
        )
        .map(|identity| identity.package_name),
        Some("com.example.owner".to_string())
    );
}

/// 选择器确认目标路径 = SAF 保存流程里写入之前唯一可知的信号，必须能抑制同路径观察行。
///
/// 2026-12-07 真机实录：documentsui 的 SELECT 行登记 `saf_select` hint 后，同秒到达的
/// eBPF 观察行仍被发出（表里只有 saf_select 形态，不在写形态里）；能救场的
/// `provider_open:write` 是约 1 秒后才到，超出 250ms 驻留窗。
#[test]
fn saf_select_counts_as_a_write_request_hint() {
    for filter in [
        "saf_select",
        "mkdir",
        "provider_open",
        "provider_open:create",
        "provider_open:write",
    ] {
        assert!(super::is_write_request_hint_op_filter(filter), "{filter}");
    }
    for filter in ["provider_open:read", "saf_read", "open", ""] {
        assert!(!super::is_write_request_hint_op_filter(filter), "{filter}");
    }
}

/// saf_select hint 的抑制仍受「同用户 + 同路径 + 10 秒窗口」三条约束，不扩大成全局吞并。
#[test]
fn saf_select_hint_suppresses_only_matching_path_within_window() {
    let now_ms = paths::monotonic_ms();
    let mut select = hint("org.srx.manager", now_ms);
    select.op_filter = "saf_select";
    let target = "/storage/emulated/0/Download/shared.txt";

    assert!(super::is_recent_write_request_hint(
        &select, 0, target, now_ms
    ));
    assert!(!super::is_recent_write_request_hint(
        &select,
        0,
        "/storage/emulated/0/Download/other.txt",
        now_ms
    ));
    assert!(!super::is_recent_write_request_hint(
        &select, 10, target, now_ms
    ));
    assert!(!super::is_recent_write_request_hint(
        &select,
        0,
        target,
        now_ms
            .saturating_add(super::RECENT_REQUEST_RECORD_WINDOW_MS)
            .saturating_add(1)
    ));
}

/// 写形态白名单（内存队列判定）与 hint 文件的形态归一表必须逐项一致：
/// 归一表缺一个形态，该形态的 hint 落盘后回读即解析失败，对应观察行的抑制
/// 静默失效——内存队列与文件是两条独立判定路径（见 has_recent_public_path_request
/// 的文档），2026-12-07 第二轮审查用例锁住这个不变量。
#[test]
fn write_request_hint_forms_all_survive_hint_file_normalization() {
    for form in [
        "mkdir",
        "provider_open",
        "provider_open:create",
        "provider_open:write",
        "saf_select",
    ] {
        assert_eq!(
            super::normalize_path_hint_op_filter(form),
            Some(form),
            "{form}"
        );
    }
    // 归一表认识但不在写形态白名单里的读形态属预期差异：读不构成「已有写请求侧台账」。
    assert_eq!(
        super::normalize_path_hint_op_filter("provider_open:read"),
        Some("provider_open:read")
    );
}
