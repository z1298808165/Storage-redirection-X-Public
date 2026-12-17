"""openat 绝对路径重定向门控守卫（Issue #27）。

`handle_openat_like` 旧实现用 `should_call_with_absolute = is_relative` 决定是否
改写打开目标：命中重定向的**绝对路径**会把 flag 算成 false，`OpenCallTarget::for_openat`
直接沿用原始 `(dirfd, pathname)`，重定向被静默绕过。本守卫分两层：
- 源码层：调用点必须把 `is_redirected` 交给 for_openat，且 `should_call_with_absolute`
  判定不复存在；
- 行为层：从 src/hook/ops/open.rs 抽出真实 `OpenCallTarget`，用 rustc 编译执行
  边界用例（重定向/未重定向 × 相对/绝对），并用反向变异证明用例真的锁定了门控。
"""

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HARNESS = ROOT / ".github" / "tests" / "harness" / "openat_call_target.rs"
OPEN_SRC = ROOT / "src" / "hook" / "ops" / "open.rs"


def extract_impl(source: str, impl_marker: str) -> str:
    """用大括号计数抽出整个 impl 块。"""
    start = source.index(impl_marker)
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


def extract_struct(source: str, struct_marker: str) -> str:
    start = source.index(struct_marker)
    end = source.index("}", start)
    return source[start : end + 1]


def strip_visibility(source: str) -> str:
    return source.replace("pub(super) ", "").replace("pub(crate) ", "")


def compile_and_run(harness_src: str, binary_name: str) -> subprocess.CompletedProcess:
    rustc = shutil.which("rustc")
    if rustc is None:
        raise unittest.SkipTest("rustc 不可用：行为层守卫仅在装有 rustc 的环境执行")
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
        harness_path = os.path.join(tmp, "harness.rs")
        Path(harness_path).write_text(harness_src, encoding="utf-8")
        bin_path = os.path.join(tmp, binary_name)
        compiled = subprocess.run(
            [rustc, harness_path, "-O", "-o", bin_path],
            capture_output=True,
            text=True,
        )
        if compiled.returncode != 0:
            raise AssertionError("harness 编译失败:\n" + compiled.stdout + compiled.stderr)
        return subprocess.run([bin_path], capture_output=True, text=True)


def build_harness(open_source: str) -> str:
    template = HARNESS.read_text(encoding="utf-8")
    injected = strip_visibility(
        "\n".join(
            [
                extract_struct(open_source, "struct OpenCallTarget {"),
                extract_impl(open_source, "impl OpenCallTarget {"),
            ]
        )
    )
    harness_src = template.replace("// __INJECT_OPEN_TARGET__", injected)
    assert "// __INJECT_OPEN_TARGET__" not in harness_src, "harness 占位符未替换"
    return harness_src


class OpenatCallTargetTest(unittest.TestCase):
    """锁定 openat 命中重定向时「无论相对还是绝对路径都改以 AT_FDCWD 打开 final_path」。"""

    def setUp(self) -> None:
        self.source = OPEN_SRC.read_text(encoding="utf-8")

    def test_call_site_passes_is_redirected(self) -> None:
        # 旧实现的缺陷判定：命中重定向时 `should_call_with_absolute = is_relative`，
        # 绝对路径命中重定向即被静默绕过。修复后该判定必须消失。
        self.assertNotIn("should_call_with_absolute", self.source)
        self.assertIn(
            "OpenCallTarget::for_openat(\n"
            "        dirfd,\n"
            "        pathname,\n"
            "        final_path.as_ref(),\n"
            "        is_relative,\n"
            "        is_redirected,\n"
            "    );",
            self.source,
        )

    def test_for_openat_gates_on_is_redirected(self) -> None:
        impl = extract_impl(self.source, "impl OpenCallTarget {")
        for_openat = extract_impl(impl, "fn for_openat(")
        # 门控条件必须是 is_redirected，而不是调用方拼出来的 flag。
        self.assertIn("if !is_redirected {", for_openat)
        # 命中重定向后必须以 AT_FDCWD 打开 final_path。
        self.assertIn("Self::from_final_path(AT_FDCWD, pathname, final_path)", for_openat)

    def test_extracted_semantics_and_mutation_lock(self) -> None:
        if not HARNESS.exists():
            self.skipTest(f"harness 模板缺失: {HARNESS}")
        harness_src = build_harness(self.source)
        run = compile_and_run(harness_src, "openat_call_target")
        self.assertEqual(
            run.returncode,
            0,
            "harness 边界用例未全部通过:\n" + run.stdout + run.stderr,
        )
        self.assertIn("ALL OPENAT CALL TARGET CASES PASSED", run.stdout)

        # 反向变异一：把 for_openat 的门控去掉（重定向也沿用原始路径），
        # redirected_* 用例必须转为失败，证明行为层真的锁定了修复。
        mutated = harness_src.replace(
            "if !is_redirected {\n            return Self::borrowed(dirfd, pathname);\n        }",
            "if false {\n            return Self::borrowed(dirfd, pathname);\n        }",
        )
        self.assertNotEqual(mutated, harness_src, "反向变异未生效（for_openat 门控）")
        self._assert_mutation_fails(mutated, "for_openat 门控")

        # 反向变异二：for_open 的未重定向透传同样不得被破坏。
        mutated_open = harness_src.replace(
            "if !is_redirected {\n            return Self::borrowed(AT_FDCWD, pathname);\n        }",
            "if false {\n            return Self::borrowed(AT_FDCWD, pathname);\n        }",
        )
        self.assertNotEqual(mutated_open, harness_src, "反向变异未生效（for_open 门控）")
        self._assert_mutation_fails(mutated_open, "for_open 门控")

    def _assert_mutation_fails(self, mutated: str, label: str) -> None:
        run = compile_and_run(mutated, f"openat_mutated_{abs(hash(label))}")
        self.assertNotEqual(
            run.returncode,
            0,
            f"反向验证失败：{label} 变异后 harness 仍然全通过，用例未锁定真实实现\n"
            + run.stdout,
        )


if __name__ == "__main__":
    unittest.main()
