use std::ffi::CStr;
use std::ffi::CString;
use std::ffi::{c_char, c_int};

const AT_FDCWD: c_int = -100;

// __INJECT_OPEN_TARGET__

fn check(failures: &mut Vec<String>, label: &str, cond: bool) {
    if cond {
        println!("PASS {}", label);
    } else {
        println!("FAIL {}", label);
        failures.push(label.to_string());
    }
}

fn opened_path(target: &OpenCallTarget) -> String {
    unsafe { CStr::from_ptr(target.path) }.to_string_lossy().into_owned()
}

fn main() {
    let mut failures: Vec<String> = Vec::new();

    let original_abs = CString::new("/storage/emulated/0/Download/orig.txt").unwrap();
    let original_rel = CString::new("relative/orig.txt").unwrap();
    let final_path = "/data/media/0/Download/mapped.txt".to_string();

    // openat：命中重定向 + 原始路径为绝对路径（Issue #27 的缺陷形态）。
    // 重定向后的 final_path 是 daemon 视角的绝对路径，必须丢弃原 dirfd 语义，
    // 统一以 AT_FDCWD 打开 final_path；绝不能沿用原始 pathname。
    let redirected_abs = OpenCallTarget::for_openat(7, original_abs.as_ptr(), &final_path, false, true);
    check(
        &mut failures,
        "redirected_absolute_uses_at_fdcwd",
        redirected_abs.dirfd == AT_FDCWD,
    );
    check(
        &mut failures,
        "redirected_absolute_opens_final_path",
        opened_path(&redirected_abs) == final_path,
    );

    // openat：命中重定向 + 相对路径：与旧行为一致，AT_FDCWD + final_path。
    let redirected_rel = OpenCallTarget::for_openat(7, original_rel.as_ptr(), &final_path, true, true);
    check(
        &mut failures,
        "redirected_relative_uses_at_fdcwd",
        redirected_rel.dirfd == AT_FDCWD,
    );
    check(
        &mut failures,
        "redirected_relative_opens_final_path",
        opened_path(&redirected_rel) == final_path,
    );

    // openat：未命中重定向 + 相对路径：保留调用方 dirfd 与原始 pathname。
    let plain_rel = OpenCallTarget::for_openat(7, original_rel.as_ptr(), &final_path, true, false);
    check(&mut failures, "plain_relative_keeps_dirfd", plain_rel.dirfd == 7);
    check(
        &mut failures,
        "plain_relative_keeps_original_path",
        opened_path(&plain_rel) == original_rel.to_string_lossy(),
    );

    // openat：未命中重定向 + 绝对路径：保留原始 pathname（决策路径可能折叠
    // `.`/`..`，内核在符号链接下解析这些段，改写会改变实际目标）。
    let plain_abs = OpenCallTarget::for_openat(7, original_abs.as_ptr(), &final_path, false, false);
    check(&mut failures, "plain_absolute_keeps_dirfd", plain_abs.dirfd == 7);
    check(
        &mut failures,
        "plain_absolute_keeps_original_path",
        opened_path(&plain_abs) == original_abs.to_string_lossy(),
    );

    // open：命中重定向 → AT_FDCWD + final_path；未命中 → 原始 pathname。
    let open_redirected = OpenCallTarget::for_open(original_abs.as_ptr(), &final_path, false, true);
    check(
        &mut failures,
        "open_redirected_uses_at_fdcwd",
        open_redirected.dirfd == AT_FDCWD,
    );
    check(
        &mut failures,
        "open_redirected_opens_final_path",
        opened_path(&open_redirected) == final_path,
    );
    let open_plain = OpenCallTarget::for_open(original_abs.as_ptr(), &final_path, false, false);
    check(&mut failures, "open_plain_uses_at_fdcwd", open_plain.dirfd == AT_FDCWD);
    check(
        &mut failures,
        "open_plain_keeps_original_path",
        opened_path(&open_plain) == original_abs.to_string_lossy(),
    );

    if failures.is_empty() {
        println!("ALL OPENAT CALL TARGET CASES PASSED");
    } else {
        println!("FAILED CASES: {}", failures.join(", "));
        std::process::exit(1);
    }
}
