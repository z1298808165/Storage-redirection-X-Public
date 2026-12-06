// 事件上报程序：从 syscall 包装函数的 pt_regs 取用户态路径，写进 ringbuf。
//
// 架构差异（用 -D 传入，见 assets/ebpf/README.md）：
// - 两边的 syscall 包装函数都是 `xxx_sys_*(const struct pt_regs *regs)`，
//   所以先按 PTREGS_ARG 取出那个指针，再按各架构的寄存器序号取值。
// - arm64：x0..x30 + sp/pc/pstate，openat 是 (x0 dfd, x1 name, x2 flags)。
// - x86_64：r15..ss 共 21 项，openat 是 (di dfd, si name, dx flags, r10 mode)。
typedef unsigned int __u32;
typedef unsigned long long __u64;

#ifndef FNAME_ARG
#define FNAME_ARG 1
#endif
// mkdir/rmdir/unlink/rename/truncate 这类 path-only syscall 没有 dirfd 参数：
// 置位后跳过 dfd 读取（事件里 dfd 恒为 AT_FDCWD 语义）。
#ifdef DFD_NONE
#define READ_DFD 0
#else
#define READ_DFD 1
#endif
#ifndef DFD_ARG
#define DFD_ARG 0
#endif
#ifndef FLAGS_ARG
#define FLAGS_ARG 2
#endif
#ifndef PTREGS_ARG
#define PTREGS_ARG 0
#endif
#ifndef KIND
#define KIND 1
#endif
#define REG_COUNT 32
#define PATH_MAX 160

struct kernel_pt_regs {
    unsigned long regs[REG_COUNT];
};

struct probe_ctx {
    unsigned long regs[REG_COUNT];
};

struct evt {
    __u32 pid;
    __u32 tgid;
    __u32 uid;
    __u32 kind;
    int dfd;
    int dfd2;
    __u32 flags;
    __u32 pad;
    char path[PATH_MAX];
    char path2[PATH_MAX];
};

static long (*bpf_probe_read_kernel)(void *dst, __u32 size, const void *src) = (void *)113;
static long (*bpf_probe_read_user)(void *dst, __u32 size, const void *src) = (void *)112;
static long (*bpf_probe_read_user_str)(void *dst, __u32 size, const void *src) = (void *)114;
static __u64 (*bpf_get_current_pid_tgid)(void) = (void *)14;
static __u64 (*bpf_get_current_uid_gid)(void) = (void *)15;
static long (*bpf_ringbuf_output)(void *ringbuf, void *data, __u64 size, __u64 flags) = (void *)130;
// 读当前进程 comm：用来在 BPF 侧直接排除模块自己的进程（srx_/srx- 前缀）。
// 这样不需要排除表，也就不需要任何周期性刷新。
static long (*bpf_get_current_comm)(void *buf, __u32 size) = (void *)16;
static void *(*bpf_map_lookup_elem)(void *map, const void *key) = (void *)1;

#define W(a, b, c, d, e, f, g, h) \
    ((__u64)(a) | ((__u64)(b) << 8) | ((__u64)(c) << 16) | ((__u64)(d) << 24) | \
     ((__u64)(e) << 32) | ((__u64)(f) << 40) | ((__u64)(g) << 48) | ((__u64)(h) << 56))

// 用 64 位常量强制生成 ld_imm64（32 位会被折叠成 imm32，verifier 不认作 map 指针），
// 加载器把这条指令改成 BPF_PSEUDO_MAP_FD + 真实 fd。
#define RING_MAP_PTR ((void *)(long)0x5a5a123400000000ULL)
// 丢事件计数：ringbuf 满或写失败时自增（per-CPU 数组，key 恒为 0）。
// 用户态周期读取并在变化时告警——inotify 有 IN_Q_OVERFLOW 补偿，ring 没有，
// 至少要能观测到"丢了"。
#define DROP_MAP_PTR ((void *)(long)0x5a5a777700000000ULL)

// 与监视器的口径对齐：只记写打开。
#define O_ACCMODE_MASK 3u
#define O_CREAT_F 0x40u
#define O_TRUNC_F 0x200u
#define FLAGS_NA 0xffffffffu

static int is_writable_open(__u32 flags)
{
    return (flags & O_ACCMODE_MASK) != 0 || (flags & O_CREAT_F) || (flags & O_TRUNC_F);
}

static int is_module_process(void)
{
    char comm[16] = {};
    if (bpf_get_current_comm(comm, sizeof(comm)) != 0)
        return 0;
    if (comm[0] != 's' || comm[1] != 'r' || comm[2] != 'x')
        return 0;
    return comm[3] == '_' || comm[3] == '-';
}

