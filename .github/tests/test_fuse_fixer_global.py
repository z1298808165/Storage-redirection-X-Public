"""验证 FuseFixer 的生产判定函数、全局安装归属与默认 hook 面。"""

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
NATIVE = ROOT / "native/srx_lsplant_bridge.cpp"
FUSE_FIX_RUST = ROOT / "src/hook/fuse_fix.rs"
SPECIALIZE = ROOT / "src/lifecycle/specialize_pre/writer_state.rs"


def extract_function(source: str, name: str, prefix: str) -> str:
    start = source.index(f"{prefix} {name}(")
    brace = source.index("{", start)
    depth = 1
    end = brace + 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


def fuse_fix_production_functions(source: str) -> str:
    """提取生产 Unicode 清理、专用路径和判定函数，避免夹具语义漂移。"""
    return "\n\n".join(
        extract_function(source, name, prefix)
        for name, prefix in (
            ("IsDefaultIgnorableCodePoint", "bool"),
            ("NextUtf8CodePoint", "bool"),
            ("HasDefaultIgnorableCodePoint", "bool"),
            ("RemoveDefaultIgnorableCodePoints", "std::string"),
            ("IsAndroidPrivatePath", "bool"),
        )
    )


def assert_global_install_unconditional(function_source: str) -> None:
    statement = "context.should_install_fuse_fix = context.is_media_provider;"
    if function_source.count(statement) != 1:
        raise AssertionError("FuseFixer 安装归属必须且只能赋值一次")
    statement_index = function_source.index(statement)
    depth = 0
    for char in function_source[:statement_index]:
        if char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
    # 提取函数自身占一层；大于 1 说明赋值被放进了某个应用配置分支。
    if depth != 1:
        raise AssertionError(f"FuseFixer 安装归属必须无条件，当前 brace_depth={depth}")


