"""验证 FuseFixer 的生产判定函数、用户路径入口和无配置安装守卫。"""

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


def run_fuse_fix_harness(function_source: str) -> bool:
    compiler = shutil.which("g++") or shutil.which("clang++")
    if compiler is None:
        raise unittest.SkipTest("缺少 C++ 编译器，无法执行 FuseFixer 判定链")
    harness = r'''
// quality-allow(chinese-language): C++ 标准库 include 是执行型测试夹具的技术声明。
#include <atomic>
#include <cstdint>
// quality-allow(chinese-language): 这里继续保留 C++ 标准库 include 技术声明。
#include <cstdlib>
#include <string>

using IsAppAccessiblePathFn = bool (*)(void*, const std::string&, uint32_t);

std::atomic_bool g_fuse_fix_enabled{true};

bool HasDefaultIgnorableCodePoint(const std::string& path) {
  for (const char* ignored : {"\xE2\x80\x8B", "\xE2\x80\x8C",
                             "\xEF\xBB\xBF"}) {
    if (path.find(ignored) != std::string::npos)
      return true;
  }
  return false;
}

std::string RemoveDefaultIgnorableCodePoints(const std::string& path) {
  std::string clean = path;
  for (const char* ignored : {"\xE2\x80\x8B", "\xE2\x80\x8C",
                             "\xEF\xBB\xBF"}) {
    for (auto pos = clean.find(ignored); pos != std::string::npos;
         pos = clean.find(ignored, pos)) {
      clean.erase(pos, 3);
    }
  }
  return clean;
}

bool ShouldAllowSrxAccessiblePath(const std::string& path, uint32_t uid) {
  return uid == 10111 &&
         path == "/storage/emulated/0/Android/data/com.self/configured";
}

bool OriginalVulnerableDecision(void*, const std::string& path, uint32_t) {
  // 模拟 MediaProvider 原始正则看不到默认可忽略码点的行为。
  return HasDefaultIgnorableCodePoint(path) ||
         path.find("/Android/data/com.self/") != std::string::npos;
}

IsAppAccessiblePathFn g_orig_is_app_accessible_path = OriginalVulnerableDecision;

__FUNCTION_SOURCE__

int main() {
  const std::string attacks[] = {
      "/storage/emulated/0/" "\xE2\x80\x8B" "Android/data/com.other/secret",
      "/storage/emulated/0/Android/data" "\xE2\x80\x8C" "/com.other/secret",
      "/storage/emulated/0/" "\xEF\xBB\xBF" "Android/data/com.other/secret",
  };
  for (const auto& attack : attacks) {
    if (SrxFuseFixIsAppAccessiblePath(nullptr, attack, 10111))
      return 1;
  }
  const std::string configured =
      "/storage/emulated/0/Android/data/com.self\xE2\x80\x8C/configured";
  if (!SrxFuseFixIsAppAccessiblePath(nullptr, configured, 10111))
    return 2;
  if (!SrxFuseFixIsAppAccessiblePath(nullptr,
                                      "/storage/emulated/0/Android/data/com.self/files/a",
                                      10111))
    return 3;
  return 0;
}
'''
    harness = harness.replace("__FUNCTION_SOURCE__", function_source)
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

