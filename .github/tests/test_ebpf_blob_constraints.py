"""eBPF 指令块（assets/ebpf/ev_*.bin）的内核兼容性守卫。

背景（2026-12-05 排查 errno=524）：5.15 的 arm64 JIT 对
BPF_STX|BPF_ATOMIC 且 imm=BPF_ADD|BPF_FETCH（fetch 原子加）直接
-EINVAL，程序加载失败返回内核内部错误码 ENOTSUPP=524，16 条探测
程序全军覆没。而 eBPF 后端的能力地板是 bpf_ringbuf_output=内核
5.8，所以**约定指令集只用 5.1 以前就支持的 opcode**（5.1 < 5.8，
对一切支持 ringbuf 的内核必然可用；内核只会增加 opcode 支持，
不会删除），不再逐内核适配。

本守卫把约定变成机器断言：重新生成或修改 events.c 后，任何超出
白名单的 opcode（尤其 BPF_ATOMIC 家族）都会让测试失败，强制先
核对目标内核 JIT 支持再合入。

参考 JIT 实现版本（审计留档 temp/ebpf-audit/）：
- arch/arm64/net/bpf_jit_comp.c：v5.10 / v5.15 / v6.1 / v6.6 / v6.12
- arch/x86/net/bpf_jit_comp.c：同上
"""

import struct
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
EBPF_DIR = ROOT / "assets" / "ebpf"

# ld_imm64（16 字节）的 opcode；高 32 位 imm 承载 map 魔法常量。
LD_IMM64 = 0x18
# 加载器约定的 map 占位常量（高 32 位），见 assets/ebpf/README.md。
MAGIC_RING = 0x5A5A1234
MAGIC_DROP = 0x5A5A7777
# 配对探针（mkdir/mkdirat）的暂存表占位常量。
MAGIC_INFLIGHT = 0x5A5A8888

# 允许出现的 opcode 白名单（ld_imm64 的第二半是 0x00，一并放行）。
# 标注为各 opcode 首次可用的内核版本；全部 ≤5.1，而 ringbuf 地板是 5.8。
ALLOWED_OPCODES = {
    0x00,  # ld_imm64 第二半 / ld_imm32 —— 3.18
    0x05,  # BPF_JMP|BPF_JA —— 3.18
    0x07,  # BPF_ALU64|BPF_ADD —— 3.18
    0x15,  # BPF_JMP|BPF_JEQ|BPF_K —— 3.18
    0x16,  # BPF_JMP32|BPF_JEQ|BPF_K —— 5.1
    0x18,  # BPF_LD|BPF_IMM|BPF_DW（ld_imm64，map 指针/helper ID）—— 3.18
    0x1D,  # BPF_JMP|BPF_JNE|BPF_X —— 3.18
    0x4F,  # BPF_ALU64|BPF_OR|BPF_X —— 3.18
    0x54,  # BPF_ALU32|BPF_OR|BPF_K —— 3.18
    0x55,  # BPF_JMP|BPF_JGE|BPF_K —— 3.18
    0x56,  # BPF_JMP32|BPF_JGE|BPF_K —— 5.1
    0x57,  # BPF_ALU64|BPF_AND|BPF_K —— 3.18
    0x61,  # BPF_LDX|BPF_MEM|BPF_W —— 3.18
    0x63,  # BPF_STX|BPF_MEM|BPF_W —— 3.18
    0x66,  # BPF_JMP32|BPF_JSGT|BPF_K —— 5.1
    0x67,  # BPF_ALU64|BPF_LSH|BPF_K —— 3.18
    0x6D,  # BPF_JMP32|BPF_JSLE|BPF_X —— 5.1
    0x71,  # BPF_LDX|BPF_MEM|BPF_H —— 3.18
    0x77,  # BPF_ALU64|BPF_RSH|BPF_K —— 3.18
    0x79,  # BPF_LDX|BPF_MEM|BPF_DW —— 3.18
    0x7B,  # BPF_STX|BPF_MEM|BPF_DW —— 3.18
    0x85,  # BPF_JMP|BPF_CALL（helper 调用）—— 3.18
    0x95,  # BPF_JMP|BPF_EXIT —— 3.18
    0xA6,  # BPF_JMP32|BPF_JLT|BPF_K —— 5.1
    0xB4,  # BPF_ALU32|BPF_MOV|BPF_K —— 3.18
    0xB7,  # BPF_ALU64|BPF_MOV|BPF_K —— 3.18
    0xBF,  # BPF_ALU64|BPF_MOV|BPF_X —— 3.18
    0xC5,  # BPF_JMP|BPF_JSLT|BPF_K —— 5.1
}