def run_fuse_fix_harness(
    function_source: str, main_source: str | None = None
) -> bool:
    compiler = shutil.which("g++") or shutil.which("clang++")
    if compiler is None:
        raise unittest.SkipTest("缺少 C++ 编译器，无法执行 FuseFixer 判定链")
    harness = r'''
// quality-allow(chinese-language): C++ 标准库 include 是执行型测试夹具的技术声明。
#include <atomic>
// quality-allow(chinese-language): C++ 标准库 include 是执行型测试夹具的技术声明。
#include <cstddef>
#include <cstdint>
// quality-allow(chinese-language): 这里继续保留 C++ 标准库 include 技术声明。
#include <cstdlib>
#include <string>
#include <string_view>
// quality-allow(chinese-language): C 标准库与 POSIX 头是生产函数所需技术声明。
#include <cstring>
#include <strings.h>
// quality-allow(chinese-language): POSIX getuid 原型是生产函数所需技术声明。
#include <unistd.h>

using IsAppAccessiblePathFn = bool (*)(void*, const std::string&, uint32_t);

bool HasDefaultIgnorableCodePoint(std::string_view text);
std::string RemoveDefaultIgnorableCodePoints(std::string_view text);

std::atomic_bool g_fuse_fix_enabled{true};

bool ShouldAllowSrxAccessiblePath(const std::string& path, uint32_t uid) {
  return uid == 10111 &&
         path == "/storage/emulated/0/Android/data/com.self/configured";
}

bool OriginalVulnerableDecision(void*, const std::string& path, uint32_t) {
  // 模拟原始正则看不到零宽字符，但清理后的专用目录会被 Java 侧放行枚举。
  return HasDefaultIgnorableCodePoint(path) ||
         path == "/storage/emulated/0/Android/data" ||
         path == "/storage/emulated/0/Android/obb" ||
         path == "/storage/emulated/0/Pictures/Android/data" ||
         path.find("/Android/data/com.self/") != std::string::npos;
}

IsAppAccessiblePathFn g_orig_is_app_accessible_path = OriginalVulnerableDecision;

bool OriginalBpfBackingDecision(const std::string& path) {
  return path == "/storage/emulated/0/Android/data" ||
         path == "/storage/emulated/0/Android/obb";
}

bool (*g_orig_is_bpf_backing_path)(const std::string&) =
    OriginalBpfBackingDecision;

__FUNCTION_SOURCE__

__MAIN_SOURCE__'''
    default_main = r'''int main() {
  const std::string attacks[] = {
      "/storage/emulated/0/" "\xE2\x80\x8B" "Android/data/com.other/secret",
      "/storage/emulated/0/Android/" "\xE2\x80\x8D" "data",
      "/storage/emulated/0/Android/data" "\xE2\x80\x8C",
      "/storage/emulated/0/" "\xE2\x80\x8B" "Android/data",
      "/storage/emulated/0/Android/" "\xE2\x80\x8D" "obb",
      "/storage/emulated/0/Android/data" "\xE2\x80\x8C" "/com.other/secret",
      "/storage/emulated/0/" "\xEF\xBB\xBF" "Android/data/com.other/secret",
  };
  for (const auto& attack : attacks) {
    if (SrxFuseFixIsAppAccessiblePath(nullptr, attack, 10111))
      return 1;
  }
  if (!SrxFuseFixIsAppAccessiblePath(nullptr, attacks[1], 0))
    return 2;
  if (!SrxFuseFixIsAppAccessiblePath(
          nullptr, "/storage/emulated/0/Android/data", 10111))
    return 3;
  const std::string configured =
      "/storage/emulated/0/Android/data/com.self\xE2\x80\x8C/configured";
  if (!SrxFuseFixIsAppAccessiblePath(nullptr, configured, 10111))
    return 4;
  if (!SrxFuseFixIsAppAccessiblePath(nullptr,
                                      "/storage/emulated/0/Android/data/com.self/files/a",
                                      10111))
    return 5;
  const std::string nested =
      "/storage/emulated/0/Pictures/" "\xE2\x80\x8B" "Android/data";
  if (!SrxFuseFixIsAppAccessiblePath(nullptr, nested, 10111))
    return 6;
  if (!SrxFuseFixIsAppAccessiblePath(nullptr, attacks[1], getuid()))
    return 7;
  if (!SrxFuseFixIsAppAccessiblePath(
          nullptr, "/storage/emulated/0/Android/obb", 10111))
    return 8;
  return 0;
}
'''
    harness = harness.replace("__FUNCTION_SOURCE__", function_source)
    harness = harness.replace(
        "__MAIN_SOURCE__",
        default_main if main_source is None else main_source,
    )
    with tempfile.TemporaryDirectory(prefix="srx-fusefix-") as tmp:
        source = Path(tmp) / "harness.cpp"
        binary = Path(tmp) / ("harness.exe" if os.name == "nt" else "harness")
        source.write_text(harness, encoding="utf8")
        compile_result = subprocess.run(
            [compiler, "-std=c++20", "-O0", str(source), "-o", str(binary)],
            capture_output=True,
            text=True,
            encoding="utf8",
        )
        if compile_result.returncode != 0:
            raise AssertionError(compile_result.stdout + compile_result.stderr)
        run_result = subprocess.run([str(binary)], capture_output=True, text=True)
        return run_result.returncode == 0


