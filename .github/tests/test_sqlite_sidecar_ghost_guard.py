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
3. `media_fuse::prepare_private_owner_sqlite_sidecar` 必须对整族 SQLite 入口做同一
   门禁：`.db`/`-wal`/`-shm`/`-journal` 只要 MP 能打开后端，都要摘掉 FUSE 直通。
   只摘 `-shm` 会让 passthrough 写入绕过 FUSE inode 的 size 更新，另一条通道永久
   读到旧 size，SQLite 判损坏后删库；这正是 XRadiant 反复复发的机制。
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

    def test_whole_sqlite_family_clears_passthrough(self):
        source = read("src/hook/media_fuse.rs")
        body = rust_function_body(
            source, "pub fn prepare_private_owner_sqlite_sidecar")
        self.assertNotIn(
            "if !is_sqlite_shm_sidecar_path(&normalized_path) {",
            body,
            "不能只对 -shm 摘直通：.db/-wal/-journal 的 passthrough 写入同样不更新 "
            "FUSE inode 的 size",
        )
        self.assertIn(
            "should_use_userspace_for_private_owner_sqlite(&normalized_path, &owner_package, user_id)",
            body,
            "整族入口必须走与 ShouldOpenWithFuse 相同的属主/调用方判据",
        )
        self.assertIn(
            "media_provider_can_open_backend(&backend_path)",
            body,
            "MP 打不开的 owner-only 入口必须保持直通，不能把 EACCES 透传给应用",
        )

    def test_host_passthrough_exclusion_covers_whole_family(self):
        source = read("src/fuse_redirect/policy.rs")
        start = source.index("fn should_exclude_media_sqlite_passthrough_rel(")
        body = source[start:source.index(
            "fn should_exclude_passthrough_mmap_log_rel(", start)]
        self.assertIn(
            "paths::is_sqlite_database_or_sidecar_path(rel)",
            body,
            "宿主侧 passthrough 排除必须按整族 SQLite 判定，不能只认 -shm",
        )
        self.assertNotIn('ends_with("-shm")', body)
        self.assertNotIn(
            "is_monitor_only_private_sqlite",
            body,
            "跨属主 peer 读取不能继承自有 media 的 fail-closed",
        )

    def test_system_writer_private_media_path_is_not_redirected_to_sandbox(self):
        """MediaProvider 处理自有私有入口时，不能再套用 app writer fallback。

        应用路径恢复成 MP bind 后，MP 内部仍可能用 /storage/emulated/<user>/...
        打开同一个私有文件；若这里继续走 fallback，就会再次落到
        Android/data/<pkg>/sdcard，形成沙盒镜像与真实媒体目录的分裂。
        """
        source = read("src/redirect/engine.rs")
        body = rust_function_body(source, "fn process_system_writer_redirect")
        self.assertNotIn(
            "if is_data_media\n        && (is_system_writer_default_sandbox_path(",
            body,
            "私有入口放行不能只看是否已是 /data/media 形态",
        )
        self.assertIn(
            "is_system_writer_default_sandbox_path(\n        &resolved_path",
            body,
        )
        self.assertIn(
            "is_system_writer_android_private_storage_path(\n        &resolved_path",
            body,
        )
        self.assertIn('"private_backend_input"', body)

    def test_database_create_ghost_retry_covers_both_entries(self):
        source = read("src/hook/ops/open.rs")
        self.assertEqual(
            source.count("ensure_private_owner_sqlite_database_name("),
            2,
            "open 与 openat 都必须在 O_CREAT+ENOENT 时补主库名并重试一次",
        )
        self.assertEqual(
            source.count("paths::is_sqlite_database_path(path_for_decision.as_ref())"),
            2,
        )
        paths = read("src/platform/paths_safety.rs")
        self.assertIn("pub fn is_sqlite_database_path", paths)

    def test_media_directory_ghost_retry(self):
        media = read("src/hook/media_fuse.rs")
        dirs = read("src/hook/ops/mutation/dir.rs")
        self.assertIn("pub fn ensure_private_owner_media_directory", media)
        self.assertEqual(
            dirs.count("ensure_private_owner_media_directory("),
            1,
            "mkdir 入口必须在 EEXIST/ENOENT 时补建自有 media 后端目录",
        )

    def test_private_restore_pending_is_category_aware(self):
        pending = read("src/mount/own_private_pending.rs")
        self.assertIn("pub enum PrivateRestoreKind", pending)
        self.assertIn("pending |= kind.bit()", pending)
        self.assertIn("pending & !kind.bit()", pending)
        self.assertIn("pending & !kind.bit() & !PENDING_REFRESH_REASON", pending)
        self.assertIn("const PENDING_REFRESH_REASON", pending)
        self.assertIn("const MARKER_VERSION", pending)
        self.assertIn("pending | PENDING_REFRESH_REASON", pending)
        self.assertIn("& !PENDING_REFRESH_REASON", pending)
        self.assertIn("if kind == PrivateRestoreKind::Media", pending)
        self.assertIn("marker_text(0, ready_failures, pending)", pending)
        apply = read("src/mount/apply.rs")
        self.assertIn("note_success(&self.package_name, restore_kind)", apply)
        self.assertIn("note_failure(", apply)
        self.assertIn("restore_kind,\n", apply)
        daemon = read("src/daemon.rs")
        self.assertIn("own_private_pending::is_pending", daemon)
        self.assertIn("!pending_retry", daemon)
        self.assertIn("if incremental_change && !pending_retry", daemon)
        self.assertIn("own_private_pending::is_pending(&request.package_name)", read("src/daemon_mount.rs"))

    def test_media_generation_candidate_covers_view_only_ghost(self):
        mount = read("src/mount.rs")
        self.assertIn("/proc/1/root/mnt/user/{user}/emulated/{user}/Android/media/{package_name}", mount)
        daemon = read("src/daemon.rs")
        self.assertIn("let media_restore_stale = has_mount_state", daemon)

    def test_host_fuse_fallback_is_observable_and_retry_never_gives_up(self):
        pending = read("src/mount/own_private_pending.rs")
        self.assertNotIn("const MAX_READY_FAILURES: u32 = 20;", pending)
        self.assertIn("300_000", pending)
        callbacks = read("src/fuse_redirect/callbacks.rs")
        self.assertIn("media sqlite reached host fuse before mp restore", callbacks)

    def test_full_view_media_sqlite_fails_closed_with_eagain(self):
        callbacks = read("src/fuse_redirect/callbacks.rs")
        policy = read("src/fuse_redirect/policy.rs")
        self.assertIn("pub(super) fn is_full_storage_view", policy)
        self.assertIn("media sqlite refused on host fuse before mp restore", callbacks)
        self.assertIn("Errno::EAGAIN", callbacks)
        self.assertIn("refuse_host_fuse_media_sqlite", callbacks)
        self.assertIn("own_private_pending::note_refresh", callbacks)

    def test_pending_marker_transactions_are_locked_and_atomic(self):
        pending = read("src/mount/own_private_pending.rs")
        self.assertIn("struct PendingDirLock", pending)
        self.assertIn("libc::flock(dir.as_raw_fd(), libc::LOCK_EX)", pending)
        self.assertIn("fn write_marker_atomic", pending)
        self.assertIn("std::fs::rename(&temp, path)", pending)
        self.assertIn("fn remove_marker(path: &str)", pending)
        self.assertNotIn("std::fs::write(", pending)
        self.assertIn("pub fn clear(package: &str)", pending)
        self.assertIn("fn corrupted_marker()", pending)
        self.assertIn("(0, 0, ALL_PENDING_BITS)", pending)
        self.assertIn("pending == 0", pending)

    def test_pending_markers_follow_executable_plan_lifecycle(self):
        daemon = read("src/daemon.rs")
        mount = read("src/daemon_mount.rs")
        self.assertIn("own private pending cleared without reconcile plan", daemon)
        self.assertEqual(
            mount.count("own_private_pending::clear(&request.package_name)"),
            2,
            "Disable 与无规则成功路径都必须清理 pending marker",
        )

    def test_media_generation_preserves_last_known_and_bypasses_missing_only(self):
        daemon = read("src/daemon.rs")
        self.assertIn("static LAST_MEDIA_PROVIDER_GENERATION: Mutex<Option<Vec<(i32, u64)>>>", daemon)
        self.assertIn("static MEDIA_PROVIDER_ABSENT", daemon)
        self.assertIn("preserved last known generation", daemon)
        self.assertIn("previous != &media_generations", daemon)
        self.assertIn("media_restore_stale: bool", daemon)
        self.assertIn("|| self.media_restore_stale", daemon)
        self.assertIn("if !cache_hit {", daemon)
        self.assertIn("let media_ready = if !cache_hit && media_related_change", daemon)

    def test_database_ghost_retry_is_media_only(self):
        media = read("src/hook/media_fuse.rs")
        body = rust_function_body(
            media, "pub fn ensure_private_owner_sqlite_database_name")
        self.assertIn("private_owner_media_package(&normalized_path)", body)
        self.assertIn("paths::eq_ignore_case(media_package, &owner_package)", body)
        self.assertIn("paths::is_sqlite_database_path(&normalized_path)", body)


if __name__ == "__main__":
    unittest.main()
