"""验证共享宿主接入子进程的失败出口会立即回包，保留死连接分类。"""

import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def extract_const(source: str, name: str) -> str:
    """抽取生产侧常量（含类型与值），供桩注入使用。"""
    match = re.search(rf"const {re.escape(name)}:[^;]+;", source)
    if match is None:
        raise AssertionError(f"缺少生产常量 {name}")
    return match.group(0)


def extract_fn(source: str, name: str) -> str:
    start = source.index(f"fn {name}(")
    brace = source.index("{", start)
    depth = 1
    end = brace + 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


class HostAttachResultTest(unittest.TestCase):
    def test_restore_moves_the_saved_mount_and_preserves_unowned_layers(self):
        source = (ROOT / "src/fuse_host.rs").read_text(encoding="utf8")
        template = (ROOT / ".github/tests/harness/restore_saved_view.rs").read_text(encoding="utf8")
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "restore.rs"
            path.write_text(template.replace("// __RESTORE__", extract_fn(source, "restore_saved_view")), encoding="utf8")
            binary = path.with_suffix(".exe" if os.name == "nt" else "")
            subprocess.run(["rustc", "--edition=2024", str(path), "-o", str(binary)], check=True)
            subprocess.run([str(binary)], check=True)

    def test_saved_mount_move_rechecks_topmost_mount_after_opening_it(self) -> None:
        source = (ROOT / "src/fuse_host.rs").read_text(encoding="utf8")
        move = extract_fn(source, "move_view_mount")
        self.assertLess(move.index('strip_prefix("mnt_id:")'), move.index("try_topmost_live_mount(0, source)"))
        self.assertLess(move.index("try_topmost_live_mount(0, source)"), move.index("move_detached_mount(fd.get(), &dest)"))

    def test_saved_system_view_recovery_requires_exact_receipt_before_discard(self) -> None:
        source = (ROOT / "src/fuse_host.rs").read_text(encoding="utf8")
        discard = extract_fn(source, "discard_stale_saved_view")
        self.assertLess(discard.index("saved_view_receipt_matches("), discard.index("umount2("))
        self.assertLess(discard.index("try_topmost_live_mount(0, saved)"), discard.index("umount2("))
        self.assertLess(discard.index("try_live_mounts_at(0, saved)"), discard.index("remove_saved_view_receipt("))
        self.assertLess(discard.index("is_system_storage_view("), discard.index("umount2("))

    def test_restore_saved_view_never_discards_an_unreceipted_mount(self) -> None:
        source = (ROOT / "src/fuse_host.rs").read_text(encoding="utf8")
        restore = extract_fn(source, "restore_saved_view")
        self.assertLess(restore.index("discard_stale_saved_view("), restore.index("detach_all_layers_at_target("))
        self.assertIn("is_system_storage_view(target, &original", restore)

    def test_failure_exits_send_one_result(self) -> None:
        """执行生产代码，覆盖命名空间、克隆、挂载、复核和回包失败。"""
        rustc = shutil.which("rustc")
        if rustc is None:
            self.skipTest("环境缺少 rustc，执行验证已跳过")
        source = (ROOT / "src/fuse_host.rs").read_text(encoding="utf8")
        functions = "\n".join(
            extract_fn(source, name)
            for name in (
                "host_attach_child_main",
                "send_host_attach_result",
                "attach_host_view_to_storage_aliases",
                "alias_is_symbolic_duplicate",
                "storage_user_id_from_view_root",
                "detach_all_layers_at_target",
                "host_storage_alias_roots",
                "rollback_host_view",
                "host_view_current",
            )
        ).replace("std::fs::symlink_metadata", "alias_metadata").replace(
            "std::fs::metadata(target_root)", "probe_metadata(target_root)"
        )
        # 接入按「替换而非叠加」实现后，摘层上限是注入函数的一部分依赖。
        consts = extract_const(source, "MAX_VIEW_LAYERS")
        dispatch = re.search(
            r"let result = host_attach_child_main\(view, target_root, user_id, app_uid\);\s*"
            r"let ok = send_host_attach_result\(ready_sockets\[1\], result\) && result == 0;",
            source,
        )
        self.assertIsNotNone(dispatch, "接入子进程必须使用统一结果回包")
        template = (
            ROOT / ".github/tests/harness/fuse_host_attach_result.rs"
        ).read_text(encoding="utf8")
        harness = (
            template.replace("// __PRODUCTION_CONSTS__", consts)
            .replace("// __PRODUCTION_FUNCTIONS__", functions)
            .replace("// __PRODUCTION_DISPATCH__", dispatch.group(0))
        )
        parent = extract_fn(source, "attach_app_to_host")
        timeout = parent.index("None => {") + len("None => ")
        depth, end = 1, timeout + 1
        while depth:
            depth += (parent[end] == "{") - (parent[end] == "}")
            end += 1
        harness = harness.replace("// __PRODUCTION_TIMEOUT__", parent[timeout:end])
        temp_root = ROOT / "temp"
        temp_root.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(
            prefix="host-attach-result-", dir=temp_root
        ) as tmp:
            path = Path(tmp) / "harness.rs"
            binary = Path(tmp) / ("result.exe" if os.name == "nt" else "result")
            path.write_text(harness, encoding="utf8")
            for command in (
                [rustc, "--edition=2024", str(path), "-o", str(binary)],
                [str(binary)],
            ):
                completed = subprocess.run(
                    command, capture_output=True, text=True, encoding="utf8"
                )
                self.assertEqual(
                    completed.returncode, 0, completed.stdout + completed.stderr
                )


if __name__ == "__main__":
    unittest.main()