def run_fuse_fix_user_harness(function_source: str) -> bool:
    compiler = shutil.which("g++") or shutil.which("clang++")
    if compiler is None:
        raise unittest.SkipTest("缺少 C++ 编译器，无法执行用户路径判定链")
    harness = r'''
// quality-allow(chinese-language): C++ 标准库 include 是执行型测试夹具的技术声明。
#include <atomic>
#include <cstdint>
// quality-allow(chinese-language): 用户路径夹具继续保留 C++ 字符串技术声明。
#include <string>

using IsUserAccessiblePathFn = bool (*)(void*, void*, const std::string&);

std::atomic_bool g_fuse_fix_enabled{true};

bool HasDefaultIgnorableCodePoint(const std::string& path) {
  for (const char* ignored : {"\xE2\x80\x8B", "\xE2\x80\x8C",
                             "\xEF\xBB\xBF"}) {
    if (path.find(ignored) != std::string::npos)
      return true;
  }
  return false;
}

std::string RemoveDefaultIgnorableCodePoints(const std::string& path) {
  std::string clean = path;
  for (const char* ignored : {"\xE2\x80\x8B", "\xE2\x80\x8C",
                             "\xEF\xBB\xBF"}) {
    for (auto pos = clean.find(ignored); pos != std::string::npos;
         pos = clean.find(ignored, pos)) {
      clean.erase(pos, 3);
    }
  }
  return clean;
}

bool OriginalVulnerableUserDecision(void*, void*, const std::string& path) {
  // 模拟用户路径入口对默认可忽略码点未清理时的放行行为。
  return HasDefaultIgnorableCodePoint(path) ||
         path == "/storage/emulated/0/Android/data/com.self/allowed";
}

IsUserAccessiblePathFn g_orig_is_user_accessible_path =
    OriginalVulnerableUserDecision;

__USER_FUNCTION_SOURCE__

int main() {
  const std::string attacks[] = {
      "/storage/emulated/0/" "\xE2\x80\x8B" "Android/data/com.other/secret",
      "/storage/emulated/0/Android/data" "\xE2\x80\x8C" "/com.other/secret",
      "/storage/emulated/0/" "\xEF\xBB\xBF" "Android/data/com.other/secret",
  };
  for (const auto& attack : attacks) {
    if (SrxFuseFixIsUserAccessiblePath(nullptr, nullptr, attack))
      return 1;
  }
  if (!SrxFuseFixIsUserAccessiblePath(
          nullptr, nullptr, "/storage/emulated/0/Android/data/com.self/allowed"))
    return 2;
  return 0;
}
'''
    harness = harness.replace("__USER_FUNCTION_SOURCE__", function_source)
    with tempfile.TemporaryDirectory(prefix="srx-fusefix-user-") as tmp:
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
        function = extract_function(source, "SrxFuseFixIsAppAccessiblePath", "bool")
        self.assertTrue(
            run_fuse_fix_harness(function),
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
        self.assertFalse(run_fuse_fix_harness(mutated), "反向变异未被判据抓住")

    def test_user_accessible_path_uses_cleaned_authority(self) -> None:
        source = NATIVE.read_text(encoding="utf8")
        function = extract_function(source, "SrxFuseFixIsUserAccessiblePath", "bool")
        self.assertTrue(
            run_fuse_fix_user_harness(function),
            "用户路径入口不得沿用零宽字符的原始放行结果",
        )

        mutated = function.replace(
            "if (has_ignorable) {",
            "if (has_ignorable) {\n    bool raw_allowed = "
            "g_orig_is_user_accessible_path(req, fuse, path);",
        )
        mutated = mutated.replace(
            "return g_orig_is_user_accessible_path(req, fuse, clean);",
            "return raw_allowed || g_orig_is_user_accessible_path(req, fuse, clean);",
        )
        self.assertNotEqual(mutated, function)
        self.assertFalse(run_fuse_fix_user_harness(mutated), "用户路径反向变异未被判据抓住")

    def test_user_accessible_symbol_is_wired(self) -> None:
        rust = FUSE_FIX_RUST.read_text(encoding="utf8")
        native = NATIVE.read_text(encoding="utf8")
        self.assertIn("IS_USER_ACCESSIBLE_PATH_SYMBOLS", rust)
        self.assertIn("find_any(&elf, IS_USER_ACCESSIBLE_PATH_SYMBOLS)", rust)
        self.assertIn("is_user_accessible_path: *mut c_void", rust)
        self.assertIn("SrxFuseFixIsUserAccessiblePath", native)
        self.assertIn("g_orig_is_user_accessible_path", native)
        self.assertIn("g_fuse_fix_is_user_accessible_stub", native)
        self.assertIn("is_user_accessible_path", native)


if __name__ == "__main__":
    unittest.main()