# BPF_STX|BPF_ATOMIC（arm64 5.15 JIT 只认纯 BPF_ADD，fetch 变体 -EINVAL）。
ATOMIC_MASK_CLASS = 0x03  # BPF_STX
ATOMIC_MASK_OP = 0xC0  # BPF_ATOMIC 位

# 5.1 之后的指令在 ringbuf 地板（5.8）下必然可用，但为防误报保留扩展点：
# 如未来必须用更新指令，先核对目标内核 JIT 再把 opcode 加进白名单并注明依据。


def decode_instructions(blob: bytes):
    """按 8 字节一条解析，ld_imm64 按 16 字节跳过。

    返回 (opcode 列表, [(高 32 位 imm, 所在序号)])。
    """
    if len(blob) % 8 != 0:
        raise AssertionError(f"指令块长度 {len(blob)} 不是 8 的倍数")
    opcodes = []
    magic_imms = []
    index = 0
    while index * 8 < len(blob):
        code = blob[index * 8]
        if code == LD_IMM64:
            _, _, _, imm_hi = struct.unpack_from("<BBHi", blob, index * 8 + 8)
            magic_imms.append(imm_hi)
            opcodes.append(code)
            index += 2
        else:
            opcodes.append(code)
            index += 1
    return opcodes, magic_imms


class EbpfBlobConstraintTest(unittest.TestCase):
    def setUp(self):
        blobs = sorted(EBPF_DIR.glob("ev_*.bin"))
        self.blobs = blobs
        self.assertEqual(
            len(blobs),
            36,
            "应有 18 条程序（含 mkdir/mkdirat 的 kentry/kret 配对）× 2 架构 = 36 个指令块",
        )

    @staticmethod
    def expected_magics(name: str):
        """按程序变体要求不同的 map 占位常量集合。

        - kentry（配对入口）：只暂存到 inflight map，不写 ringbuf；
          暂存失败计丢事件（drop）。
        - kret（配对返回）：ringbuf 上送 + 丢事件计数 + inflight 查删。
        - 直报（其余全部）：ringbuf 上送 + 丢事件计数。
        """
        if "_kentry_" in name:
            return {MAGIC_INFLIGHT, MAGIC_DROP}
        if "_kret_" in name:
            return {MAGIC_RING, MAGIC_DROP, MAGIC_INFLIGHT}
        return {MAGIC_RING, MAGIC_DROP}

    def test_no_atomic_instructions(self):
        """fetch 原子指令是 5.15 arm64 JIT 524 的直接根因，全量禁用。"""
        for blob in self.blobs:
            opcodes, _ = decode_instructions(blob.read_bytes())
            atomics = [
                code for code in opcodes
                if (code & 0x07) == ATOMIC_MASK_CLASS and (code & 0xF0) == ATOMIC_MASK_OP
            ]
            self.assertEqual(
                atomics,
                [],
                f"{blob.name} 含 BPF_ATOMIC 指令 {[f'{c:#04x}' for c in atomics]}，"
                "5.15 及更早 arm64 JIT 会拒绝（errno=524），见 assets/ebpf/README.md",
            )

    def test_all_opcodes_in_whitelist(self):
        """白名单 = 5.1 前就支持的指令集，对一切 ringbuf 内核（≥5.8）可用。"""
        for blob in self.blobs:
            opcodes, _ = decode_instructions(blob.read_bytes())
            unknown = sorted(set(opcodes) - ALLOWED_OPCODES)
            self.assertEqual(
                unknown,
                [],
                f"{blob.name} 出现白名单外 opcode {[f'{c:#04x}' for c in unknown]}，"
                "先核对其内核版本门槛是否 ≤5.8 再加白名单并注明依据",
            )

    def test_magic_constants_present(self):
        """加载器按魔法常量识别 map 指针并改写 fd，丢了就无法加载。"""
        for blob in self.blobs:
            _, magic_imms = decode_instructions(blob.read_bytes())
            missing = self.expected_magics(blob.name) - set(magic_imms)
            self.assertEqual(
                missing,
                set(),
                f"{blob.name} 缺 map 占位常量 {[hex(m) for m in missing]}",
            )

    def test_events_c_has_no_gcc_atomics(self):
        """源码层面禁用 __sync_* 内建：会生成 BPF_ATOMIC（理由同上）。

        只查代码，不查注释——注释里可能引用 __sync_fetch_and_add 来解释
        为什么禁止它。
        """
        source = (EBPF_DIR / "events.c").read_text(encoding="utf-8")
        code_only = "\n".join(
            line.split("//", 1)[0] for line in source.splitlines()
        )
        self.assertNotIn("__sync_", code_only, "events.c 代码不得使用 __sync_* 原子内建")
        self.assertNotIn("__atomic_", code_only, "events.c 代码不得使用 __atomic_* 原子内建")


if __name__ == "__main__":
    unittest.main()
