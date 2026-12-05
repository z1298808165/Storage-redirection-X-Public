import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
HARNESS = ROOT / ".github" / "tests" / "harness" / "should_passthrough_provider_allowed_parent_mkdir.rs"
OWN_PRIVATE_HARNESS = ROOT / ".github" / "tests" / "harness" / "own_android_private_path_access.rs"


def read(path: str) -> str:
    return (ROOT / path).read_text(encoding="utf-8")


def read_paths_module() -> str:
    """读取 `src/platform/paths*.rs` 的全部内容。

    paths 已按职责拆出 paths_alias / paths_roots / paths_rules / paths_safety 同级
    模块，守卫测试需要看到合并后的内容，否则抽取函数时会因文件边界而失败。
    """
    platform_dir = ROOT / "src" / "platform"
    files = sorted(platform_dir.glob("paths*.rs"))
    return "\n".join(path.read_text(encoding="utf-8") for path in files)


def extract_fn(source: str, fn_name: str) -> str:
    """用大括号计数从源码中抽出整个 fn（含签名与函数体），不依赖固定结尾标记。

    这样即使 dir.rs 在目标函数之后增删函数，也能稳定取到完整的 should_passthrough_*
    实现，避免按函数名下标截断导致抄错。
    """
    marker = f"fn {fn_name}("
    start = source.index(marker)
    brace_start = source.index("{", start)
    depth = 0
    idx = brace_start
    while idx < len(source):
        ch = source[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                idx += 1
                break
        idx += 1
    return source[start:idx]


def extract_java_method(source: str, signature: str) -> str:
    start = source.index(signature)
    brace_start = source.index("{", start)
    depth = 0
    idx = brace_start
    while idx < len(source):
        if source[idx] == "{":
            depth += 1
        elif source[idx] == "}":
            depth -= 1
            if depth == 0:
                return source[start : idx + 1]
        idx += 1
    raise AssertionError(f"unterminated Java method: {signature}")


def build_harness(template: str, fn_src: str) -> str:
    """把抽出的真实 fn 注入 harness 模板的占位符处。"""
    placeholder = "// __INJECT_SHOULD_PASSTHROUGH_FN__"
    if placeholder not in template:
        raise AssertionError("harness 模板缺少注入占位符")
    return template.replace(placeholder, fn_src)


def remove_virtual_branch(fn_src: str) -> str:
    """反向验证用：去掉 scope 条件里的 virtual 分支，使其只接受 passthrough。

    若原函数真的包含 virtual 作用域放行（修复点），去掉后 virtual-only 用例会从 TRUE 变 FALSE，
    从而让 harness 运行非 0，证明 harness 在验证真实函数而非空壳。
    """
    marker = "|| crate::hook::is_provider_virtual_scope_active()"
    if marker not in fn_src:
        raise AssertionError("抽取的函数不含 virtual 作用域分支，无法做反向验证")
    return fn_src.replace(marker, "")


class CallerAttributionBoundariesTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("rustc"), "需要 rustc")
    def test_binder_lookup_never_initializes_thread_state(self) -> None:
        from test_mount_metadata_scope import function_body

        source = read("src/hook/caller.rs")
        self.assertIn("_ZN7android14IPCThreadState10selfOrNullEv", source)
        for creating_api in ("IPCThreadState4selfEv", "AIBinder_getCallingUid", "AIBinder_getCallingPid"):
            self.assertNotIn(creating_api, source)
        declarations = "\n".join(
            signature + function_body(source, signature)
            for signature in ("struct CallerBinderSymbols", "impl CallerBinderSymbols")
        )
        tests = ROOT / "tests/native-unit/binder_caller.rs"
        harness = (
            "use std::ffi::c_void;\n#[derive(Default)]\n"
            + declarations
            + f'\n#[path = "{tests.as_posix()}"] mod tests;\n'
        )
        with tempfile.TemporaryDirectory(prefix="srx-binder-caller-") as directory:
            rust = Path(directory) / "main.rs"
            binary = Path(directory) / ("binder.exe" if os.name == "nt" else "binder")
            rust.write_text(harness, encoding="utf-8")
            subprocess.run(["rustc", "--edition=2024", "--test", str(rust), "-o", str(binary)], check=True, capture_output=True, text=True)
            result = subprocess.run([str(binary)], check=True, capture_output=True, text=True)
            self.assertIn("2 passed; 0 failed", result.stdout)

    @unittest.skipUnless(shutil.which("rustc"), "需要 rustc")
    def test_hook_readers_do_not_wait_for_binder_symbol_initialization(self) -> None:
        from test_mount_metadata_scope import function_body

        source = read("src/hook/caller.rs")
        installer = function_body(read("src/hook/stats.rs"), "pub fn install(&self) -> bool")
        self.assertLess(installer.index("initialize_binder_symbols()"), installer.index("srx_hook::init("))
        declarations = "\n".join(
            signature + function_body(source, signature)
            for signature in ("fn resolve_caller_uid_by_binder() -> i32", "fn resolve_caller_pid_by_binder() -> i32")
        )
        harness = '''use std::sync::{OnceLock, mpsc, Barrier, Arc};
use std::time::Duration;
struct CallerBinderSymbols;
impl CallerBinderSymbols {
    fn calling_uid(&self) -> Option<i32> { Some(10042) }
    fn calling_pid(&self) -> Option<i32> { Some(42) }
}
static BINDER_SYMBOLS: OnceLock<CallerBinderSymbols> = OnceLock::new();
unsafe fn getuid() -> u32 { 1000 }
unsafe fn getpid() -> i32 { 1 }
''' + declarations + '''
fn main() {
    let gate = Arc::new(Barrier::new(2));
    let hold = Arc::clone(&gate);
    let (entered, ready) = mpsc::channel();
    let init = std::thread::spawn(move || BINDER_SYMBOLS.get_or_init(|| {
        entered.send(()).unwrap(); hold.wait(); CallerBinderSymbols
    }));
    ready.recv_timeout(Duration::from_secs(2)).unwrap();
    assert_eq!((resolve_caller_uid_by_binder(), resolve_caller_pid_by_binder()), (-1, -1));
    gate.wait(); init.join().unwrap();
    assert_eq!((resolve_caller_uid_by_binder(), resolve_caller_pid_by_binder()), (10042, 42));
}
'''
        with tempfile.TemporaryDirectory() as directory:
            rust = Path(directory) / "main.rs"
            binary = rust.with_name("binder.exe" if os.name == "nt" else "binder")
            rust.write_text(harness, encoding="utf-8")
            compilation = subprocess.run(["rustc", "--edition=2024", str(rust), "-o", str(binary)], capture_output=True, text=True)
            self.assertEqual(0, compilation.returncode, compilation.stderr)
            subprocess.run([str(binary)], check=True, timeout=5)

    @unittest.skipUnless(shutil.which("rustc"), "需要 rustc")
    def test_download_companion_fallback_requires_an_absent_exact_row(self) -> None:
        source = read("src/monitor/download_owner.rs")
        implementation = "\n".join(extract_fn(source, name) for name in (
            "infer_download_owner_identity_by_path", "should_lookup_download_owner", "build_lookup_candidates",
            "normalize_companion_download_path", "unique_download_owner", "download_owner_identity_matches",
            "package_uid_matches_download_row",
        ))
        harness = read(".github/tests/harness/download_owner_lookup.rs").replace(
            "// __DOWNLOAD_OWNER_LOOKUP__", implementation
        )
        with tempfile.TemporaryDirectory(prefix="srx-download-owner-") as directory:
            rust = Path(directory) / "main.rs"
            binary = Path(directory) / ("lookup.exe" if os.name == "nt" else "lookup")
            rust.write_text(harness, encoding="utf-8")
            subprocess.run(["rustc", "--edition=2024", str(rust), "-o", str(binary)], check=True, capture_output=True, text=True)
            result = subprocess.run([str(binary)], check=True, capture_output=True, text=True)
            self.assertIn("DOWNLOAD OWNER LOOKUP CASES PASSED", result.stdout)

    @unittest.skipUnless(shutil.which("rustc"), "需要 rustc")
    def test_storage_scope_precedes_shared_writer_history(self) -> None:
        implementation = extract_fn(read("src/hook/jni_query/rewrite.rs"), "resolve_storage_caller_context")
        harness = read(".github/tests/harness/storage_caller_scope.rs").replace(
            "// __STORAGE_CALLER_SCOPE__", implementation
        )
        with tempfile.TemporaryDirectory(prefix="srx-storage-caller-scope-") as directory:
            rust = Path(directory) / "main.rs"
            binary = Path(directory) / ("scope.exe" if os.name == "nt" else "scope")
            rust.write_text(harness, encoding="utf-8")
            subprocess.run(["rustc", "--edition=2024", "-A", "dead_code", str(rust), "-o", str(binary)], check=True, capture_output=True, text=True)
            result = subprocess.run([str(binary)], check=True, capture_output=True, text=True)
            self.assertIn("STORAGE CALLER SCOPE CASES PASSED", result.stdout)

    @unittest.skipUnless(shutil.which("rustc"), "需要 rustc")
    def test_shared_uid_read_only_rules_use_the_explicit_request_package(self) -> None:
        source = read("src/hook/media_fuse.rs")
        implementation = "\n".join(extract_fn(source, name) for name in (
            "record_read_only_fuse_operation", "resolve_read_only_caller_package", "resolve_recent_read_only_owner"
        ))
        harness = read(".github/tests/harness/media_read_only_identity.rs").replace(
            "// __MEDIA_READ_ONLY_IMPLEMENTATION__", implementation
        )
        with tempfile.TemporaryDirectory(prefix="srx-read-only-identity-") as directory:
            rust = Path(directory) / "main.rs"
            binary = Path(directory) / ("readonly.exe" if os.name == "nt" else "readonly")
            rust.write_text(harness, encoding="utf-8")
            subprocess.run(["rustc", "--edition=2024", "-A", "dead_code", str(rust), "-o", str(binary)], check=True, capture_output=True, text=True)
            result = subprocess.run([str(binary)], check=True, capture_output=True, text=True)
            self.assertIn("MEDIA READ-ONLY IDENTITY CASES PASSED", result.stdout)

    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "需要 JDK")
    def test_directory_identity_cache_preserves_tasks_and_rejects_external_replays(self) -> None:
        source = read("java_src/org/srx/hook/Hooker.java")
        declarations = [
            "private static final class DirectoryCallerHint",
            "private static void rememberMediaDirectoryCaller(",
            "private static DirectoryCallerHint recentMediaDirectoryCaller(",
            "private static String mediaDirectoryCallerPath(",
            "private static boolean enterDirectoryCallerScope(",
        ]
        implementation = "\n".join(extract_java_method(source, declaration) for declaration in declarations)
        harness = read(".github/tests/harness/MediaDirectoryIdentityHarness.java").replace(
            "// __DIRECTORY_IDENTITY_IMPLEMENTATION__", implementation
        )
        with tempfile.TemporaryDirectory(prefix="srx-directory-identity-") as directory:
            java = Path(directory) / "MediaDirectoryIdentityHarness.java"
            java.write_text(harness, encoding="utf-8")
            subprocess.run(["javac", "-d", directory, str(java)], check=True, capture_output=True, text=True)
            result = subprocess.run(["java", "-cp", directory, "MediaDirectoryIdentityHarness"], check=True, capture_output=True, text=True)
            self.assertIn("DIRECTORY IDENTITY CASES PASSED", result.stdout)

    def test_native_directory_scope_spans_the_original_operation_and_preserves_exceptions(self) -> None:
        native = extract_fn(read("src/java_hook/hooker_class.rs"), "hooked_file_system_create_directory")
        self.assertLess(native.index("let entered_scope"), native.index("let result = unsafe { original"))
        self.assertLess(native.index("let result = unsafe { original"), native.index("CallStaticVoidMethodA"))
        self.assertLess(native.index("ExceptionOccurred"), native.index("CallStaticVoidMethodA"))
        self.assertLess(native.index("CallStaticVoidMethodA"), native.index(".Throw"))
        rewrite = extract_java_method(read("java_src/org/srx/hook/Hooker.java"), "private static File rewriteFileSystemNativeDirectory(")
        self.assertNotIn("exitCallerScope", rewrite)

    def test_provider_scope_preserves_verified_package_for_shared_uid(self) -> None:
        hooker = read("java_src/org/srx/hook/Hooker.java")
        provider_scope = extract_java_method(
            hooker, "private static void enterProviderCallerScope("
        )
        caller_scope = extract_java_method(
            hooker, "private static void enterCallerScope(int uid, int pid, String packageName)"
        )
        package_lookup = extract_java_method(
            hooker, "private static String packageNameForUid(int uid)"
        )
        self.assertIn("provider.getCallingPackage()", provider_scope)
        self.assertIn("enterCallerScope(uid, pid, packageName)", provider_scope)
        self.assertIn("enterCallerScope(uid, pid, packageName, null)", caller_scope)
        self.assertIn("nativeEnterCallerScope(uid, pid, packageName, captured)", hooker)
        self.assertNotIn("sharedUserIdForUid", hooker)
        self.assertIn("stack.peek().uid == uid", package_lookup)
        self.assertIn("packages.length == 1", package_lookup)
        query = read("java_src/org/srx/hook/PackageQuery.java")
        self.assertIn('fields[0].equals("S")', query)
        self.assertIn('packageCall(pm, "getPackageInfo", name, uid / 100000)', query)
        self.assertIn("info.applicationInfo.uid != uid", query)
        self.assertIn("info.sharedUserId", query)
        resolver = read("src/monitor.rs")
        self.assertIn('SourceIdentity::new(shared_user_id.to_string(), "shared_uid", "fallback")', resolver)

    def test_access_policy_rules_do_not_infer_anonymous_callers(self) -> None:
        attribution_sources = "\n".join(
            read(path)
            for path in (
                "src/config/merge.rs",
                "src/redirect/engine.rs",
                "src/redirect/engine/caller.rs",
                "src/hook/jni_query/rewrite.rs",
            )
        )
        for forbidden in (
            "resolve_read_only_package_by_path_for_user",
            "PackagePathMatchMode::ReadOnly",
            "has_system_writer_read_only_owner_hint",
            "resolve_read_only_owner_package_by_path",
            "resolve_read_only_path_owner_context",
            "read-only path infer",
        ):
            self.assertNotIn(forbidden, attribution_sources)

    def test_attribution_intermediate_packages_keep_picker_ui_as_source(self) -> None:
        """归因用「中间层」判定不得把文件/照片选择器当成中间层丢弃。

        回归背景（2026-11-04 HyperOS A16 实测）：一份日志里 941 条记录全部落成未知，
        路径都是 `Pictures/.thumbnails/thumb*.tmp`，caller_uid 明确指向
        `com.android.photopicker`（单包、uid 唯一）。根因是 specialize 用来决定
        「不要给这些进程装 hook」的那份 UI 包名单被复用进了归因链：命中即当作中间层
        丢弃，于是真实发起方被抹掉。选择器自己写缩略图，它就是发起方。

        这里锁定两条边界：归因判定不含 UI 名单；而「要不要装 hook」「能不能访问别人
        私有目录」这类决策仍按原名单处理。
        """
        policy = read("src/redirect/policy.rs")
        attribution_fn = extract_fn(policy, "is_attribution_intermediate_package")
        self.assertIn("is_media_provider_candidate", attribution_fn)
        self.assertIn("is_file_monitor_bridge_package", attribution_fn)
        self.assertNotIn("is_file_monitor_ui_package", attribution_fn)

        hook_install_fn = extract_fn(policy, "is_media_intermediate_package")
        self.assertIn("is_file_monitor_ui_package", hook_install_fn)

    def test_intermediate_ebpf_events_never_fall_back_to_owner_uid(self) -> None:
        """eBPF 中间层代写事件反查 miss 必须丢弃，不得兜底到文件属主归属。

        回归背景（2026-12-05 ishtar）：MIUI daemon 打开 miservice 创建的
        `result_reason` 文件，MP 代写事件反查 miss 后被 resolve_monitor_identity
        的兜底链落成 owner_uid（backend 文件属主），与相邻 provider_open 记录的
        com.miui.daemon 归属同屏冲突。中间层代写的归属只来自请求提示反查链；
        文件属主是「历史上谁创建的」，不是「本次谁发起的」。
        """
        events = read("src/daemon_monitor/events.rs")
        emit_fn = extract_fn(events, "emit_ebpf_observation")
        self.assertIn('resolve_recent_path_caller_identity(display_path, "ebpf")', emit_fn)
        # 空包分支（root/系统 uid）仍允许走一次完整兜底链（root 直写取证依赖
        # owner_uid）；中间层分支必须只走反查链，因此全函数至多出现一次兜底调用。
        self.assertLessEqual(
            emit_fn.count("resolve_monitor_identity("),
            1,
            "emit_ebpf_observation 的中间层分支不得再走 resolve_monitor_identity 兜底链",
        )

    def test_public_root_skips_media_provider_fallback_identity(self) -> None:
        """公共根链对 media_provider_fallback 身份必须丢弃。

        回归背景（2026-12-05 ishtar）：MP 打开 MIUI 互传目录 Mirror/MainCache
        反查不出归属，fallback 身份被放行显示为观察记录。MP/系统 uid 的自身
        维护动作不是「谁动了用户存储」的来源；与 emit_ebpf_observation 中间层
        「归属不出即丢弃」的语义对齐。allowed_real_path / read_only_path 链
        不经过本函数，fallback 行为不变。
        """
        events = read("src/daemon_monitor/events.rs")
        skip_fn = extract_fn(events, "should_skip_public_root_event_identity")
        self.assertIn("if is_media_provider_fallback_identity(identity) {", skip_fn)
        self.assertIn("return true;", skip_fn)

    def test_attribution_sites_use_attribution_variant(self) -> None:
        """归因站点必须用归因专用判定，FUSE 访问决策仍用含 UI 名单的原判定。"""
        for path in (
            "src/monitor.rs",
            "src/monitor/source_hint.rs",
            "src/hook/monitor.rs",
            "src/daemon_monitor/events.rs",
        ):
            source = read(path)
            self.assertNotIn("policy::is_media_intermediate_package", source, path)
            self.assertIn("policy::is_attribution_intermediate_package", source, path)

        fuse_access = read("src/hook/media_fuse.rs")
        self.assertIn("policy::is_media_intermediate_package", fuse_access)
        self.assertNotIn("policy::is_attribution_intermediate_package", fuse_access)

    def test_ownership_bearing_caller_hints_remain_available(self) -> None:
        merge = read("src/config/merge.rs")
        caller = read("src/redirect/engine/caller.rs")
        engine = read("src/redirect/engine.rs")
        rewrite = read("src/hook/jni_query/rewrite.rs")

        self.assertIn("resolve_mapping_request_package_by_path_for_user", merge)
        self.assertIn("resolve_mapping_request_caller_context", rewrite)
        self.assertIn("infer_recent_path_caller_identity", caller)
        self.assertIn("has_system_writer_recent_public_caller_hint", engine)
        self.assertIn("resolve_android_private_path_owner", caller)

    def test_public_media_collection_children_are_not_ownership_hints(self) -> None:
        """公共媒体子目录不得被当作应用所有权提示。

        回归背景：判定式原先只要路径存在第二级就返回真，`DCIM/Camera` 因此被认领
        为「携带所有权」。任何应用往该目录的保存都由 MediaProvider 代写，配置了
        以它为源映射的应用会把所有应用的保存一起收走，图片被写进自己的映射目标，
        发起应用回读失败。这里锁定「公共集合根 + 公共媒体子目录」的组合不携带所有权。
        """
        merge = read("src/config/merge.rs")
        hint_fn = extract_fn(merge, "is_specific_storage_owner_hint")

        self.assertIn("is_public_media_collection_child", hint_fn)
        self.assertNotIn("segments.next().is_some()", hint_fn)

        child_fn = extract_fn(merge, "is_public_media_collection_child")
        for segment in ("camera", "screenshot", "screenshots"):
            self.assertIn(segment, child_fn)

    def test_proxied_write_prefers_recent_caller_hint_before_mapping(self) -> None:
        """代写归属必须先查真实调用方提示，再回退到配置映射反推。

        回归背景：MediaProvider 提交 pending 文件时以自身身份发起，没有 binder
        调用方；若直接按配置反推归属，公共目录上的并发保存会互相串味。因此归属
        解析的第一顺位必须是按路径登记的真实调用方提示，配置映射只作兜底。
        """
        rewrite = read("src/hook/jni_query/rewrite.rs")
        resolver = extract_fn(rewrite, "resolve_proxied_write_caller_context")

        self.assertIn("resolve_path_hint_caller_context", resolver)
        self.assertIn("resolve_mapping_request_caller_context", resolver)
        self.assertLess(
            resolver.index("resolve_path_hint_caller_context"),
            resolver.index("resolve_mapping_request_caller_context"),
        )

        hint_ctx = extract_fn(rewrite, "resolve_path_hint_caller_context")
        self.assertIn("infer_recent_path_caller_identity", hint_ctx)
        self.assertIn("is_system_writer_package", hint_ctx)
        self.assertIn("ANDROID_APP_UID_START", hint_ctx)

        context = rewrite[
            rewrite.index("fn resolve_storage_caller_context") : rewrite.index(
                "fn resolve_mapping_request_caller_context"
            )
        ]
        system_writer_branch = context[
            context.index("let system_writer = is_system_writer_uid(caller_uid);") : context.index(
                "let caller_package = resolve_caller_package(caller_uid, path_text);"
            )
        ]
        self.assertIn("resolve_proxied_write_caller_context", system_writer_branch)
        self.assertNotIn("resolve_mapping_request_caller_context", system_writer_branch)

    def test_mapping_target_owner_is_used_before_system_writer_fallback(self) -> None:
        caller = read("src/redirect/engine/caller.rs")
        resolver = caller[
            caller.index("fn resolve_mapping_request_owner_package_by_path") : caller.index(
                "fn should_query_download_owner_for_writer"
            )
        ]

        self.assertIn("resolve_mapping_request_package_by_path_for_user", resolver)
        self.assertIn("resolve_mapping_target_package_by_path_for_user", resolver)
        self.assertIn("if !request_owner.is_empty()", resolver)

    def test_private_mapping_share_keeps_owner_context_for_external_openers(self) -> None:
        rewrite = read("src/hook/jni_query/rewrite.rs")
        context = rewrite[
            rewrite.index("fn resolve_storage_caller_context") : rewrite.index(
                "fn resolve_mapping_request_caller_context"
            )
        ]

        self.assertIn("extract_android_private_path_owner", context)
        self.assertIn("resolve_mapping_request_caller_context(user_id, caller_uid, path_text, true)", context)
        self.assertIn("private_owner", context)

    def test_private_mapping_alias_repairs_public_target_file_access(self) -> None:
        runtime = read("src/hook/runtime.rs")
        open_hook = read("src/hook/ops/open.rs")
        self.assertIn("fix_mapped_private_alias_access", runtime)
        self.assertIn("mode | 0o006", runtime)
        self.assertGreaterEqual(open_hook.count("fix_mapped_private_alias_access"), 2)

    def test_download_owner_package_is_bound_to_row_uid_and_user(self) -> None:
        source = read("src/monitor/download_owner.rs")
        lookup = extract_fn(source, "query_download_owner_identity_impl")
        resolve = extract_fn(source, "infer_download_owner_identity_by_path")
        validate = extract_fn(source, "download_owner_identity_matches")
        uid_match = extract_fn(source, "package_uid_matches_download_row")

        self.assertIn('["notificationpackage", "uid"]', lookup)
        self.assertIn("read_download_owner_rows(env, cursor_class, cursor)", lookup)
        self.assertIn("!policy::is_system_writer_package(&owner.0)", resolve)
        self.assertIn("unique_download_owner(rows)", extract_fn(source, "read_download_owner_rows"))
        self.assertNotIn("DownloadOwnerCache", source)
        self.assertNotIn("resolve_package_by_uid", source)
        self.assertEqual(1, resolve.count("download_owner_identity_matches"))
        self.assertIn("get_fresh_uid_for_package_in_user", validate)
        self.assertIn("package_uid == row_uid", uid_match)
        self.assertIn("user_id_from_uid(row_uid) == expected_user_id", uid_match)
        owner_rows = extract_fn(source, "read_download_owner_rows")
        self.assertIn('"moveToNext"', owner_rows)
        self.assertIn("unique_download_owner(rows)", owner_rows)
        self.assertNotIn("CACHE_TTL_MS", source)
        self.assertNotIn("QUERY_RATE_LIMIT_PER_SECOND", source)
        self.assertIn(
            "infer_download_owner_identity_by_path(normalized_path, user_id)",
            read("src/redirect/engine/caller.rs"),
        )
        self.assertIn(
            "infer_download_owner_identity_by_path(path_text, user_id)",
            read("src/hook/jni_query/rewrite.rs"),
        )

    def test_deferred_media_path_uses_the_bound_package_hint(self) -> None:
        hooker = read("java_src/org/srx/hook/Hooker.java")
        enter_scope = extract_java_method(
            hooker, "private static boolean enterDirectoryCallerScope("
        )
        rewrite_values = extract_java_method(
            hooker, "private static String rewriteStoragePathForValues("
        )
        direct_path = extract_java_method(
            hooker, "private static String resolveMediaStoreDirectPathForValues("
        )
        record_directory = extract_java_method(
            hooker, "private static void recordProviderDirectoryPath("
        )

        self.assertIn("uid == android.os.Process.myUid() && pid == android.os.Process.myPid()", enter_scope)
        self.assertIn("enterCallerScope(identity.uid, identity.pid, identity.packageName, identity.snapshot)", enter_scope)
        self.assertIn("enterCallerScope(uid, pid)", enter_scope)
        self.assertIn("enterDirectoryCallerScope(path)", rewrite_values)
        self.assertIn("finally", rewrite_values)
        self.assertIn("exitCallerScope()", rewrite_values)
        self.assertIn("enterDirectoryCallerScope(path)", direct_path)
        self.assertIn("finally", direct_path)
        self.assertIn("exitCallerScope()", direct_path)
        self.assertIn("packageNameForPath(path, callerUid)", record_directory)
        self.assertIn(
            '"/data/media/"',
            extract_java_method(hooker, "private static String mediaDirectoryCallerPath("),
        )

    def test_proc_request_identity_never_uses_a_different_process_credential(self) -> None:
        identity = read("src/platform/proc_identity.rs")
        request_identity = extract_fn(identity, "read_proc_identity_for_request")
        resolve_request = extract_fn(identity, "resolve_request_package")

        self.assertIn("resolve_request_package(&cmdline, request_uid", request_identity)
        self.assertIn("resolve_launching_app_by_process_group(pid, request_uid)", request_identity)
        self.assertIn("packages_for_uid(request_uid)", request_identity)
        self.assertLess(request_identity.index("read_request_task"), request_identity.index("packages_for_uid(request_uid)"))
        self.assertIn("request_uid_is_task_credential", extract_fn(identity, "read_request_task"))
        self.assertIn("packages.len() != 1", extract_fn(identity, "unique_request_package"))
        self.assertNotIn("uids.iter().find_map", request_identity)
        self.assertIn("package_uid(&package) == request_uid", resolve_request)
        self.assertIn("request_package_must_match_the_uid_used_by_that_operation", read("tests/native-unit/proc_identity.rs"))

    def test_path_hint_conflicts_are_not_resolved_by_recency(self) -> None:
        source = read("src/monitor/source_hint.rs")
        start = source.index("fn infer_from_path_hints<'a>")
        end = source.index("#[derive(Default)]", start)
        infer = source[start:end]

        self.assertIn("let package_name = matching.first()?.package_name.as_str()", infer)
        self.assertIn("hint.package_name != package_name", infer)
        self.assertIn("return None", infer)
        self.assertIn("conflicting_packages_for_one_path_remain_unresolved", read("tests/native-unit/source_hint.rs"))

    def test_media_file_columns_keep_mapping_during_pending_publish(self) -> None:
        hooker = read("java_src/org/srx/hook/Hooker.java")
        callback = hooker[
            hooker.index("public Object providerMediaFileColumnCallback") : hooker.index(
                "private static void restoreContentValue"
            )
        ]
        self.assertIn('!"update".equals(mutationMethod)', callback)

    def test_known_callers_still_apply_their_read_only_policy(self) -> None:
        policy = read("src/redirect/engine/policy.rs")
        writer = read("src/redirect/writer.rs")

        self.assertIn("read_only_check_path_by_caller_paths", policy)
        self.assertIn("CallerRealPathKind::ReadOnly", writer)
        self.assertIn("inferred_uid != *effective_caller_uid", writer)
        self.assertIn("policy::is_system_writer_package(effective_caller_package)", writer)

    def test_private_hint_inference_reuses_one_lazy_package_snapshot(self) -> None:
        source = read("src/monitor/source_hint.rs")
        infer = source[source.index("fn infer_from_hints") : source.index("fn infer_from_path_hints")]
        matcher = source[
            source.index("fn resolve_matching_hint(") : source.index("fn private_hint_window_ms(")
        ]
        resolver = source[
            source.index("fn infer_package_by_private_path_tokens(") : source.index(
                "fn read_running_packages()"
            )
        ]

        self.assertIn("PackageInferenceSnapshot::default()", infer)
        self.assertIn("resolve_matching_hint", infer)
        self.assertNotIn("infer_package_by_private_path_tokens", infer)
        self.assertEqual(1, matcher.count("infer_package_by_private_path_tokens"))
        self.assertIn("snapshot.shared_uid_cache_refreshed", resolver)
        self.assertIn("snapshot.running_packages.is_none()", resolver)
        self.assertNotIn('read_dir("/proc")', resolver)

    def test_provider_directory_registration_only_affects_queries(self) -> None:
        java = read("java_src/org/srx/hook/Hooker.java")
        jni = read("src/java_hook/hooker_class.rs")
        directory = read("src/hook/ops/mutation/dir.rs")

        callback = java[
            java.index("public Object providerDirectoryCallback") : java.index(
                "public Object providerFileParentCallback"
            )
        ]
        mutation = java[
            java.index("public Object providerMutationCallback") : java.index(
                "public Object providerFuseCallback"
            )
        ]
        self.assertIn("created || directDirectory.isDirectory()", callback)
        self.assertIn("rememberProviderRedirectSourceDirectory(sourcePath, directPath)", callback)
        self.assertIn('b"rememberProviderRedirectSourceDirectory\\0"', jni)
        self.assertIn(
            "redirectEnabled ? callBackup(args) : callBackupWithProviderPassthrough(args)",
            mutation,
        )
        self.assertIn("enterProviderVirtualScope()", mutation)
        self.assertIn("exitProviderVirtualScope()", mutation)
        for scope in ("passthrough", "virtual_scope"):
            name = f"exit_provider_{scope}"
            self.assertEqual(extract_fn(jni, name).split("{", 1)[1].strip(), f"crate::hook::{name}();\n}}")
        self.assertIn("remember_provider_redirect_source_directory", jni)
        self.assertIn("is_public_default_sandbox_redirect(source_path, target_path)", directory)
        self.assertNotIn("cleanup_empty_redirect_source_dir", extract_fn(directory, "handle_mkdir_like<F>"))

    def test_disabled_provider_open_does_not_enter_mapped_file_branch(self) -> None:
        java = read("java_src/org/srx/hook/Hooker.java")
        callback = java[
            java.index("public Object providerOpenCallback") : java.index(
                "public Object providerMutationCallback"
            )
        ]
        disabled_branch = callback[
            callback.index("if (!redirectEnabled)") : callback.index(
                "captureMediaSourceFileDescriptor", callback.index("if (!redirectEnabled)")
            )
        ]
        self.assertNotIn("tryOpenMappedMediaFile", disabled_branch)
        self.assertIn("callBackupPassthrough(args)", disabled_branch)

    def test_public_media_store_values_fall_back_to_physical_storage(self) -> None:
        java = read("java_src/org/srx/hook/Hooker.java")
        resolver = java[
            java.index("private static String resolveMediaStoreDirectPathForValues") : java.index(
                "private static String mediaStorePhysicalRoot"
            )
        ]

        self.assertIn("isRedirectEnabledForCallerUid(callerUid)", resolver)
        self.assertIn("isSafePublicMediaValuePath(path)", resolver)
        self.assertIn("directPath = mediaStorePublicPhysicalFallback(path, callerUid)", resolver)
        self.assertIn("return physicalPath", resolver)
        self.assertNotIn("normalizeRelativeDataPath(path, callerUid)", resolver)

    def test_public_media_store_fallback_follows_parent_redirect_target(self) -> None:
        java = read("java_src/org/srx/hook/Hooker.java")
        fallback = java[
            java.index("private static String mediaStorePublicPhysicalFallback") : java.index(
                "private static String mediaStorePhysicalRoot"
            )
        ]

        # MediaProvider 在 insert 期间用 .pending-<随机>-<文件名> 构造结果文件，native 重写未必
        # 为这个临时名返回目标。回退若直接落到公共物理目录，mkdir 仍会被 native 改写进沙箱，
        # 公共目录实际不存在，pending 文件创建失败会让 insert 返回 null。
        self.assertIn("resolveMediaStoreDirectPath(parent, callerUid)", fallback)
        self.assertIn("isSrxSandboxFallbackPath(parentTarget, callerUid)", fallback)
        self.assertIn('candidate = parentTarget + "/" + value.substring(end + 1)', fallback)

    def test_enotconn_cleanup_detaches_owned_dead_fuse_mount(self) -> None:
        rust = read("src/fuse_redirect/config.rs")
        # 区间到 mount_ownership 为止：覆盖 finish_failed_session / detach_mount_point /
        # is_already_unmounted_errno 三个收尾判定。原结尾标记是 scoped 挂载源前缀常量，
        # 挂载源原生化后该常量已删除（源不再参与归属判定），改用下一个稳定锚点。
        cleanup = rust[
            rust.index("fn finish_failed_session") : rust.index("fn mount_ownership(")
        ]

        self.assertIn("if app_exited || is_already_unmounted_errno(error_no)", cleanup)
        self.assertIn("if detach_mount_point(mount_point, identity)", cleanup)
        self.assertIn("matches!(error_no, libc::EINVAL | libc::ENOENT)", cleanup)


    def test_should_passthrough_provider_allowed_parent_mkdir_boundary_guard(self) -> None:
        # 静态边界守卫：直接读取 src/hook/ops/mutation/dir.rs 中真实函数的条件，逐维度确认
        # should_passthrough_provider_allowed_parent_mkdir 的边界没有被改坏。即便 rustc harness
        # 没有执行，这一层也能在条件结构被回退（例如 virtual 作用域被移除）时报警。
        directory = read("src/hook/ops/mutation/dir.rs")
        fn = extract_fn(directory, "should_passthrough_provider_allowed_parent_mkdir")

        # redirect 是前提：非 redirect 直接放行 false。
        self.assertIn("!redirect_result.is_redirect()", fn)
        # mapping 重定向不走该分支。
        self.assertIn("redirect_result.is_mapping", fn)
        # 系统代写预装模式同样执行 mkdir 策略，不能独立禁用祖先放行。
        self.assertNotIn("hub.is_monitor_only()", fn)
        # 修复点：作用域条件必须同时接受 passthrough 与 virtual，且以 `!(A || B)` 形式表达。
        # 只要 is_provider_virtual_scope_active 出现在函数里，就说明 virtual-only 仍被放行，
        # 回退成「仅 passthrough」会让该标识符消失。
        self.assertIn("is_provider_passthrough_active()", fn)
        self.assertIn("is_provider_virtual_scope_active()", fn)
        normalized_scope = " ".join(
            "!(crate::hook::is_provider_passthrough_active() || crate::hook::is_provider_virtual_scope_active())".split()
        )
        self.assertIn(normalized_scope, " ".join(fn.split()))
        # 仅 system-writer 包才走该分支。
        self.assertIn("policy::is_system_writer_package", fn)
        # caller 必须非空且路径是其放行真实路径的父级。
        self.assertIn("hub.get_current_caller_package()", fn)
        self.assertIn("!caller_package.is_empty()", fn)
        self.assertIn("is_path_parent_of_caller_allowed_real_path", fn)

    def test_should_passthrough_provider_allowed_parent_mkdir_executed(self) -> None:
        # 从真实源码抽取整个 fn，注入 harness 模板后由 rustc 独立编译运行边界真值表。
        # 项目禁止在 src/ 内新增内联 Rust 测试，因此 harness 放在 .github/tests/harness/ 由
        # rustc 独立编译运行。模板只含真实模块桩与类型，绝不抄写实现——真正执行的是抽取到的源码。
        if not HARNESS.exists():
            self.skipTest(f"harness 模板缺失: {HARNESS}")
        rustc = shutil.which("rustc")
        if rustc is None:
            self.skipTest(
                "rustc 不可用：未编译执行 stub harness，仅静态边界守卫生效 "
                "(test_should_passthrough_provider_allowed_parent_mkdir_boundary_guard)"
            )

        directory = read("src/hook/ops/mutation/dir.rs")
        fn_src = extract_fn(directory, "should_passthrough_provider_allowed_parent_mkdir")
        template = HARNESS.read_text(encoding="utf-8")
        harness_src = build_harness(template, fn_src)

        # Windows 上 Defender 会短暂锁定刚退出的新编译 exe，清理可能报
        # WinError 32；断言已全部完成，清理失败不应误报为测试失败。
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            harness_path = os.path.join(tmp, "harness.rs")
            Path(harness_path).write_text(harness_src, encoding="utf-8")
            bin_path = os.path.join(tmp, "passthrough_harness")
            compile_proc = subprocess.run(
                [rustc, harness_path, "-O", "-o", bin_path],
                capture_output=True,
                text=True,
            )
            if compile_proc.returncode != 0:
                self.fail(
                    "harness 编译失败:\n" + compile_proc.stdout + compile_proc.stderr
                )
            run_proc = subprocess.run([bin_path], capture_output=True, text=True)
            print(run_proc.stdout)
            self.assertEqual(
                run_proc.returncode,
                0,
                "harness 边界用例未全部通过:\n" + run_proc.stdout + run_proc.stderr,
            )
            self.assertIn("ALL", run_proc.stdout)

            # 恢复旧的模式拒绝条件，必须在实际运行时击中两个系统代写预装用例。
            monitor_mutated = fn_src.replace(
                "|| redirect_result.is_mapping",
                "|| redirect_result.is_mapping || hub.is_monitor_only()",
                1,
            )
            self.assertNotEqual(monitor_mutated, fn_src)
            monitor_path = os.path.join(tmp, "harness_monitor_mutated.rs")
            Path(monitor_path).write_text(build_harness(template, monitor_mutated), encoding="utf-8")
            monitor_bin = os.path.join(tmp, "monitor_harness_mutated")
            monitor_compile = subprocess.run(
                [rustc, monitor_path, "-O", "-o", monitor_bin],
                capture_output=True, text=True,
            )
            self.assertEqual(monitor_compile.returncode, 0, monitor_compile.stderr)
            monitor_run = subprocess.run([monitor_bin], capture_output=True, text=True)
            self.assertNotEqual(monitor_run.returncode, 0)
            self.assertIn("FAIL monitor_writer_passthrough_true", monitor_run.stdout)
            self.assertIn("FAIL monitor_writer_virtual_true", monitor_run.stdout)

            # 反向验证：在内存里去掉 virtual 分支再编译运行，必须非 0。
            # 若 harness 只是空壳，去掉 virtual 分支后仍会通过；只有真正执行原函数时，
            # virtual-only 用例才会从 TRUE 变 FALSE，使 harness 退出码非 0。
            mutated = remove_virtual_branch(fn_src)
            mutated_src = build_harness(template, mutated)
            mutated_path = os.path.join(tmp, "harness_mutated.rs")
            Path(mutated_path).write_text(mutated_src, encoding="utf-8")
            mutated_bin = os.path.join(tmp, "passthrough_harness_mutated")
            mut_compile = subprocess.run(
                [rustc, mutated_path, "-O", "-o", mutated_bin],
                capture_output=True,
                text=True,
            )
            if mut_compile.returncode != 0:
                self.fail(
                    "反向验证 harness 编译失败:\n"
                    + mut_compile.stdout
                    + mut_compile.stderr
                )
            mut_run = subprocess.run([mutated_bin], capture_output=True, text=True)
            print(mut_run.stdout)
            self.assertNotEqual(
                mut_run.returncode,
                0,
                "反向验证失败：去掉 virtual 分支后边界用例仍全部通过，"
                "说明 harness 没有真正验证原函数",
            )


    def test_own_android_private_path_access_boundary_guard(self) -> None:
        # 静态边界守卫：should_allow_own_android_private_path_access 的放行条件缺一不可——
        # 2026-09 真机报障（微信/QQ 打开自身私有目录内文件报“权限有问题”）的修复点就在
        # 这条判定链。任何一维被回退（owner 相等性、用户一致性、系统写入/媒体中间包排除、
        # 存储 uid 区间）都应在这里报警，而不是等真机再次进入绑定缺失状态。
        # 2026-10-25 起（3edee7f6，公开 issue #2）：Android/media/<pkg> 子树对同 user
        # 的应用 uid 恢复原生共享语义（Sen 这类插件读宿主 media 目录），data/obb 两个
        # 目录维持属主私有的判定不变。
        media_fuse = read("src/hook/media_fuse.rs")
        fn = extract_fn(media_fuse, "should_allow_own_android_private_path_access")

        # 调用 uid 必须达到应用区间。
        self.assertIn("caller_uid < writer::ANDROID_APP_UID_START", fn)
        # 路径必须归一化为 /storage/emulated/ 前缀。
        self.assertIn("normalize_storage_path(path)", fn)
        # 路径 user 与调用 uid 折算的 user 必须一致。
        self.assertIn("paths::extract_user_id_from_storage_path", fn)
        self.assertIn("platform::user_id_from_uid(caller_uid) != user_id", fn)
        # 目录所属包解析 + 系统写入包与媒体中间包排除。
        self.assertIn("paths::extract_android_private_path_owner", fn)
        self.assertIn("policy::is_media_intermediate_package", fn)
        self.assertIn("policy::is_system_writer_package", fn)
        # 放行链：owner uid 在应用区间内，且要么 owner 相等（data/obb 私有语义），
        # 要么 media 子树对同 user 应用 uid 放行（原生共享语义）。
        self.assertIn("owner_uid >= writer::ANDROID_APP_UID_START", fn)
        self.assertIn("owner_uid == caller_uid", fn)
        self.assertIn("is_media_subtree && caller_uid >= writer::ANDROID_APP_UID_START", fn)

        # 链路接线守卫：判定必须在 native bridge 的 accessible 链尾生效，且 hook.rs 导出
        # 对应 C ABI；任何一环被移除，真机报障会原样复发。
        bridge = read("native/srx_lsplant_bridge.cpp")
        chain = bridge[
            bridge.index("bool ShouldAllowSrxAccessiblePath(") : bridge.index(
                "bool SrxFuseFixIsAppAccessiblePath("
            )
        ]
        self.assertIn("ShouldAllowOwnAndroidPrivatePathAccess", chain)
        hook = read("src/hook.rs")
        self.assertIn("srx_should_allow_fuse_own_android_private_path_access", hook)
        self.assertIn("should_allow_own_android_private_path_access", hook)

    def test_own_android_private_path_access_executed(self) -> None:
        # 从真实源码抽取 should_allow_own_android_private_path_access 及其纯函数依赖，
        # 注入 harness 模板后由 rustc 独立编译运行边界真值表；uid 查询与包名集合用桩。
        if not OWN_PRIVATE_HARNESS.exists():
            self.skipTest(f"harness 模板缺失: {OWN_PRIVATE_HARNESS}")
        rustc = shutil.which("rustc")
        if rustc is None:
            self.skipTest(
                "rustc 不可用：未编译执行 own-private harness，仅静态边界守卫生效 "
                "(test_own_android_private_path_access_boundary_guard)"
            )

        media_fuse_src = read("src/hook/media_fuse.rs")
        paths_src = read_paths_module()
        # 抽取落在 harness 的 `pub mod paths` 里，被 media_fuse 侧函数跨模块调用；
        # extract_fn 从 "fn name(" 起抽取会丢掉源码里的 `pub ` 前缀，这里补回。
        def pubify(fn_src: str) -> str:
            return fn_src if fn_src.startswith("pub ") else "pub " + fn_src

        media_fuse_fns = "\n".join(
            [
                extract_fn(media_fuse_src, "should_allow_own_android_private_path_access"),
                extract_fn(media_fuse_src, "normalize_storage_path"),
                extract_fn(media_fuse_src, "resolve_private_owner_uid"),
            ]
        )
        paths_fns = "\n".join(
            [
                pubify(extract_fn(paths_src, "extract_user_id_from_storage_path")),
                pubify(extract_fn(paths_src, "extract_android_private_path_owner")),
                pubify(extract_fn(paths_src, "is_valid_package_name")),
            ]
        )

        template = OWN_PRIVATE_HARNESS.read_text(encoding="utf-8")
        harness_src = template
        for placeholder, body in (
            ("// __INJECT_PATHS__", paths_fns),
            ("// __INJECT_MEDIA_FUSE__", media_fuse_fns),
        ):
            if placeholder not in harness_src:
                self.fail(f"harness 模板缺少占位符: {placeholder}")
            harness_src = harness_src.replace(placeholder, body)
        # 把抽取函数里的 `log::debug!` 改成 crate 根的 `debug!`（模板用 #[macro_use] 提供）。
        harness_src = harness_src.replace("log::debug!", "debug!")
        # 后续断言与反向验证替换都以替换后的注入文本为基准：模板里已不存在
        # 含 `log::debug!` 的原始函数文本。
        injected_media_fuse_fns = media_fuse_fns.replace("log::debug!", "debug!")

        # Windows 上 Defender 会短暂锁定刚退出的新编译 exe，清理可能报
        # WinError 32；断言已全部完成，清理失败不应误报为测试失败。
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            harness_path = os.path.join(tmp, "harness.rs")
            Path(harness_path).write_text(harness_src, encoding="utf-8")
            bin_path = os.path.join(tmp, "own_private_harness")
            compile_proc = subprocess.run(
                [rustc, harness_path, "-O", "-o", bin_path],
                capture_output=True,
                text=True,
            )
            if compile_proc.returncode != 0:
                self.fail(
                    "harness 编译失败:\n" + compile_proc.stdout + compile_proc.stderr
                )
            run_proc = subprocess.run([bin_path], capture_output=True, text=True)
            print(run_proc.stdout)
            self.assertEqual(
                run_proc.returncode,
                0,
                "harness 边界用例未全部通过:\n" + run_proc.stdout + run_proc.stderr,
            )
            self.assertIn("ALL", run_proc.stdout)

            # 反向验证：改坏整条放行链（owner 相等 + media 共享，等效于修复合入前的
            # 形态）后，owner 放行与 media 共享用例必须从通过变失败，退出码非 0。
            # 若 harness 只是空壳，改坏后仍会全过。
            mutated = injected_media_fuse_fns.replace(
                "let allowed = owner_uid >= writer::ANDROID_APP_UID_START\n"
                "        && (owner_uid == caller_uid\n"
                "            || (is_media_subtree && caller_uid >= writer::ANDROID_APP_UID_START));",
                "let allowed = false;",
            )
            self.assertNotEqual(mutated, injected_media_fuse_fns)
            self.assertIn(injected_media_fuse_fns, harness_src)
            mutated_src = harness_src.replace(injected_media_fuse_fns, mutated)
            mutated_path = os.path.join(tmp, "harness_mutated.rs")
            Path(mutated_path).write_text(mutated_src, encoding="utf-8")
            mutated_bin = os.path.join(tmp, "own_private_harness_mutated")
            mut_compile = subprocess.run(
                [rustc, mutated_path, "-O", "-o", mutated_bin],
                capture_output=True,
                text=True,
            )
            if mut_compile.returncode != 0:
                self.fail(
                    "反向验证 harness 编译失败:\n"
                    + mut_compile.stdout
                    + mut_compile.stderr
                )
            mut_run = subprocess.run([mutated_bin], capture_output=True, text=True)
            print(mut_run.stdout)
            self.assertNotEqual(
                mut_run.returncode,
                0,
                "反向验证失败：改坏 owner 相等判定后边界用例仍全部通过，"
                "说明 harness 没有真正验证原函数",
            )
            self.assertIn("FAIL own_media_owner_allowed", mut_run.stdout)
            self.assertIn("FAIL own_data_owner_allowed", mut_run.stdout)
            self.assertIn("FAIL own_obb_owner_allowed", mut_run.stdout)
            self.assertIn("FAIL foreign_media_subtree_allowed", mut_run.stdout)

    def test_redirect_parent_chain_blocks_target_self_nesting(self) -> None:
        """重定向父链创建必须先过目标自嵌套绊线。

        历史事故：readlink 反解回归窗口（已修复）曾让 MediaStore 往返把目标显示
        形态 `Android/data/<pkg>/sdcard` 再次送入改写，每轮深一层；父链的
        mkdir -p 把中间层全部物理创建，测试应用私有树一晚长出 284 层空目录，
        监视树重建被拖死（场景 24/25/27 全灭）。绊线要求：目标段在改写结果
        路径中出现两次即判定自嵌套，跳过父链创建并以告警日志留痕，操作以
        ENOENT 自然失败，让回归在场景断言层响亮暴露而不是静默长树。
        """
        runtime = read("src/hook/runtime.rs")
        ensure_fn = extract_fn(runtime, "ensure_redirect_parent_dirs")
        self.assertIn(
            "redirect_parent_chain_contains_target_cycle",
            ensure_fn,
            "ensure_redirect_parent_dirs 缺少目标自嵌套绊线调用",
        )
        # 绊线必须在任何父链创建之前执行，否则链已经创建再告警没有防护意义。
        self.assertLess(
            ensure_fn.index("redirect_parent_chain_contains_target_cycle"),
            ensure_fn.index("create_storage_parent_dirs_recursive"),
            "目标自嵌套绊线必须先于父链创建执行",
        )
        cycle_fn = extract_fn(runtime, "redirect_parent_chain_contains_target_cycle")
        self.assertIn("resolve_system_writer_redirect_target", cycle_fn)
        self.assertIn("path.matches(target_segment).count()", cycle_fn)
        self.assertIn("occurrences >= 2", cycle_fn)
        # 绊线命中必须直接返回（跳过创建），不能只告警不拦截。
        guard_block = cycle_fn[
            cycle_fn.index("let occurrences") : cycle_fn.index("\n    false\n}")
        ]
        self.assertIn("return true", guard_block)


    def test_cross_thread_caller_evidence_is_record_only(self) -> None:
        """跨线程 binder 证据只补监视记录，不参与重定向判定。

        背景（2026-11-05 HyperOS A16 实测）：MediaProvider 的 `Transport#insert` 在
        binder 线程上建目录，而同一次写入的 FUSE 请求由 FuseDaemon 处理，两者不是同一个
        线程。Java 侧在 provider 入口登记调用方包名，记录侧只按匹配的 uid/pid 取回；
        冲突和过期证据不得猜测。重定向仍使用当前线程内的显式调用方上下文。
        """
        context = read("src/hook/context.rs")
        record_fn = extract_fn(context, "record_caller_evidence")
        self.assertIn("cross_thread_caller(direct, pid)", record_fn)
        self.assertIn("cross_thread_caller(fuse_uid, fuse_pid)", record_fn)
        record_identity_fn = extract_fn(context, "record_caller_identity_with_evidence")
        self.assertIn("record_caller_evidence()", record_identity_fn)
        self.assertIn("Option<RequestIdentity>", record_identity_fn)
        self.assertIn("Some(caller.identity)", record_identity_fn)
        cache_fn = extract_fn(context, "remember_cross_thread_caller")
        self.assertIn("identity: identity.clone()", cache_fn)
        self.assertIn("caller.identity.same_task(identity)", cache_fn)
        self.assertNotIn("record_cross_thread_caller", context)
        # 重定向输入不得查询跨线程记录。
        monitor_fn = extract_fn(context, "get_effective_caller_uid_for_monitor")
        self.assertNotIn("cross_thread", monitor_fn)

    def test_cross_thread_records_mark_evidence_and_daemon_never_guesses_uid(self) -> None:
        """记录必须带证据来源标记，且 daemon 对多包 uid 一律放弃而不是猜一个。"""
        monitor = extract_fn(read("src/monitor.rs"), "monitor_request_extra")
        self.assertIn("caller_evidence=cross_thread", monitor)

        daemon = read("src/log_daemon/identity.rs")
        enrich_fn = extract_fn(daemon, "enrich_monitor_record_identity")
        self.assertIn('monitor_field(message, "caller_evidence")', enrich_fn)
        self.assertIn("read_proc_identity_for_request(pid, uid)", enrich_fn)
        self.assertIn('"medium"', enrich_fn)
        self.assertIn("identity.shared_user_id", enrich_fn)
        self.assertNotIn("resolve_package_from_pid", daemon)

    def test_budget_separates_not_attempted_from_real_failure(self) -> None:
        """「没试」不得计进失败预算，且预算耗尽后必须留探测窗口。

        attach_gate_closed 的含义是「这条规则本轮不是宿主接入候选」，与挂载是否可行
        无关；把它记成一次失败，会让开机风暴期的十余次判定把该应用整轮开机的重试
        机会烧光（2026-11-05 真机：com.oplus.sau 的沙盒因此永久退回 namespace bind，
        而 bind 无法表达一个并不存在的请求路径）。
        """
        session = read("src/fuse_session.rs")
        gate_fn = extract_fn(session, "counts_as_attempt_failure")
        self.assertIn("Self::AttachFailed", gate_fn)
        self.assertIn("Self::PolicyRegistrationFailed", gate_fn)
        self.assertNotIn("AttachGateClosed", gate_fn)

        for path in ("src/daemon_mount.rs", "src/lifecycle/companion_mount.rs"):
            source = read(path)
            self.assertIn(
                "reason.counts_as_attempt_failure()",
                source,
                f"{path} 必须按「是否真的尝试过」决定是否计入失败预算",
            )

        # 预算耗尽后窗口到期要放行探测，不能把整轮开机锁成终态。
        config = read("src/fuse_redirect/config.rs")
        budget_fn = extract_fn(config, "scope_budget_exhausted")
        self.assertIn("SCOPE_RETRY_WINDOW_MS", budget_fn)
        self.assertIn("scope_last_failure_ms", budget_fn)

    def test_decision_identity_uses_same_evidence_as_record(self) -> None:
        """决策期的源头身份必须与记录侧同源：内核请求头 pid，由 root 反查 /proc。

        不能按「哪个包的规则匹配这条路径」反推源头——那样一旦猜错，用户会照着错误
        的源头去配规则。这里锁定的是：快照未命中时同步问 daemon，且 daemon 侧只用
        /proc 与 PackageManager 的客观事实（多包 uid 一律不猜）。
        """
        caller = read("src/hook/caller.rs")
        resolve_fn = extract_fn(caller, "update_caller_package_for_current_thread")
        self.assertIn("daemon_identity_query::query_process_identity", resolve_fn)
        query = read("src/daemon_identity_query.rs")
        parse_fn = extract_fn(query, "parse_reply")
        for check in ("reply_pid != pid", "reply_uid != uid", "reply_nonce != nonce"):
            self.assertIn(check, parse_fn)
        self.assertIn("read_proc_identity_for_request", query)
        self.assertIn("recv_from_root", query)
        identity = read("src/platform/proc_identity.rs")
        self.assertIn("packages.len() != 1", extract_fn(identity, "unique_request_package"))

        # 回包方向的 SELinux 权限与询问方向同样必要，否则询问永远等不到答案。
        policy = read("assets/zygisk_module/sepolicy.rule")
        self.assertIn("allow magisk mediaprovider unix_dgram_socket sendto", policy)

    def test_process_group_lineage_is_strict(self) -> None:
        """native 子进程按内核进程组追溯发起应用，且只采信严格条件。

        应用 exec 出来的 helper 继承 `uid_<uid>/pid_<发起应用>` 进程组（父进程退出、被
        init 收养也不变），所以组首就是发起应用——多包 uid（1000 有 53 个包）也能精准
        归因，issue #2 的 sau 即属此类。守卫锁定三条：uid 段必须与进程 uid 相同；组首
        必须是本 uid 下真实存在的安装包；决策（daemon 回包）、pid 表与记录三处共用。
        """
        identity = read("src/platform/proc_identity.rs")
        parse_fn = extract_fn(identity, "parse_process_group_leader")
        self.assertIn("group_uid != uid", parse_fn)
        lineage_fn = extract_fn(identity, "resolve_launching_app_by_process_group")
        self.assertIn("leader == pid", lineage_fn)
        self.assertIn("leader_uid != uid", lineage_fn)
        self.assertIn("package_uid_matches(&leader_name, uid)", lineage_fn)
        package_uid_fn = extract_fn(identity, "package_uid_matches")
        self.assertIn("get_uid_for_package_in_user", package_uid_fn)
        self.assertIn("read_request_task(leader, uid)", lineage_fn)
        self.assertIn("task.same_task(after)", lineage_fn)
        self.assertIn("resolve_launching_app_by_process_group", extract_fn(identity, "read_proc_identity_for_request"))
        for path in ("src/daemon_identity_query.rs", "src/log_daemon/identity.rs"):
            self.assertIn("read_proc_identity_for_request", read(path))

    def test_system_uid_identity_is_revalidated_by_daemon(self) -> None:
        """系统 uid 的包名不能直接来自旧 pid 快照，daemon 必须核验当前进程身份。"""
        caller = read("src/hook/caller.rs")
        update_fn = extract_fn(caller, "update_caller_package_for_current_thread")
        self.assertIn("query_process_identity(pid, uid)", update_fn)
        self.assertIn("set_request_identity(Some(identity))", update_fn)
        monitor = extract_fn(read("src/monitor.rs"), "resolve_system_caller_package")
        self.assertIn("daemon_identity_query::query_process_identity", monitor)
        self.assertIn("!identity.is_terminal()", monitor)
        query = read("src/daemon_identity_query.rs")
        self.assertNotIn("CACHE_TTL_MS", query)
        self.assertIn("reply_nonce != nonce", extract_fn(query, "parse_reply"))
        self.assertIn("read_proc_identity_for_request(pid, uid)", extract_fn(query, "answer_query"))
        self.assertIn("process_start_time_ticks(pid)", read("src/platform/proc_identity.rs"))

if __name__ == "__main__":
    unittest.main()
