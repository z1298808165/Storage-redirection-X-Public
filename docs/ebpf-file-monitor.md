# eBPF 文件访问采集

模块的文件监视能力，核心是回答三个问题：**谁**（哪个应用或系统组件）、**对哪个路径**、
**做了什么**（写打开、建目录、删除、重命名、属性变更）。eBPF 后端在 daemon 进程内用内核
探针直接采集这些事实，写进 `file_monitor.log`，与管理界面的监视视图同源。

## 为什么需要它

原来的监视靠 inotify 目录树：为每个被监视目录在用户态保存一条路径链。真机上监视 1.7 万个
目录时，这份表常驻约 8MB；而且它**只能看见建过 watch 的目录**——watch 预算用完、或某个目录
不在任何应用的"根"下面，那里的访问就完全不可见。

eBPF 把这件事搬进内核：路径由内核在事件发生时给出，用户态不再保存任何目录表。

## 优势

| 维度 | eBPF 后端 | inotify 目录树 |
|---|---|---|
| 内存 | ringbuf 256KB + 两张小表 | 每个被监视目录一条路径链，真机约 8MB |
| 覆盖范围 | 存储根下**全部路径**，包括监视树外的（如 `Android/data/` 下没有应用归属的目录） | 受 watch 预算与应用根限制 |
| 归因方式 | 内核直接给出调用者 uid/pid，记录 `identify_method=ebpf_uid` | 靠目录归属反推，`owner_uid`/`watch_package` 兜底 |
| 事件完整度 | rename 带**新旧两条路径**；delete、属性变更都能采到 | rename 拆成两条独立事件；属性只给 mask |
| 维护成本 | 无目录表：不需要死条目剪枝、缺失根重试、溢出对账 | 需要上述三套自愈逻辑 |
| 开销 | 路径在事件发生时一次读到位，用户态不做目录遍历 | 每次重配要扫树、建 watch |

一句话：**同样的功能，更少的常驻内存、更大的覆盖范围、更强的归因**。

## 实现要点

- 用 kprobe 挂 16 个 syscall：`openat`/`openat2`（写打开）、`mkdirat`/`mkdir`、
  `unlinkat`/`unlink`/`rmdir`、`renameat2`/`renameat`/`rename`、
  `linkat`/`symlinkat`（建链接，按创建事件记录）、
  `fchmodat`/`fchownat`/`utimensat`/`truncate`（属性类，默认被过滤器排除）。
- 过滤在**内核侧**完成，进入 ring 的都是有效事件：
  1. 路径必须落在存储根（`/storage`、`/data/media`、`/mnt/user`、`/mnt/runtime`）；
  2. 排除模块自身进程（comm 以 `srx_`/`srx-` 开头，含 daemon/宿主/看门狗/绑定助手）——
     宿主代开会把一次访问放大成两条，真机实测瞬间 8 万条里 99.9% 是它；
  3. 只记**写打开**，读打开不上报，与监视器的过滤器口径一致。
- 用户态负责三件事：dirfd 相对路径还原（`/proc/<tgid>/fd/<dfd>`）、展示路径归一
  （`/data/media`、`/mnt/user` 统一成 `/storage/emulated/...`）、按 uid 解析包名
  （解析不出或共享 uid 时，走与 inotify **完全相同**的反查链，不构造伪造包名）。
- 记录进入 `file_monitor.log` 时与 inotify 侧共用同一套过滤器（`excluded_paths`、
  `excluded_operations`），因此用户在界面里排除的操作对两条后端同样生效。

## 与 inotify 的关系

- **默认单后端**：eBPF 能挂上钩子时，daemon 不再建 inotify 目录树，记录全部来自 eBPF；
  省掉目录表那约 8MB 常驻内存，也避免同一次写入被两条后端各记一遍。
- **自动兜底**：内核不支持（无 tracefs、`bpf()` 被拒、kprobe 挂不上）时 eBPF 整体不启动，
  自动退回 inotify 目录树，功能不退化。
- **调试用的反向开关**：创建 `logs/.ebpf_force_dual` 可临时让两条后端并行（用于覆盖率对账），
  面向排障，不在设置界面出现。

## 记录长什么样

一条观察记录的形态（字段含义见 [文件监视记录字段](monitor-record-fields.md)）：

| 列 | 内容 |
|---|---|
| 样例 | 2026-12-03 15:19:59\|com.android.providers.media.module\|…\|OPEN\|/storage/emulated/0/Pictures/.pending-… \|identify_method=ebpf_uid\|event_role=observation\|op=open:write\|source=ebpf |

`source=ebpf` 标明来源；`identify_method=ebpf_uid` 表示按调用者 uid 归因；
`op=attrib` 这类默认被过滤器排除的操作，只有在用户放开过滤后才会出现。

## 已知限制

1. **长持有 fd 的后续写入看不到**：inotify 盯目录，能收到 `IN_MODIFY`；eBPF 只在 open 时
   记录，监视启动前就已打开、之后持续写的文件不会被再次记录。
2. **ring 满只丢不补**：inotify 有 `IN_Q_OVERFLOW` 补偿，eBPF 的 ring 满时事件直接丢，
   只提供计数器与告警（`ebpf ring dropped events total=N`），不做回补。
3. **无法归因的调用者会被丢弃**：root/系统进程写公共路径时反查不到包名，这类事件不落盘
   ——监视记录以包名为主键，宁可缺一条也不写假包名。
4. **相对路径分两类**：带真实 dirfd 的由用户态 `/proc/<tgid>/fd/<dfd>` 还原；
   `AT_FDCWD` + 相对路径只对**应用 uid** 放行（用户态读 `/proc/<tgid>/cwd` 还原），
   系统进程的这类访问不采集——它们是 `/sys`、`/proc` 的噪声源。
5. **强制双跑时的语义差**：eBPF 在 open 时上报、inotify 在 close_write 时上报；一次从 open 到
   close 超过 2 秒的慢写会留下两条 OPEN 记录。默认单后端不存在该现象，只在用
   `logs/.ebpf_force_dual` 调试时出现。

## 排障

判断当前走的是哪条链路、`.ebpf_state` 各取值的含义、部分钩子失败意味着什么，
见 [troubleshooting](troubleshooting.md#文件监视走的是哪条采集链路)。
