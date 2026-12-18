"""FUSE 缓存一致性源码守卫（Issue #26/#28）。

多视图并发写场景下，内核缓存的 attr/页缓存/直通 backing 都会把读方冻结在
打开瞬间的尺寸上，相机 `.pending-*` 被复制/改名时即截断出损坏图。关闭
writeback 后，短 FUSE_READ 还会被内核当成 EOF 并缩小 i_size（Issue #28）。
这里用源码级断言防止这些修复被无意回退：
- 不再申请 FUSE_WRITEBACK_CACHE；
- ATTR_TTL 必须为 0；
- open/create 的直通应答不得携带任何 FOPEN 缓存标志；
- 直通 backing 注册键必须保持 (dev, ino) 粒度（内核 passthrough 禁止同 inode 多 backing）；
- max_readahead 必须在 INIT 中收敛到读缓冲上限，read 回调不得用内部上限把应答截短。
"""

import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
FUSE_DIR = ROOT / "src" / "fuse_redirect"


def read(name: str) -> str:
    return (FUSE_DIR / name).read_text(encoding="utf-8")


class FuseCacheConsistencyTest(unittest.TestCase):
    def test_writeback_cache_not_negotiated(self):
        callbacks = read("callbacks.rs")
        # 注释里可以提及该能力位（说明禁用原因），但绝不允许再向内核申请。
        self.assertNotIn(
            "add_capabilities(InitFlags::FUSE_WRITEBACK_CACHE)", callbacks
        )

    def test_attr_ttl_is_zero(self):
        self.assertIn("const ATTR_TTL: Duration = Duration::ZERO;", read("mod.rs"))

    def test_no_fopen_cache_flags_remain(self):
        for source in FUSE_DIR.glob("*.rs"):
            with self.subTest(source=source.name):
                self.assertNotIn("FOPEN_KEEP_CACHE", source.read_text(encoding="utf-8"))

    def test_read_replies_are_not_capped_to_internal_buffer(self):
        callbacks = read("callbacks.rs")
        self.assertIn("config.set_max_readahead(MAX_READ_SIZE as u32)", callbacks)
        self.assertIn("fn read_full_at(", callbacks)
        self.assertIn("let requested = size as usize;", callbacks)
        self.assertIn("read_full_at(&file, &mut buffer, offset)", callbacks)
        self.assertNotIn("(size as usize).min(MAX_READ_SIZE)", callbacks)

    def test_backing_key_stays_per_inode(self):
        # 内核 FUSE passthrough 要求同一 FUSE inode 的所有 open 回复复用同一
        # backing_id；按读写意图分桶会让第二个 backing 注册触发 EIO。
        mod = read("mod.rs")
        self.assertIn("backings: HashMap<(u64, u64), RegisteredBacking>", mod)
        self.assertNotIn("struct BackingKey", mod)
        registration = mod[mod.index("fn backing_for_open_file("):]
        registration = registration[: registration.index("\n    }")]
        self.assertIn("let key = (metadata.dev(), metadata.ino());", registration)
        self.assertNotIn("writable", registration)

    def test_open_create_share_backing_by_inode(self):
        callbacks = read("callbacks.rs")
        self.assertNotIn("backing_writable", callbacks)
        self.assertEqual(
            callbacks.count(
                "self.backing_for_open_file(fh, &file, || reply.open_backing(&file))"
            ),
            2,
        )


if __name__ == "__main__":
    unittest.main()