class FuseFixerGlobalTest(unittest.TestCase):
    def test_install_is_global_from_media_provider_identity(self) -> None:
        source = SPECIALIZE.read_text(encoding="utf8")
        function = extract_function(source, "resolve_system_writer_context", "fn")
        assert_global_install_unconditional(function)

        statement = "context.should_install_fuse_fix = context.is_media_provider;"
        mutated = function.replace(
            statement,
            f"if (has_enabled_apps) {{\n    {statement}\n  }}",
        )
        self.assertNotEqual(mutated, function)
        with self.assertRaises(AssertionError):
            assert_global_install_unconditional(mutated)

    def test_ignorable_path_uses_cleaned_authority(self) -> None:
        source = NATIVE.read_text(encoding="utf8")
        function = extract_function(
            source,
            "SrxFuseFixIsAppAccessiblePath",
            "bool",
        )
        self.assertTrue(
            run_fuse_fix_harness(
                fuse_fix_production_functions(source) + "\n\n" + function
            ),
            "含默认可忽略码点的路径不得沿用原始未清理路径的放行结果",
        )

        # 判据自身必须能抓住回归：重新注入原始 allowed 短路后应执行失败。
        mutated = function.replace(
            "if (has_ignorable) {",
            "if (has_ignorable) {\n    bool raw_allowed = "
            "g_orig_is_app_accessible_path(fuse, path, uid);",
        )
        mutated = mutated.replace(
            "return g_orig_is_app_accessible_path(fuse, clean, uid) ||",
            "return raw_allowed || g_orig_is_app_accessible_path(fuse, clean, uid) ||",
        )
        self.assertNotEqual(mutated, function)
        self.assertFalse(
            run_fuse_fix_harness(
                fuse_fix_production_functions(source) + "\n\n" + mutated
            ),
            "反向变异未被判据抓住",
        )

    def test_special_path_zero_width_is_denied(self) -> None:
        source = NATIVE.read_text(encoding="utf8")
        function = extract_function(
            source,
            "SrxFuseFixIsAppAccessiblePath",
            "bool",
        )
        self.assertTrue(
            run_fuse_fix_harness(
                fuse_fix_production_functions(source) + "\n\n" + function
            ),
            "命中 Android/data、obb 的零宽路径必须直接拒绝",
        )

        mutated = function.replace(
            "if (!privileged && IsAndroidPrivatePath(clean))",
            "if (false && IsAndroidPrivatePath(clean))",
        )
        self.assertNotEqual(mutated, function)
        self.assertFalse(
            run_fuse_fix_harness(
                fuse_fix_production_functions(source) + "\n\n" + mutated
            ),
            "专用目录反向变异未被判据抓住",
        )

    def test_zero_width_bpf_backing_path_is_denied(self) -> None:
        source = NATIVE.read_text(encoding="utf8")
        function = extract_function(source, "SrxFuseFixIsBpfBackingPath", "bool")
        main = r'''
int main() {
  const std::string attacks[] = {
      "/storage/emulated/0/Android/" "\xE2\x80\x8D" "data",
      "/storage/emulated/0/Android/data" "\xE2\x80\x8C",
      "/storage/emulated/0/Android/" "\xE2\x80\x8D" "obb",
  };
  for (const auto& attack : attacks) {
    if (SrxFuseFixIsBpfBackingPath(attack))
      return 1;
  }
  if (!SrxFuseFixIsBpfBackingPath(
          "/storage/emulated/0/Android/data"))
    return 2;
  if (SrxFuseFixIsBpfBackingPath(
          "/storage/emulated/0/Pictures/" "\xE2\x80\x8B" "Android/data"))
    return 3;
  return 0;
}
'''
        self.assertTrue(
            run_fuse_fix_harness(
                fuse_fix_production_functions(source) + "\n\n" + function, main
            ),
            "零宽裸专用目录不得安装 BPF backing 绕过 FUSE 判定",
        )

        mutated = function.replace(
            "if (IsAndroidPrivatePath(clean))",
            "if (false && IsAndroidPrivatePath(clean))",
        )
        self.assertNotEqual(mutated, function)
        self.assertFalse(
            run_fuse_fix_harness(
                fuse_fix_production_functions(source) + "\n\n" + mutated, main
            ),
            "BPF backing 反向变异未被判据抓住",
        )

    def test_user_accessible_path_is_not_default_hooked(self) -> None:
        rust = FUSE_FIX_RUST.read_text(encoding="utf8")
        native = NATIVE.read_text(encoding="utf8")
        self.assertNotIn("IS_USER_ACCESSIBLE_PATH_SYMBOLS", rust)
        self.assertNotIn("is_user_accessible_path: *mut c_void", rust)
        self.assertNotIn("SrxFuseFixIsUserAccessiblePath", native)
        self.assertNotIn("g_orig_is_user_accessible_path", native)
        self.assertNotIn("g_fuse_fix_is_user_accessible_stub", native)

if __name__ == "__main__":
    unittest.main()
