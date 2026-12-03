"""SQLite 边车补位闸门守卫。

背景（2026-12-02，真机 XRadiant）：`Android/media/<包名>/` 下的 `-journal` 名字被绕过
MediaProvider 视图删除后，MP 把该名字记成「不可创建」，应用后续 `O_CREAT` 恒 ENOENT，
只有重启 MediaProvider 才恢复。补位能力 `ensure_empty_sqlite_sidecar` 本来就覆盖
`-shm`/`-wal`/`-journal`，但 `hook::ops::open` 的两处闸门只放行 `-shm`，journal 拿不到
补位——能力写了、闸门没放行，于是永远自愈不了。

这个守卫钉住三件事，防止再退回「只认 shm」：
1. `open.rs` 的边车闸门必须用 `paths::is_sqlite_sidecar_path`，且 `open` / `openat`
   两个入口都有；
2. `paths_safety::is_sqlite_sidecar_path` 必须同时认 `-shm`/`-wal`/`-journal` 三族；
3. `media_fuse::prepare_private_owner_sqlite_sidecar` 在补位之后必须对非 shm 提前返回，
   不给 `-wal`/`-journal` 摘 FUSE 直通（否则它们的每次打开都被无谓拉进用户态）。
"""

import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def read(relative: str) -> str:
    return (ROOT / relative).read_text(encoding="utf-8")


def rust_function_body(source: str, signature: str) -> str:
    """按顶层 `}` 截取函数体。

    不用固定字符窗口：函数体一长，窗口之外的断言会静默漏检，守卫会变成「看着在守、
    实际守不到」。`\\n}\\n` 只匹配列 0 的收尾大括号，函数内部的嵌套块都有缩进。
    """
    start = source.index(signature)
    end = source.index("\n}\n", start) + len("\n}\n")
    return source[start:end]


class SqliteSidecarGhostGuardTest(unittest.TestCase):
    def test_open_gateway_covers_both_entries(self):
        source = read("src/hook/ops/open.rs")
        occurrences = source.count("paths::is_sqlite_sidecar_path(path_for_decision.as_ref())")
        self.assertEqual(
            occurrences,
            2,
            f"边车闸门应同时覆盖 open 与 openat 两个入口，实际 {occurrences} 处",
        )

    def test_open_gateway_does_not_fall_back_to_shm_only(self):
        source = read("src/hook/ops/open.rs")
        self.assertNotIn(
            "is_system_writer && is_sqlite_shm_sidecar_path",
            source,
            "open 闸门不能只认 -shm：-journal/-wal 会拿不到补位，幽灵节点无法自愈",
        )

    def test_sidecar_predicate_covers_all_families(self):
        source = read("src/platform/paths_safety.rs")
        self.assertIn("pub fn is_sqlite_sidecar_path", source)
        body = rust_function_body(source, "pub fn is_sqlite_sidecar_path")
        for suffix in (
            ".db-shm",
            ".db-wal",
            ".db-journal",
            ".sqlite-shm",
            ".sqlite-wal",
            ".sqlite-journal",
            ".sqlite3-shm",
            ".sqlite3-wal",
            ".sqlite3-journal",
        ):
            self.assertIn(suffix, body, f"边车判定缺少 {suffix}，补位覆盖会漏")

    def test_non_shm_sidecar_keeps_passthrough(self):
        source = read("src/hook/media_fuse.rs")
        self.assertIn(
            "if !is_sqlite_shm_sidecar_path(&normalized_path) {",
            source,
            "补位之后必须对 -wal/-journal 提前返回：它们没有需要拦截的写入探针，"
            "保持原生直通才不会把每次打开都拉进用户态",
        )


if __name__ == "__main__":
    unittest.main()
