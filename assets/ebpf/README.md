# eBPF 采集指令块

`ev_*.bin` 是 `events.c` 编译出的 eBPF 指令（每个文件是一条程序的 `.text`），
由 `src/ebpf_monitor.rs` 用 `include_bytes!` 内嵌，运行时直接把指令交给
`bpf(BPF_PROG_LOAD)`——不依赖 libbpf，也不在构建期调用 clang。

## 重新生成

**只跑脚本，不要手敲命令**：

```sh
ANDROID_NDK=/path/to/ndk ./build.sh
```

脚本生成 16 条程序 × 2 个架构共 32 个 `.bin`。手敲命令很容易错，历史上已经错过两次：
arm64 的 path-only 变体套用过 x86_64 的寄存器下标、`renameat` 漏传第二路径宏——
两种错误都不会导致编译失败，只会让运行时采不到数据。

寄存器取值规则（脚本里已编码，改程序时对照）：

| 变体 | arm64 | x86_64 |
|---|---|---|
| `openat`/`openat2`/`unlinkat`/`mkdirat`/`fchmodat`/`fchownat`/`utimensat` | pt_regs=x0，dfd=x0，name=x1，flags=x2 | pt_regs=di，dfd=di，name=si，flags=dx |
| `renameat2`/`renameat` | 同上 + 新名=x3、新 dfd=x2 | 同上 + 新名=r10、新 dfd=dx |
| `unlink`/`rmdir`/`mkdir`/`truncate` | name=x0，无 dirfd（`DFD_NONE`） | name=di，无 dirfd |
| `rename` | 旧名=x0，新名=x1，无 dirfd | 旧名=di，新名=si |
| `linkat` | 新名=x3，新 dfd=x2 | 新名=r10，新 dfd=dx |
| `symlinkat` | linkpath=x2，新 dfd=x1 | linkpath=dx，新 dfd=si |

## 约束（改程序时要遵守）

- 不能出现字符串字面量：会生成 `.rodata` 重定位，而我们的加载器只搬 `.text`，
  verifier 会把这种指针当标量拒绝。格式串要么放栈上逐字符构造，要么不用。
- **禁用原子指令（`__sync_*` / `__atomic_*` 内建）**：它们生成 `BPF_STX|BPF_ATOMIC`，
  5.15 及更早的 arm64 JIT 只认 imm=纯 `BPF_ADD` 的变体，`BPF_ADD|BPF_FETCH`
  （fetch 原子加）直接 -EINVAL → 程序加载失败返回内核内部错误码
  ENOTSUPP=524，16 条程序全军覆没（2026-12-05 实测）。计数类需求用 per-CPU
  map 值普通累加替代（kprobe 原子上下文内同 CPU 独占，语义等价）。
- **指令集天花板 = 内核 5.1**（JMP32 与符号跳转类）：eBPF 后端的能力地板是
  `bpf_ringbuf_output` = 内核 5.8，5.1 < 5.8，因此白名单内指令对一切支持
  ringbuf 的内核可用，无需逐内核适配。`.github/tests/test_ebpf_blob_constraints.py`
  把该约束解码成机器断言，新 opcode 必须核对内核 JIT 门槛后加白名单并注明依据。
- map 指针用 64 位魔法常量占位，加载期由 `patch_map_fd` 改成 `BPF_PSEUDO_MAP_FD` + 真实 fd：
  `0x5a5a123400000000` ringbuf、`0x5a5a777700000000` 丢事件计数。
  （模块自身进程不再用表排除，改由 BPF 侧 `bpf_get_current_comm` 判断 comm 前缀。）
- `DFD_NONE` 必须与 `-DDFD_NONE`（无值）一起用：宏只看是否定义，写成 `-DDFD_NONE=0` 仍会跳过
  dirfd 读取，是最容易踩的空。
- 栈上数组（如 `char buf[PATH_MAX]`）要显式零初始化，否则 verifier 拒绝
  "invalid indirect read from stack"。