static int path_allowed(const struct evt *e)
{
    // 相对路径在 BPF 侧无法还原（要沿 fd -> file -> dentry 走链）。有真实 dirfd 的
    // 交给用户态用 /proc/<pid>/fd/<dfd> 还原；AT_FDCWD(-100) 的由用户态读
    // /proc/<tgid>/cwd 还原——但只对应用 uid 放行：系统进程大量 /sys、/proc 相对访问
    // 会灌爆 ring，这是 inotify 侧看不到的噪声源。
    if (e->path[0] != '/')
        return e->dfd >= 0 || (e->dfd == -100 && e->uid >= 10000);
    __u64 w0 = *(const __u64 *)e->path;
    __u64 w1 = *(const __u64 *)(e->path + 8);
    if (w0 == W('/', 's', 't', 'o', 'r', 'a', 'g', 'e'))
        return 1;
    if (w0 == W('/', 'd', 'a', 't', 'a', '/', 'm', 'e') && (w1 & 0xFFFFFF) == W('d', 'i', 'a', 0, 0, 0, 0, 0))
        return 1;
    if (w0 == W('/', 'm', 'n', 't', '/', 'u', 's', 'e'))
        return 1;
    if (w0 == W('/', 'm', 'n', 't', '/', 'r', 'u', 'n'))
        return 1;
    return 0;
}

__attribute__((section(".text"), used))
int probe_evt(struct probe_ctx *ctx)
{
    struct kernel_pt_regs *regs = (struct kernel_pt_regs *)ctx->regs[PTREGS_ARG];

    if (is_module_process())
        return 0;
    __u64 pidtgid = bpf_get_current_pid_tgid();
    __u32 tgid = (__u32)(pidtgid >> 32);

    void *fname = 0;
    if (bpf_probe_read_kernel(&fname, sizeof(fname), &regs->regs[FNAME_ARG]) != 0)
        return 0;

    struct evt e = {};
    e.kind = KIND;
    e.tgid = tgid;
    e.pid = (__u32)pidtgid;
    e.uid = (__u32)bpf_get_current_uid_gid();
#if READ_DFD
    if (bpf_probe_read_kernel(&e.dfd, sizeof(e.dfd), &regs->regs[DFD_ARG]) != 0)
        e.dfd = -100;
#else
    e.dfd = -100;
#endif

    e.flags = FLAGS_NA;
#if KIND == 1 || KIND == 3
#if KIND == 3
    // openat2(dfd, filename, struct open_how *how, size)：flags 在 how 的第一个字段。
    unsigned long long how_ptr = 0;
    if (bpf_probe_read_kernel(&how_ptr, sizeof(how_ptr), &regs->regs[FLAGS_ARG]) == 0 && how_ptr != 0) {
        __u64 how_flags = 0;
        if (bpf_probe_read_user(&how_flags, sizeof(how_flags), (const void *)how_ptr) == 0)
            e.flags = (__u32)how_flags;
    }
#else
    unsigned long long raw_flags = 0;
    if (bpf_probe_read_kernel(&raw_flags, sizeof(raw_flags), &regs->regs[FLAGS_ARG]) == 0)
        e.flags = (__u32)raw_flags;
#endif
    if (e.flags != FLAGS_NA && !is_writable_open(e.flags))
        return 0;
#endif

    if (bpf_probe_read_user_str(e.path, sizeof(e.path), fname) < 1)
        return 0;

#ifdef PATH2_ARG
    void *fname2 = 0;
    if (bpf_probe_read_kernel(&fname2, sizeof(fname2), &regs->regs[PATH2_ARG]) == 0)
        bpf_probe_read_user_str(e.path2, sizeof(e.path2), fname2);
#if READ_DFD
    if (bpf_probe_read_kernel(&e.dfd2, sizeof(e.dfd2), &regs->regs[DFD2_ARG]) != 0)
        e.dfd2 = -100;
#else
    e.dfd2 = -100;
#endif
#endif

    if (!path_allowed(&e))
        return 0;
    if (bpf_ringbuf_output(RING_MAP_PTR, &e, sizeof(e), 0) != 0) {
        __u32 key = 0;
        __u64 *dropped = bpf_map_lookup_elem(DROP_MAP_PTR, &key);
        if (dropped)
            // 普通累加而非 __sync_fetch_and_add：后者生成 BPF_STX|BPF_ATOMIC 且
            // imm=BPF_ADD|BPF_FETCH，5.15 的 arm64 JIT 只认纯 BPF_ADD（5.10 甚至
            // 没有任何 BPF_ATOMIC 分支），fetch 变体直接 -EINVAL → 程序加载失败
            // （errno=524 ENOTSUPP），16 条程序全军覆没。这里是 per-CPU 数组 map
            // 的本 CPU 值，kprobe 原子上下文内同 CPU 不会并发跑两条程序，普通
            // 累加语义等价。
            (*dropped) += 1;
    }
    return 0;
}
