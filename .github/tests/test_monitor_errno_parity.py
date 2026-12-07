"""环境性失败 errno 集合的双源一致性守卫。

背景（2026-12-07 审查轮 S1）：「零副作用失败」的 errno 判据在两侧各维护一份——
- daemon 发射层 `src/daemon_monitor/events.rs` 的
  `is_zero_side_effect_ebpf_failure`（libc::EEXIST | libc::ENOENT | libc::ENOTDIR），
  eBPF 观察行在源头不落盘；
- 管理端解析层 `app/src/main/java/org/srx/manager/data/MonitorLogParser.kt` 的
  `MonitorEnvironmentalFailureErrnos = setOf(2, 17, 20)`，
  对旧日志（发射层过滤上线前）做同判据的可见性分级。

两份判据靠注释互相引用维系，任何一侧单独加 errno（比如未来加 EINVAL）都会
静默漂移：行为差异只体现在「新日志被 daemon 滤掉、旧日志被 App 显示」这种
最难肉眼定位的错位场景。本守卫把同步义务变成机器断言：从两侧源码中分别
抽取 errno 集合并比对，不一致即失败。Rust 侧抽的是 libc 常量名，经 POSIX
标准值表翻译成数字——未来若用到表外常量，测试会明确报「需扩表」而不是
静默漏检。

规则拒绝类（EACCES/EPERM/EROFS）是记录语义的一部分，恒为可见，两侧都
不得混入环境性失败集合，一并断言。
"""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RUST_SOURCE = ROOT / "src" / "daemon_monitor" / "events.rs"
KOTLIN_SOURCE = ROOT / "app" / "src" / "main" / "java" / "org" / "srx" / "manager" / "data" / "MonitorLogParser.kt"

RUST_FUNCTION = "is_zero_side_effect_ebpf_failure"
KOTLIN_CONSTANT = "MonitorEnvironmentalFailureErrnos"

# Linux POSIX errno 标准值（asm-generic/errno.h，各架构一致）。覆盖常用集合；
# Rust 侧未来引入表外 libc 常量时，测试会报「需扩表」，补表即可，不会静默漏检。
LIBC_ERRNO_VALUES = {
    "EPERM": 1,
    "ENOENT": 2,
    "ESRCH": 3,
    "EINTR": 4,
    "EIO": 5,
    "ENXIO": 6,
    "E2BIG": 7,
    "ENOEXEC": 8,
    "EBADF": 9,
    "ECHILD": 10,
    "EAGAIN": 11,
    "EWOULDBLOCK": 11,
    "ENOMEM": 12,
    "EACCES": 13,
    "EFAULT": 14,
    "ENOTBLK": 15,
    "EBUSY": 16,
    "EEXIST": 17,
    "EXDEV": 18,
    "ENODEV": 19,
    "ENOTDIR": 20,
    "EISDIR": 21,
    "EINVAL": 22,
    "ENFILE": 23,
    "EMFILE": 24,
    "ENOTTY": 25,
    "ETXTBSY": 26,
    "EFBIG": 27,
    "ENOSPC": 28,
    "ESPIPE": 29,
    "EROFS": 30,
    "EMLINK": 31,
    "EPIPE": 32,
    "EDOM": 33,
    "ERANGE": 34,
}

# 规则拒绝类：拒绝是策略语义的一部分（只读规则、scope 拒绝都要可见），
# 两侧都不得把它混进环境性失败集合。
DENIAL_ERRNOS = {13, 1, 30}


def extract_rust_function(source: str, fn_name: str) -> str:
    """按大括号计数抽出完整 fn（含签名与函数体），不依赖固定结尾标记。"""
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
    else:
        raise AssertionError(f"未闭合的 Rust 函数：{fn_name}")
    return source[start:idx]


class MonitorErrnoParityTest(unittest.TestCase):
    def _rust_environmental_errnos(self) -> set[int]:
        source = RUST_SOURCE.read_text(encoding="utf-8")
        fn_src = extract_rust_function(source, RUST_FUNCTION)
        # 判据形态：matches!(ret.wrapping_neg(), libc::A | libc::B | ...)。
        # 只抽 matches! 臂内的常量，函数体其它位置出现 libc:: 引用不误伤。
        arm_match = re.search(
            r"matches!\(\s*ret\.wrapping_neg\(\)\s*,\s*([^)]*)\)", fn_src
        )
        self.assertIsNotNone(
            arm_match,
            f"{RUST_FUNCTION} 里找不到 matches!(ret.wrapping_neg(), ...) 判据，"
            "形态变了请同步更新本守卫的抽取正则",
        )
        constants = re.findall(r"libc::([A-Z][A-Z0-9_]*)", arm_match.group(1))
        self.assertTrue(constants, "matches! 臂内未抽到任何 libc errno 常量")
        unmapped = [name for name in constants if name not in LIBC_ERRNO_VALUES]
        self.assertEqual(
            unmapped,
            [],
            f"libc 常量不在 POSIX 值表内，需先扩 LIBC_ERRNO_VALUES：{unmapped}",
        )
        return {LIBC_ERRNO_VALUES[name] for name in constants}

    def _kotlin_environmental_errnos(self) -> set[int]:
        source = KOTLIN_SOURCE.read_text(encoding="utf-8")
        match = re.search(
            rf"{KOTLIN_CONSTANT}\s*=\s*setOf\(([^)]*)\)", source
        )
        self.assertIsNotNone(
            match,
            f"MonitorLogParser.kt 里找不到 {KOTLIN_CONSTANT} = setOf(...)，"
            "常量改名或换形态请同步更新本守卫",
        )
        numbers = re.findall(r"\d+", match.group(1))
        return {int(value) for value in numbers}

    def test_environmental_errno_sets_match(self) -> None:
        rust_set = self._rust_environmental_errnos()
        kotlin_set = self._kotlin_environmental_errnos()
        self.assertEqual(
            rust_set,
            kotlin_set,
            "环境性失败 errno 集合两侧漂移：daemon 发射层 "
            f"(events.rs {RUST_FUNCTION})={sorted(rust_set)}，"
            f"管理端解析层 (MonitorLogParser.kt {KOTLIN_CONSTANT})="
            f"{sorted(kotlin_set)}。两处判据必须同步修改：发射层管新日志不落盘，"
            "解析层管旧日志可见性，任何一侧单独改动都会造成新旧日志行为错位。",
        )

    def test_denial_errnos_never_classified_environmental(self) -> None:
        for label, errno_set in (
            ("events.rs 发射层", self._rust_environmental_errnos()),
            ("MonitorLogParser.kt 解析层", self._kotlin_environmental_errnos()),
        ):
            overlap = errno_set & DENIAL_ERRNOS
            self.assertFalse(
                overlap,
                f"{label} 把规则拒绝类 errno 混进了环境性失败集合：{sorted(overlap)}。"
                "拒绝（EACCES/EPERM/EROFS）是策略语义的一部分，必须保持可见。",
            )


if __name__ == "__main__":
    unittest.main()
