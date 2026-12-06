// 事件上报程序：从 syscall 包装函数的 pt_regs 取用户态路径，写进 ringbuf。
//
// 架构差异（用 -D 传入，见 assets/ebpf/README.md）：
// - 两边的 syscall 包装函数都是 `xxx_sys_*(const struct pt_regs *regs)`，
//   所以先按 PTREGS_ARG 取出那个指针，再按各架构的寄存器序号取值。
// - arm64：x0..x30 + sp/pc/pstate，openat 是 (x0 dfd, x1 name, x2 flags)。
// - x86_64：r15..ss 共 21 项，openat 是 (di dfd, si name, dx flags, r10 mode)。
//
// 配对探针（仅 mkdir/mkdirat，build.sh 用 -DKENTRY/-DKRET 各编出一条程序）：
// - KENTRY（入口）：事件只暂存 inflight map（key=pid_tgid），不上送；
// - KRET（返回）：查表取回暂存事件、读真实返回值、填进 evt 的 ret 字段后
//   一次性上送再删表项。
//   为什么必须配对：kprobe 挂在入口，此处拿不到返回值；daemon 硬编码
//   ret=0 会把失败伪装成成功（王者 tencent/tbs 实证：路径从未落盘却显示
//   成功）。真实结果只有内核知道，必须从返回探针读。返回值寄存器：
//   arm64 是 x0 = regs[0]，x86_64 是 rax = regs[10]。事件数不变（每次
//   调用恰一条），mkdir 低频，LRU map 自淘汰无泄漏；同线程 syscall 串行，
//   键无碰撞（信号处理器打断+重启的两次进入各自完整配对，计数仍正确）。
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
// kretprobe 的 ctx 是返回点的 pt_regs 本体（不再是 syscall 包装函数的
// 参数指针），返回值所在寄存器下标由 build.sh 按架构传入。
#ifndef RET_ARG
#define RET_ARG 0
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
    // 配对探针（KRET）填内核真实返回值：>=0 成功，<0 为 -errno。
    // 直报事件与 KENTRY 暂存时的值恒为 0（入口处拿不到结果，
    // 用户态据 ret_verified 字段区分占位与真实结果）。
    int ret;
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
static long (*bpf_map_update_elem)(void *map, const void *key, const void *value, __u64 flags) = (void *)2;
static long (*bpf_map_delete_elem)(void *map, const void *key) = (void *)3;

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
// 配对探针的暂存表（BPF_MAP_TYPE_LRU_HASH，key=pid_tgid，容量见
// ebpf_monitor.rs 的创建参数）。入口存、返回取，超时残留由 LRU 自淘汰。
#define INFLIGHT_MAP_PTR ((void *)(long)0x5a5a888800000000ULL)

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

// 入口侧公共逻辑：读 pt_regs、读路径、跑过滤器。返回 0 表示 e 已就绪；
// 非 0 表示丢弃（模块自身进程 / 非写打开 / 路径不在监视范围 / 读取失败）。
static int collect_evt(struct probe_ctx *ctx, struct evt *e)
{
    struct kernel_pt_regs *regs = (struct kernel_pt_regs *)ctx->regs[PTREGS_ARG];

    if (is_module_process())
        return -1;
    __u64 pidtgid = bpf_get_current_pid_tgid();
    __u32 tgid = (__u32)(pidtgid >> 32);

    void *fname = 0;
    if (bpf_probe_read_kernel(&fname, sizeof(fname), &regs->regs[FNAME_ARG]) != 0)
        return -1;

    e->kind = KIND;
    e->tgid = tgid;
    e->pid = (__u32)pidtgid;
    e->uid = (__u32)bpf_get_current_uid_gid();
#if READ_DFD
    if (bpf_probe_read_kernel(&e->dfd, sizeof(e->dfd), &regs->regs[DFD_ARG]) != 0)
        e->dfd = -100;
#else
    e->dfd = -100;
#endif

    e->flags = FLAGS_NA;
#if KIND == 1 || KIND == 3
#if KIND == 3
    // openat2(dfd, filename, struct open_how *how, size)：flags 在 how 的第一个字段。
    unsigned long long how_ptr = 0;
    if (bpf_probe_read_kernel(&how_ptr, sizeof(how_ptr), &regs->regs[FLAGS_ARG]) == 0 && how_ptr != 0) {
        __u64 how_flags = 0;
        if (bpf_probe_read_user(&how_flags, sizeof(how_flags), (const void *)how_ptr) == 0)
            e->flags = (__u32)how_flags;
    }
#else
    unsigned long long raw_flags = 0;
    if (bpf_probe_read_kernel(&raw_flags, sizeof(raw_flags), &regs->regs[FLAGS_ARG]) == 0)
        e->flags = (__u32)raw_flags;
#endif
    if (e->flags != FLAGS_NA && !is_writable_open(e->flags))
        return -1;
#endif

    if (bpf_probe_read_user_str(e->path, sizeof(e->path), fname) < 1)
        return -1;

#ifdef PATH2_ARG
    void *fname2 = 0;
    if (bpf_probe_read_kernel(&fname2, sizeof(fname2), &regs->regs[PATH2_ARG]) == 0)
        bpf_probe_read_user_str(e->path2, sizeof(e->path2), fname2);
#if READ_DFD
    if (bpf_probe_read_kernel(&e->dfd2, sizeof(e->dfd2), &regs->regs[DFD2_ARG]) != 0)
        e->dfd2 = -100;
#else
    e->dfd2 = -100;
#endif
#endif

    if (!path_allowed(e))
        return -1;
    return 0;
}

