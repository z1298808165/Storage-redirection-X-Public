"""验证共享宿主 monitor/mapping 会话的 Android 私有目录拦截与 MediaProvider 补装链路。"""

import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
POLICY = ROOT / "src/fuse_redirect/policy.rs"
CALLBACKS = ROOT / "src/fuse_redirect/callbacks.rs"
NATIVE = ROOT / "native/srx_lsplant_bridge.cpp"
FUSE_FIX = ROOT / "src/hook/fuse_fix.rs"
SPECIALIZE = ROOT / "src/lifecycle/specialize_pre.rs"
WRITER_STATE = ROOT / "src/lifecycle/specialize_pre/writer_state.rs"


def read(path: Path) -> str:
    return path.read_text(encoding="utf8")


class FuseHostPrivateGuardTest(unittest.TestCase):
    def test_private_path_classifier_is_canonical(self) -> None:
        source = read(POLICY)
        self.assertIn("fn classify_android_private_path", source)
        self.assertIn("fn canonical_android_component", source)
        self.assertIn("fn is_default_ignorable_code_point", source)
        self.assertIn("'\\u{200B}'..='\\u{200F}'", source)
        # 归一只作用于 Android/data|obb 的前 2~3 段，不得把深层文件名一并改写。
        self.assertLess(
            source.index("canonical_android_component(parts.next()?);"),
            source.index("let package = parts.next().map(canonical_android_component);"),
        )

    def test_monitor_and_mapping_private_paths_keep_native_semantics(self) -> None:
        source = read(POLICY)
        self.assertIn("enum AndroidPrivateAccess", source)
        # 他包目录整体拒绝；裸目录节点保持 Real（可 stat），且两者都先于沙盒规则，
        # 不会被 mapping_mode_only 的 sandboxed_paths 吸入沙盒。
        self.assertIn(
            "let kind = if android_private == AndroidPrivateAccess::Foreign {\n"
            "            BackendKind::Denied\n"
            "        } else if android_private == AndroidPrivateAccess::BareNode {\n"
            "            BackendKind::Real\n"
            "        } else if is_sandbox {",
            source,
        )
        self.assertIn("BackendKind::Denied => return None,", source)
        self.assertIn("AndroidPrivateAccess::Foreign", source)
        self.assertIn("AndroidPrivateAccess::BareNode", source)

    def test_same_uid_and_media_are_not_foreign(self) -> None:
        source = read(POLICY)
        self.assertIn("app_id % 100000 == self.uid % 100000", source)
        self.assertIn("AndroidPrivateAccess::Allowed", source)

    def test_opendir_access_uses_native_errno(self) -> None:
        source = read(CALLBACKS)
        self.assertIn("policy.android_private_denial_kind(&rel)", source)
        self.assertEqual(source.count("let errno = if bare_private {"), 2)
        # access 对裸目录节点只拒绝 R_OK/W_OK，F_OK/X_OK 继续走 Real 后端放行。
        self.assertIn("mask.contains(AccessFlags::R_OK)", source)
        self.assertIn("mask.contains(AccessFlags::W_OK)", source)

    def test_callback_denial_helper_is_mode_gated(self) -> None:
        # 与 backend_decision 同口径：只有 monitor-only / mapping_mode_only 会话
        # 才在 opendir/access 预检里按原生 errno 处理，其余模式交给各自的重定向/沙盒解析。
        source = read(POLICY)
        helper = source[source.index("pub(super) fn android_private_denial_kind"):]
        helper = helper[: helper.index("\n    }")]
        self.assertIn("if !(self.is_monitor_only || self.is_mapping_mode_only) {", helper)
        self.assertIn("if self.resolve_mapping(&storage_path).is_some() {", helper)
        self.assertIn("AndroidPrivateAccess::BareNode => Some(true),", helper)
        self.assertIn("AndroidPrivateAccess::Foreign => Some(false),", helper)
        self.assertIn("AndroidPrivateAccess::Allowed => None,", helper)

    def test_readdir_and_cache_use_session_bound_keys(self) -> None:
        source = read(CALLBACKS)
        self.assertIn("&policy.normalized_full_storage_rel(&child_rel)", source)
        self.assertIn("dir_candidate_cache_key(&policy, &rel)", source)
        self.assertIn("format!(\"{:016x}|{}|{}\", policy.fingerprint, policy.uid, rel)", source)

    def test_native_private_path_allows_trailing_slash(self) -> None:
        source = read(NATIVE)
        self.assertIn("bool IsAndroidPrivatePath(std::string path)", source)
        self.assertIn("while (!normalized.empty() && normalized.back() == '/')", source)

    def test_fuse_fix_installed_requires_core_hooks(self) -> None:
        source = read(NATIVE)
        self.assertIn("g_fuse_fix_is_app_accessible_stub != nullptr &&", source)
        self.assertIn("g_fuse_fix_is_package_owned_stub != nullptr &&", source)
        self.assertIn("g_fuse_fix_is_bpf_backing_stub != nullptr;", source)

    def test_android17_keeps_fuse_fix_armed_before_boot(self) -> None:
        writer = read(WRITER_STATE)
        specialize = read(SPECIALIZE)
        fuse_fix = read(FUSE_FIX)
        self.assertIn("fn should_keep_fuse_fix_armed_before_boot", writer)
        self.assertIn("crate::platform::android_api_level() >= 37", writer)
        self.assertIn("!should_keep_fuse_fix_armed_before_boot()", specialize)
        self.assertIn("fuse fix waiting for Android 17 boot before install", fuse_fix)


if __name__ == "__main__":
    unittest.main()