// 暂存/上送失败都算丢事件：同一张 per-CPU 计数表（key 恒为 0）。
// 普通累加而非 __sync_fetch_and_add：后者生成 BPF_STX|BPF_ATOMIC 且
// imm=BPF_ADD|BPF_FETCH，5.15 的 arm64 JIT 只认纯 BPF_ADD（5.10 甚至
// 没有任何 BPF_ATOMIC 分支），fetch 变体直接 -EINVAL → 程序加载失败
// （errno=524 ENOTSUPP）。这里是 per-CPU 数组 map 的本 CPU 值，kprobe
// 原子上下文内同 CPU 不会并发跑两条程序，普通累加语义等价。
static void count_drop(void)
{
    __u32 key = 0;
    __u64 *dropped = bpf_map_lookup_elem(DROP_MAP_PTR, &key);
    if (dropped)
        (*dropped) += 1;
}

#if defined(KENTRY)
// 入口（配对）：只暂存。返回探针查不到这条调用时记录会缺一条，
// 暂存失败与 ringbuf 满同责，计入丢事件。
__attribute__((section(".text"), used))
int probe_evt(struct probe_ctx *ctx)
{
    struct evt e = {};
    if (collect_evt(ctx, &e) != 0)
        return 0;
    __u64 key = bpf_get_current_pid_tgid();
    if (bpf_map_update_elem(INFLIGHT_MAP_PTR, &key, &e, 0) != 0)
        count_drop();
    return 0;
}
#elif defined(KRET)
// 返回（配对）：读真实返回值、上送、删表项。查表未命中（暂存失败 /
// 残留被 LRU 淘汰）直接退出，不伪造事件。
__attribute__((section(".text"), used))
int probe_evt(struct probe_ctx *ctx)
{
    __u64 key = bpf_get_current_pid_tgid();
    struct evt *e = bpf_map_lookup_elem(INFLIGHT_MAP_PTR, &key);
    if (!e)
        return 0;
    unsigned long long result = 0;
    if (bpf_probe_read_kernel(&result, sizeof(result), &ctx->regs[RET_ARG]) != 0)
        return 0;
    e->ret = (int)result;
    if (bpf_ringbuf_output(RING_MAP_PTR, e, sizeof(*e), 0) != 0)
        count_drop();
    bpf_map_delete_elem(INFLIGHT_MAP_PTR, &key);
    return 0;
}
#else
// 直报（其余 syscall）：入口即上送，ret 恒 0（入口处拿不到真实结果）。
__attribute__((section(".text"), used))
int probe_evt(struct probe_ctx *ctx)
{
    struct evt e = {};
    if (collect_evt(ctx, &e) != 0)
        return 0;
    if (bpf_ringbuf_output(RING_MAP_PTR, &e, sizeof(e), 0) != 0)
        count_drop();
    return 0;
}
#endif
