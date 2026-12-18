# 共享 FUSE daemon 架构设计

本文记录 FUSE 挂载从“每个应用各自起一个服务”演进到“共享宿主会话 + 独立监督与
namespace 注入”的架构、根因分析和当前实现边界。早期分阶段迁移计划保留作为设计历史；其中身份账本、策略注册表、共享宿主接入和基础监督已经落地，文中的“目标架构”应按当前状态阅读。

参考实现：`huniangitb/Fuse-Proxy`（Android 13+ 用户态 FUSE 代理 + 挂载命名空间隔离）。本项目的共享宿主会话设计参考了该项目的思路并按实际架构适配，在此致谢。
该项目的 `injector` / `fuse_daemon` 分离结构是本方案的直接参照，差异见 §3。

---

## 1. 现状与失效窗口

### 1.1 当前结构

```
zygisk specialize_pre ──connect_companion──> root companion ──> companion_mount.rs（按应用挂载）
srx_daemon（持久）      ──reconcile 每 3s──> daemon_mount.rs
                                              └─ 共享宿主会话：FuseHost 建立 srx_fuse_host；应用侧 open_tree + move_mount 注入，失败时降级为 namespace bind
```

- 共享宿主会话：`src/fuse_host.rs` 在 daemon 启动时建立私有 mount namespace 和宿主 FUSE 会话，挂载源为 `srx_fuse_host[<pid>]`。
- 应用接入：`src/daemon_mount.rs` 与 `src/lifecycle/companion_mount.rs` 通过 `open_tree` + `move_mount` 注入共享宿主（**默认开启**）；接入不了就降级为 namespace bind，不再 fork per-app 会话。
- **per-app scoped FUSE 已退役**（原 `srx_fuse_redirect[<pid>]` 数据面）：那条 `fork` 出来的进程会 `setns` 进应用自己的 mount namespace，于是它自己就是该 namespace 的持有者——应用退出后 namespace 不销毁、它服务的挂载不消失、FUSE 连接不断开，它永远等不到「连接断开就退出」这个条件。真机实测单机累积 1198 个常驻会话（约 1.2 万线程），把 pid 号顶满后与模块无关的进程也会 `clone` EAGAIN，表现为 framework 反复重启（issue #4）。这类形态无法靠事后清理补救，只能不再产生：现在 FUSE 只有两种载体——共享宿主会话（进程不跟随应用生命周期）与 namespace bind（无进程）。
- 升级迁移：daemon 启动时一次性清理旧版本遗留的 `srx_fuse` 进程（`retire_legacy_scoped_sessions`）。判据只有 `comm=srx_fuse`，宿主（`srx_fuse_host`）与看门狗（`srx_watchdog`）不会被误伤。`srx_fuse_redirect` 前缀常量保留，用于识别并清理旧层。
- 状态落盘：`src/daemon_mount.rs:1643 write_mount_state`，字段为
  `version/package/uid/app_start_time/fuse_child=<pid>:<starttime>/target=`。
- 周期 reconcile：`src/daemon.rs:420 reconcile_running_apps`，间隔 3 秒
  （`PERIODIC_RECONCILE_INTERVAL_MS`）。
- 健康判定：`src/daemon_mount.rs:130 has_healthy_mount_state` →
  `has_dead_fuse_child`（比对 `/proc/<pid>` starttime）+ `mount_targets_present`
  （读 `/proc/<pid>/mountinfo`）+ `backend_mount_targets_responsive`（`open()` 探测 errno）。
- 死挂载清理：`src/fuse_redirect/config.rs:596 finish_failed_session`，ENOTCONN 不在
  `is_already_unmounted_errno`（`:643`）里，必须继续 `MNT_DETACH`。

### 1.1.1 现场诊断：FUSE 视图能不能用、为什么不能用

scoped 退役后只剩两条数据面（共享宿主 FUSE、namespace bind），因此「某台设备上某个应用
没有 FUSE」必须能从日志直接判定原因，而不是靠猜。每个挂载请求都会在结论里带原因，运行时
可检索这三类行：

- 启动一次性结论（每开机一行）：
  `fuse backend startup dev_fuse=<bool> host_session=<bool> capability=<state> legacy_scoped_retired=<n>`
- 宿主接入被跳过（逐根）：
  `fuse host session attach skipped pkg=<pkg> pid=<pid> root=<root> reason=<why>`
- 规则本该走 FUSE 但视图没建起来（逐请求）：
  `daemon|companion fuse view unavailable reason=<why> fallback=namespace_bind ... fuse_device=<bool> capability=<state> host_session=<bool>`
- 后端结论（每请求一行，稳定可检索）：`backend_effective ... selection_reason=<reason[:why]>`

`reason` 取值与含义：

| reason | 含义 | 通常属于 |
|---|---|---|
| `no_shared_host_session` | 宿主会话不存在或已消失 | 设备/宿主启动 |
| `attach_gate_closed` | 该根不是存储视图根，或接入开关被显式关掉 | 配置/规划 |
| `policy_registration_failed` | 应用策略没登记进宿主会话（应答预算真的耗尽，或宿主明确拒绝） | 配置热重载/竞态 |
| `no_policy_rules` | 请求本身没有任何策略规则（不需要 FUSE） | 配置 |
| `no_explicit_rules` | 全隔离配置（`enabled` 且非 mapping_mode_only），但五个规则数组全空 | 配置（按设计走 namespace bind） |
| `host_attach_failed` | 登记与闸门都通过，实际接入失败（超时/errno） | 设备/内核 |

`no_explicit_rules` 单独成项的原因：全隔离是**有意义的策略**（整棵视图→应用沙盒），一条
namespace bind 就能等价表达且全程在内核态（零用户态开销），因此闸门按「是否有显式路径规则」
判定时不放行它——这是**更省电**的选择，不是功能缺失。此前它与 `attach_gate_closed` 混用，
后者读起来像「挂载根不允许接入」，实测把排查方向带偏（2026-11-09）。

原因同时写入能力快照的 `reason=` 字段（`/data/adb/modules/storage.redirect.x/.fuse_capability`），
`doctor` 与诊断包会带上，因此用户反馈只需贴一行日志即可定位方向。

### 1.1.1 热重载降级的两个边界（2026-11-09 起）

**应答预算不足不等于登记失败。** 预接入要等宿主对策略登记的应答，预算按「父进程剩余等待
时间减去接入与落账所需的预留」计算。历史实现在剩余不足一整轮接收超时（2 秒）时直接判失败，
而热重载的剩余预算常落在 4–6 秒区间，正好触发该分支：`policy_registration_failed` 让本该由
宿主服务的视图降级成 namespace bind。现在预算不足一轮时按剩余时间收敛单轮超时，只有剩余真的
耗尽才放弃。

**「宿主是否盖住视图根」按现场事实判定，不看本轮接入是否成功。** 判据是「本轮接入成功」或
「当前宿主会话仍在该应用的视图根上服务」（比对视图根最上层超级块 dev）。只看前者会在接入失败
但上一轮宿主层仍在位时按「无覆盖」恢复 `Android/data|media|obb` 的系统视图 bind，造出
「根 FUSE + 私有树系统视图」的混合视图：应用读自己私有树里**属主漂移**（如被写成
`media_rw`）的条目会经系统视图按 DAC 得到 EACCES，而同一路径在宿主会话里本可读到
（Android 14 CI 腿 2026-11-09 实证）。设备测试里的属主漂移场景同样按这一事实判定读写期望，
不再只看 dev 差异。

### 1.2 三个失效窗口

**窗口一：服务退出到 reconcile 发现之间有 3 秒以上的黑洞。**
服务进程异常退出后，挂载记录仍留在应用 namespace 里，应用访问 `/storage/emulated/0`
返回 ENOTCONN。daemon 要等到下一个周期（3 秒）才通过 `backend_mount_targets_responsive`
的 `open()` 探测发现，再走一轮完整重挂。这段时间内应用的所有存储访问都是硬失败。

**窗口二：mount namespace 分裂后没有任何判据能识别。**
状态文件只记录 `app_start_time` 与 `fuse_child=pid:starttime`，**不记录 namespace 身份**。
应用重启或 namespace 被替换后，旧 namespace 的挂载随其销毁，但状态文件里那些
`target=` 记录仍然存在。daemon 无法区分"挂载还在但连接断了"与"挂载已随旧 namespace 消失"，
只能按路径盲试卸载。

**窗口三：卸载失败后继续挂载会叠加，而不是收敛。**
`src/daemon_mount.rs:1416 clear_mount_target_stack` 按**路径**统计挂载层数
（`current_mount_target_count`），对最顶层是"谁的挂载"没有任何判断：
- 卸载失败只 `log::warn!` 后返回 false，调用方 `handle_child_process` 仍然继续挂载
  → 同一路径叠上第二层、第三层；
- 每轮 reconcile 都会再叠一层，`MAX_UNMOUNT_PASSES_PER_TARGET = 32` 的上限只是把
  "无限叠加"变成"最多 32 层"；
- 反过来，如果同路径被本模块的新会话或系统 MediaProvider 的 FUSE 接管，按路径卸载会把
  接管者的挂载摘掉，应用立刻看到 ENOTCONN。

**现状（2026-11 起）**：注入侧的接入改成「替换而非叠加」——先把目标路径上的既有层逐层摘到空
（`detach_all_layers_at_target`，上限 `MAX_VIEW_LAYERS = 8`），摘之前用 `open_tree` 克隆**原栈顶**
作为回滚句柄；`move_mount` 之后复核 `/storage/emulated` 上层数 == 1，不等于 1 就整体回滚
（摘净本会话层 + 放回备份）。没有可用备份时绝不摘层——宁可保留本会话层也不让应用失去存储。
因此上面这条「叠加」窗口在共享宿主注入路径上已收敛为不变量：**视图根只有一层**，由设备场景 43
（初始与 reconcile 后各断言一次）持续盯住。

---

## 2. 目标架构

```
┌──────────────────────────────────────────────────────────────────┐
│ srx_daemon（持久，唯一实例，flock 保护）                            │
│                                                                  │
│  ┌─ FuseHost ────────────────────────────────────────────────┐  │
│  │ 一个共享 FUSE 会话，挂载在私有宿主路径                       │  │
│  │   source = srx_fuse_host[<pid>]                            │  │
│  │   私有 mount namespace（unshare(CLONE_NEWNS)+MS_PRIVATE）   │  │
│  │   策略按调用方 uid 解析（uid → AppConfig）                  │  │
│  └───────────────────────────────────────────────────────────┘  │
│                                                                  │
│  ┌─ Injector ────────────────────────────────────────────────┐  │
│  │ setns(目标 ns) → bind-mount 宿主树到 /storage/emulated/N    │  │
│  │ 同一份 FUSE 会话被 N 个 namespace 共享（共享 superblock）    │  │
│  └───────────────────────────────────────────────────────────┘  │
│                                                                  │
│  ┌─ MountLedger 挂载身份账本（src/mount_identity.rs）────────┐  │
│  │ 记录 mount_id、source、ns(dev:ino)、starttime、代数         │  │
│  └───────────────────────────────────────────────────────────┘  │
│                                                                  │
│  ┌─ Supervisor 服务监督（src/fuse_supervisor.rs）────────────┐  │
│  │ 端点健康探测 → 恢复动作规划 → 摘除失败预算 → poisoned 收敛   │  │
│  └───────────────────────────────────────────────────────────┘  │
└──────────────────────────────────────────────────────────────────┘
```

### 2.1 一个 FUSE 会话，N 个 bind mount

FUSE 挂载的本质是一个 `vfsmount` + 一个 `fuse_conn`。把宿主挂载 **bind mount** 到另一个
mount namespace 后，两边共享同一个 superblock 与同一个 `fuse_conn`，请求全部回到同一个
daemon 进程。因此：

- **应用 namespace 分裂不再影响 FUSE 会话**：会话活在 daemon 自己的 namespace 里，
  应用的 namespace 怎么换都只是重新 bind 一次；
- **卸载一个应用的注入不会影响其它应用**：`umount` 的是 namespace 局部的 bind 挂载，
  不是共享的 FUSE 会话；
- **服务退出是单一事件**：不再有 N 个各自独立的失败窗口，而是一个被监督的会话；
- **应用侧不再需要"等待挂载落定"**：注入退化为一次跨命名空间搬运（克隆 + 附着），原子完成，不存在
  "挂载集合建立了一半"的中间态。当前 `specialize_post::wait_for_module_mount` 的整套
  轮询判据（`MOUNT_SETTLE_POLLS` + 30 轮预算）由此**整体失去存在理由**，应随本阶段删除。
  这不只是简洁性收益：多进程并发启动时，先启动进程挂好的 FUSE 根会让后启动进程在
  **重定向本体尚未建立**时就观察到"稳定的非空挂载集合"，从而提前放行并读到未重定向的
  视图（真机已复现：三个微信进程同秒启动，主进程在 `mounts=7` 时被放行）。

#### 跨命名空间搬运：只能靠 open_tree + move_mount

宿主挂载建好后，`mount_host_fuse` 会在宿主挂载点上开 shared。但**应用接入并不依赖传播**：
宿主子进程已经对整棵树做过 `MS_REC|MS_PRIVATE`，各应用 namespace 看不到宿主的挂载点，
只开 shared 也不会让它们"看见"。

搬运也不能用 `mount(MS_BIND)`：bind 的**源挂载必须属于调用方当前的 mount namespace**
（内核 `do_loopback` 的 `check_mnt`），源换成 `/proc/self/fd/<n>` 也绕不过去——真机实测直接
返回 `EINVAL`。跨命名空间搬运挂载是 `open_tree(OPEN_TREE_CLONE)` + `move_mount` 这对 API 的
用途：前者在**源命名空间**里克隆出一个不附着于任何命名空间的挂载（由 fd 携带），后者在
**目标命名空间**里把它附着到目标路径。克隆与原挂载共享同一个 superblock，因此 FUSE 请求
仍然全部回到同一个宿主会话。

克隆会**继承宿主挂载点的 shared 传播组**（`mountinfo` 里的 `shared:N`）。照原样保留的话，
各应用的这份挂载会结成同一个 peer group：任一应用在其下新建或摘除挂载都会传播到其它应用
与宿主命名空间，既跨应用干扰，又与"卸载一个应用的注入不影响其它应用"的前提冲突。因此
附着后立即把该挂载在本命名空间内改为 `MS_REC|MS_PRIVATE`，与 scoped 层的形态保持一致。

参照实现 `huniangitb/Fuse-Proxy` 的做法是 `ns_make_shared(pid, mount_path)`
（`src/injector/injector.c`），靠传播让子 namespace 得见全局挂载点；本项目**未采用该路径**，
因为它要求挂载点在宿主 namespace 里保持可得，而我们的宿主 namespace 是刻意与外界隔离的。

### 2.2 策略必须按调用方 uid 解析（硬阻塞）

**这是本改造真正的技术门槛。** 当前 `RedirectPolicy` 在会话创建时就绑定到单一
`package_name` / `uid`（`src/fuse_redirect/policy.rs:133 RedirectPolicy::new`），
FUSE 回调里 35 处 `self.policy` 全部读这一个实例，**从不读调用方 uid**。

一个共享挂载要服务所有应用，就必须把策略解析从"会话级常量"改成"每请求按 uid 查表"：

```
FUSE 回调(req)
  └─ policy = registry.for_uid(req.uid())     // fuser::Request::uid() 来自 FUSE 头
       ├─ 命中 → 该应用的 RedirectPolicy
       └─ 未命中 → 直通回退到真实后端（不做任何改写）
```

可行性已确认：`vendor/fuser-android/src/request_param.rs:26` 的 `Request::uid()` 直接返回
FUSE 输入头的 `uid` 字段，即调用方进程的 uid。

改造范围：`FuseRedirectFs.policy` 由 `RedirectPolicy` 改为
`PolicyRegistry`（`uid → Arc<RedirectPolicy>` + 配置代数），每个回调入口取一次
`Arc` 再走原有逻辑。单策略场景下行为与现在完全一致，因此可以先落地注册表、
再切换到共享宿主，分两步验证。

### 2.3 显式保存挂载身份（已落地）

`src/mount_identity.rs` 落盘每个 namespace 的挂载身份：

| 字段 | 来源 | 用途 |
|---|---|---|
| `mount_id` | `/proc/<pid>/mountinfo` 第 1 字段 | 区分同路径上新旧会话的挂载 |
| `source` | `MountOption::FSName` | 归属前缀判定（`srx_fuse_redirect` / `srx_fuse_host`） |
| `ns_dev` / `ns_ino` | `stat("/proc/<pid>/ns/mnt")` | 判定 namespace 是否被替换 |
| `target_start_time` | `/proc/<pid>/stat` 第 22 字段 | 防止 PID 复用后误认 |
| `generation` | 每次成功挂载递增 | 诊断与幂等重挂 |
| `detach_attempts` | 摘除失败累计 | poisoned 收敛依据 |

归属判定 `classify_mount` 输出四种结论：`Owned` / `Detached` / `Superseded` /
`StaleNamespace`。**先证明归属，再动手**——这是消除"按路径盲摘"和"盲目叠加"的前提。

### 2.4 死连接：先摘除，再恢复（已落地）

`src/fuse_supervisor.rs` 把恢复决策从 reconcile 里拆出来：

```
probe_endpoint(pid, target)  →  端点健康：健康 / 断连(dead_connection) / 缺失 / 未探测
        +
classify_mount(...)          →  归属判定：自有 / 已摘除 / 被接管 / 命名空间过期
        ↓
plan_recovery(verdict, health, poisoned)  →  恢复动作：先摘除再注入 / 直接注入 /
                                              跳过接管 / 清理过期 / 拒绝注入
```

关键约束：

- **摘除前校验归属**：`clear_mount_target_stack_verified` 只在最顶层挂载是本模块的、
  且账本记录的 `mount_id` 与实时一致时才摘；被其它组件或本模块新会话接管时**保留并报告**，
  绝不摘掉别人的挂载；
- **摘除未验证通过就不注入**：`handle_child_process` 在 `ClearOutcome::Unverified` 时
  累计 `detach_attempts`，达到 `MAX_DETACH_ATTEMPTS = 3` 后显式拒绝注入并记
  `reason=detach_not_verified`。这是把"无限叠加"改成"有限重试后收敛"的关键；
- **收敛后可观测**：poisoned 状态随账本落盘，reconcile 每轮输出
  `daemon reconcile skip inject pkg=... action=refuse_poisoned`，不会静默。

### 2.5 独立健康检查与服务监督（已落地基础）

- 端点健康统一由 `fuse_supervisor::probe_endpoint` 提供，替换了
  `backend_mount_targets_responsive` 里重复的 `open()` + errno 判断；
- 监督计数 `SupervisorSummary` 按恢复动作分类累计，在有活动时写入 reconcile 日志；
- `srx_daemon doctor` 子命令输出账本 + 实时探测 + 判定结论，回答
  "daemon 认为它挂了什么、那些挂载现在还活着吗"，有不健康挂载时返回非零退出码。

---

## 3. 与 Fuse-Proxy 的差异

| 维度 | Fuse-Proxy | 本项目（目标） |
|---|---|---|
| 进程划分 | `injector`（主控）+ `fuse_daemon`（FUSE 框架） | `srx_daemon` 单进程内分 `FuseHost` / `Injector` / `Supervisor` 角色 |
| 宿主挂载点 | `/mnt/nsp_global` 全局挂载 | 模块目录下私有宿主路径（不进 `/mnt`，避免被其它组件列举） |
| 规则解析 | `br_get_app_cfg(uid)` 每请求查 uid→AppConfig | 同等机制，`PolicyRegistry` 按 `req.uid()` 查表 |
| 应用发现 | zygisk 通知（首次通知后转被动模式，永久停止 `/proc` 扫描） | 保留周期 `/proc` 扫描；zygisk 已有 `specialize_pre` 通道，可后续切被动 |
| 死连接恢复 | 未在文档中展开 | 显式：身份账本 + `plan_recovery` + poisoned 收敛 |
| 模块化 | dlopen `.so` 模块 + 故障围栏 + 熔断 | 本项目策略在进程内编译，不引入模块 ABI |

**不照搬的部分**：Fuse-Proxy 的 zygisk 被动模式要求双 ABI 部署（只装 64 位会让 32 位
zygote 上的应用彻底漏注入），本项目保留周期扫描作为兜底更稳妥；其 dlopen 模块框架
对本项目没有收益，不引入。

---

## 4. 分阶段迁移计划

### 阶段 0（本次已落地）——身份账本 + 监督 + 验证式摘除

不改数据面，先建立"归属判据 + 收敛"：

- `src/mount_identity.rs`：身份账本（新增）
- `src/fuse_supervisor.rs`：端点探测 + 恢复规划 + 监督计数（新增）
- `src/daemon_mount.rs`：
  - `clear_previous_mounts` 改为返回 `ClearOutcome`，走 `clear_mount_target_stack_verified`
  - 摘除未验证 → `record_detach_failure` → poisoned 后拒绝注入
  - 挂载成功后 `record_mount_identity` 登记 `mount_id` + ns 身份
  - `supervise_mount_request` 作为 reconcile 的注入门禁
  - `doctor_report` 诊断入口
- `src/daemon.rs`：reconcile 接入监督门禁与账本清理
- `src/bin/srx_daemon.rs`：新增 `doctor` 子命令

**验证方式**：运行 `cargo check --locked` / `cargo build --release --locked`，按[设备侧测试说明](device-testing.md)
验证重定向读写、死挂载恢复、MediaStore 代写、应用重启、共享宿主和回退路径，
并用 `srx_daemon doctor` 观察账本与判定。

### 阶段 1——策略注册表与按 uid 注册（已落地）

- `FuseRedirectFs.policy` 改为 `PolicyRegistry`，每个回调按 `req.uid()` 取策略。
- `SharedPolicyTable`：宿主会话持有可写的按 uid 策略表句柄，daemon 在挂载前把该应用的策略
  （`fuse_config_from_request(request, None, …)`，虚拟根取整个存储根）经**控制通道**送进会话，
  在会话内用同一份 `RedirectPolicy::new` 构造并登记（`fuse host policy registered uid=…
  table=N`）。控制通道是 `socketpair`，不是命名套接字，外部无法注入策略。
- **未登记 uid 一律拒绝**：宿主会话的回退策略是"一律拒绝"（`deny_all`），不是直通。宿主会话
  服务的是完整存储视图，若让未登记调用方回退到直通策略，它会直接读写真实存储（沙盒失效），
  而这种越权落点**无法靠事后清理恢复**，只能在决策前挡住。scoped 会话不受影响：回退仍是会话
  策略，与改造前一致。
- 拒绝在 `backend_for_relative` 的最前面生效，所有调用点（lookup/getattr/create/write/readdir…）
  都把 `None` 当失败处理，因此未登记调用方既读不到内容也写不进任何位置（表现为 `ENOENT`）。
- 真机 A/B 取证（Android 16）：进入宿主 namespace 后，已登记 uid `10284` 能列出真实存储根；
  未登记 `uid 0` 读/写均为 `ENOENT`，真实存储未产生任何文件。
- `session()`（会话绑定策略）只用于日志与 `statfs`，不参与路径决策，因此不构成内容泄漏面。

### 阶段 2——共享宿主会话 + namespace 注入（会话建立、应用接入与多应用共享均已真机验证，默认开启）

- daemon 启动时建立 `FuseHost` 共享宿主会话，挂载源为 `srx_fuse_host[<pid>]`；子进程进入私有
  namespace，挂载点为模块私有目录，并在挂载点上开 shared。**该会话已在 Android 16 真机验证
  可以真实建立**（`fuse host session mount registered` + `srx_fuse_host` 进程常驻）。
- 直通会话必须显式标记为 `is_passthrough_host`：它的 `redirect_target` 就是存储根本身，而按子
  路径推导重定向根的函数对"根本身"返回 `None`，否则策略构造会直接失败（真机表现为宿主子进程
  在 `policy` 阶段退出，且旧代码在该分支没有任何日志）。
- **应用接入的实现已落地并真机 A/B 验证**（`fuse_host::attach_app_to_host`）。daemon 与
  companion 两条挂载路径共用同一份实现——这条链路上"挂载落在哪个命名空间、怎么搬过去"是
  唯一的要害，两处各写一份最容易只改对一处，而症状（应用读到真实存储）不会报错。做法：
  在宿主 namespace 内 `open_tree(OPEN_TREE_CLONE)` 克隆游离挂载 → 切回**应用自己的
  namespace** → `move_mount` 附着 → 立刻 `MS_REC|MS_PRIVATE` 切断传播 → 复核应用视图里该
  目标最上层的挂载源等于本次会话的挂载源。子进程附着成功即退出：挂载归 mount namespace
  所有，常驻只会白占一个进程并拖住应用 namespace 的引用计数。
  （`mount(MS_BIND)` 做不到跨命名空间搬运，真机直接 `EINVAL`；克隆继承的 shared 传播组
  必须显式切断，理由见 §2.1。）
- **登记进宿主会话的策略必须丢弃 `real_root_override`**：那是给应用命名空间内的 scoped
  会话用的锚点别名（真实存储根先绑到 `tmp/real_storage/<user>`，绑定只存在于应用
  namespace），宿主子进程在自己的私有命名空间里看到的是一个**空目录**。照搬覆盖会让策略
  把真实根读成空——真机表现为仅映射模式的应用整个丢失公共存储视图，视图根只剩被沙盒化的
  那几条路径。宿主侧改为使用**宿主命名空间自建的私有锚点**（`real_media_anchor/<user>`，
  由宿主子进程在应用接入之前建立并校验为私有的 f2fs 直连根），而不是直接使用
  `/data/media/<user>`：应用接入的 `move_mount` 会让 AOSP 存储 bind 链把同一挂载传播回宿主
  命名空间的 `/data/media/<user>`，把后端直连根覆盖成自家 FUSE 副本，任何 backend 路径解析
  都会命中自家连接的 dentry 重验证而死锁。
- **挂载台账把宿主会话与 scoped 子进程分开记**：接入产生的挂载写 `fuse_host=<pid>:<start>`
  而不是 `fuse_child=`，回滚与清理只卸载、不终止任何进程——宿主会话跨应用共享，按它的 pid
  发信号等于把所有接入应用一起打成死挂载。会话死亡时 `has_dead_fuse_child` 据此把该应用的
  挂载状态判为失效并触发重挂；已被重建会话留下的层也不再按"可保留"处理（否则保留的是一条
  已经断开的 FUSE 连接）。
- **策略登记改为同步应答**：宿主子进程登记后回 `(uid, 表大小)`，调用方按 uid 匹配等待应答
  （同一条控制通道被所有挂载 worker 共用，所以应答必须带 uid）；登记未确认时不接入，
  避免"策略还没进会话就接入"导致整片 `ENOENT`。
- **接入只允许落在存储视图根**：宿主会话按 uid 注册策略，虚拟根只能是整个存储视图根。落在更深的
  scoped 子根时，内核会把该子树下的请求按整根解析，命中的是与本应用规则无关的真实路径——读错
  内容却不报错。因此闸门只在 `mount_root` 就是该 uid 的存储视图根时放行。
- **接入默认开启**：共享宿主会话是目标形态，未设置环境变量即接入；`SRT_FUSE_HOST_ATTACH`
  只作为 **kill switch**（显式写成 `0`/`false`/`no`/`off` 时整体关闭接入，应用降级 namespace bind），便于在设备上
  快速回退。注意该变量只对 daemon 及其 fork 的 worker 可见：`companion_mount` 跑在应用进程内，
  读不到 daemon 的环境变量，companion 侧的接入判定不依赖这个开关，而是依赖 daemon 发布的
  宿主会话快照（见下）。关闭时行为与改造前完全一致，日志里可以看到 `reason=attach_gate_closed`。
  设备上的 daemon 由 `service.sh` 直接拉起、没有注入环境变量的位置，因此同语义还提供落盘开关
  `.disable_fuse_host`（存在即关闭）。
- **kill switch 必须覆盖宿主的全部使用路径**：宿主会话建立（`ensure_global`）与外部 abort
  兜底监控都以接入闸门为前提。闸门若只挡应用接入，宿主仍会建立、仍会被换代，而每次换代都会
  给已附着的命名空间留下死挂载层——现场用这个开关做「宿主是不是故障来源」的 A/B 归因时，
  看到的现象与开启时没有差别，等于没有开关。
- **companion 跨进程发现与 daemon 预登记**：companion 进程与 daemon 不共享内存，宿主会话只能
  通过 daemon 发布的快照文件（`tmp/fuse_host.snapshot`）发现，内容为 boot_id、宿主 pid/start、
  挂载点、挂载源与已登记 uid 集合；快照按 boot_id 与宿主进程实例校验，失效即视为不可接入。
  策略登记由 daemon 在 reconcile 中**预登记**（执行挂载计划前对 Auto 应用统一登记），companion
  有界等待"本 uid 已登记"后再接入——等待发生在挂载应答返回之前，应用进程尚未恢复运行，一次
  挂载到位，没有「先挂上再迁移」的中间穿透窗口；等待超时或失败冷却期内不接入，直接降级 namespace bind。
  真机验证（Android 16）：QQ、微信、钉钉、Nnngram 常规启动路径首次挂载即全部接入同一宿主会话，
  无需人为干预；未配置的 MT 管理器与 Via 无任何模块挂载。
- **Auto 模式默认收敛到存储视图根**：宿主会话按 uid 持有同一份规则，一个整根会话即可表达相同
  语义。daemon 侧规划在宿主健康时把按目录规划根收敛成该 uid 的存储视图根，常规挂载直接
  命中接入闸门；companion 侧规划同样收敛（依赖快照等待）。namespace fallback（空规划）、
  非 Auto 模式、规划本就是整根这三条边界不收敛。
- **真机 A/B 结论**（Android 16，同一应用同一配置）：scoped 会话与宿主会话下，应用视图根
  内容逐项一致（真实公共目录 + 被沙盒化的路径），应用在视图里的写入落在自己的沙盒、公共
  存储无残留；`kill` 掉宿主子进程后状态判活生效，应用自动重挂到新会话。
- 宿主会话失效后由 daemon 在 reconcile 中重建，期间应用按 namespace bind 正常使用存储；
  `srx_fuse_redirect` 前缀常量不能删除——它还负责识别旧版本遗留的 scoped 层。
- **僵尸态必须排除**：会话线程结束时子进程自行退出（FUSE 连接被 `FUSE_DESTROY` 结束），父进程
  若不回收，`/proc/<pid>` 仍然存在，只按 pid 判活会把它当成存活会话，自愈永远不会重建。因此
  存活判定同时检查 `/proc/<pid>/stat` 的状态字符并在判定死亡时回收；真机 `kill -9` 宿主子进程
  后 1 秒内完成重建（`fuse host session exited on its own` → `fuse host recovered`）。

### 宿主会话可观测性（已落地）

宿主子进程的失败原因此前完全不可见：它在私有日志通道可用之前就退出，而 `service.sh` 把 daemon
的 stderr 丢到 `/dev/null`，panic 信息也不会留下。现在有三层取证：

- 阶段文件 `tmp/fuse_host.stage`：子进程只用一个栈缓冲加系统调用逐步追加，父进程在失败时把它
  转写到 `running.log`（`fuse host stage trace ...`）；
- ready 通道传**阶段码**而不是布尔值：`dir` / `policy` / `mount` / `stability` / `shared`；
- 父进程回收子进程并记录退出原因（`exit=` / `signal=`），同时区分"对端已关闭"和"等待超时"。
- 真机排查时注意 `pidof srx_fuse_host` 不可用（该子进程没有独立 cmdline），应按
  `/proc/*/comm` 匹配；进入其 namespace 用 `busybox nsenter -t <pid> -m`（toybox nsenter 会去
  读不存在的 `ns/user` 而失败）。

### CI 可观测性（已落地）

CI 测试流为共享宿主增加**轻量时间点快照**：每个 Android job 在场景前后各采集一次
（`test-flow-shared-fuse-before.txt` / `test-flow-shared-fuse-after.txt`），内容为宿主会话
快照、FUSE capability、宿主进程、宿主与应用的 FUSE 挂载、mount state 关键字段，以及
`policy registered` / `attach ok|skipped` / `backend_effective` / `ENOTCONN` / `EIO` /
`ENOENT` / `panic` 等关键日志行。要点：

- 采集只读、限制输出行数，不执行 dumpsys、递归扫描或重启，不影响场景退出码；
- after 快照由 EXIT trap 兜底，超时或早期失败也保留现场；
- CI 与 Release 以独立 artifact 上传（不受 Android 17 的重型诊断排除条件影响）；
- 失败排查时用 before/after 对照可直接分层：宿主没建立 / 建立但 uid 未登记 / 登记但接入失败 /
  仍走 scoped / 无配置应用被误接管。

### 阶段 3——监督收敛（基础能力已落地，后续增强）

- 身份账本、端点探测、验证式摘除、poisoned 收敛和 `srx_daemon doctor` 已落地。
- 共享宿主死亡后的全量注入重建、按 namespace 独立预算和指数退避仍属于后续增强方向。
- 守护链已落地并真机验证：`service.sh` 只在开机时拉起一次 daemon，进程级看护由 daemon 自行
  孵化的 pidfd 看门狗负责（等待退出事件后按退避重建，替代此前的固定间隔 `pidof` 轮询）；
  软重启把 daemon 与看门狗一起带走时，由 companion 在收到挂载请求后串行兜底拉起（独立
  respawn 锁，尊重 runtime-disabled，并清理遗留 FUSE 子进程）。

### 阶段 4——发现通道优化（可选，未启用）

- 可参考 Fuse-Proxy 的 zygisk 通知转被动模式，降低 `/proc` 扫描开销。
- 在双 ABI 部署完整性和兼容性得到验证前，继续保留周期扫描兜底。

### attr 缓存与写回缓存：归零与禁用（Issue #26/#28）

`ATTR_TTL` 为 `Duration::ZERO`，且会话不再申请 `FUSE_WRITEBACK_CACHE`；open/create 应答也不再携带
`FOPEN_KEEP_CACHE`。原因仍是双视图并发写：应用经 FUSE 视图创建文件后，MediaProvider/相机线程可经
后端 fd 直接写大同一文件；attr 缓存或页缓存在 TTL 内会把视图读方冻结在打开瞬间的 `i_size` 上
（Issue #26：旧构建实测视图 stat 冻结为 0，写入被截断成残图）。代价是每次 stat 都穿透到 daemon，且
小块写改为同步往返，大块吞吐由 passthrough 直通承担。直通 backing 注册键保持 `(dev, ino)` 粒度：
内核 FUSE passthrough 要求同一 inode 的所有 open 回复复用同一 `backing_id`，按读写意图分桶再注册
第二个 backing 会让 open 返回 EIO；内核会为每个 open 按该 fd 的 `f_flags` 建立独立 `backing_file`，
因此读写句柄共享注册项不会共用文件位置或权限。

关闭 writeback 后，FUSE READ 的短应答会被内核当成 EOF 并更新 inode 的 `i_size`。Issue #28 的
真机崩溃链路是：高 readahead 设备发出大于 256 KiB 的 mmap READ，daemon 按固定读缓冲返回短
应答，内核缩小 `i_size`，随后同一映射的尾页访问触发 SIGBUS。会话现在在 INIT 中把
`max_readahead` 收敛到 `MAX_READ_SIZE`，read 回调按内核请求长度读满，只在 backend 真正 EOF
时返回短数据。

回归：设备场景 46（见 [设备与测试流](device-testing.md)）复测双视图尺寸、读取字节数以及大
mmap 读回不缩 `i_size`；源码守卫 `.github/tests/test_fuse_cache_consistency.py` 锁定 writeback
能力位、`ATTR_TTL`、`FOPEN_KEEP_CACHE`、`max_readahead` 收敛、read 不截短与 backing 按 inode
复用不被回退。

### entry 缓存有效期（`ENTRY_TTL`）：实测数据与保持 0 的理由

`ENTRY_TTL` 现为 `Duration::ZERO`（`src/fuse_redirect/mod.rs`），与 AOSP MediaProvider 的
FuseDaemon 一致：**每次路径解析都向本会话重新确认**。零点值下每个中间路径组件也要重新确认，所以
一次 `stat()` 在视图里是 3~4 次 LOOKUP 往返。

这不是"感觉"，真机量过（A16；用 `nsenter -t <应用pid> -m` 在同一命名空间里跑
`ls -l`/`ls -ld`，统计 `running.log` 里的 `LOOKUP name`）：

| 探针 | `ENTRY_TTL=ZERO` | `ENTRY_TTL=1s` | 差异 |
|---|---|---|---|
| 同一路径重复 stat ×200 | 800 次 LOOKUP | 24 次 LOOKUP | **33×** |
| 目录 `ls -l` ×10（271 条目） | 2780 次 | 2713 次 | −2.4% |
| 视图之外删除后，应用侧还能看到多久 | 0（下一次 stat 即消失） | **915 ms** | 陈旧窗口 |
| 视图之外新建后，应用侧多久可见 | 立即 | 立即 | 无差异（负查询不缓存） |

**结论：保持 0。** 理由不是"没测过"，而是三个权衡：

1. **一致性责任在 MediaProvider。** 我们的视图叠在系统 MP 之上，而 MP 会绕过我们直接写
   `/data/media`（MediaStore 增删、其他应用的代写）。entry 缓存一旦打开，"谁负责失效"就变得
   含混——AOSP 靠 MP 自己的失效通告闭环，我们没有这条通道。
2. **收益形态很窄。** 33× 只出现在"反复 stat 同一路径"的形态（下载器量尺寸、轮询探活）；目录
   扫描类（相册、文件管理器）只有 2.4%，因为每个名字每次只查一次，缓存命不中。
3. **陈旧窗口恰好落在删除/改名上**（≤TTL），而集成测试正是靠"下一次 lookup 即失效"
   （夹具 `invalidate_visible_view`）来收口"后端被直改、视图未变"的窗口。打开后这条契约失效，
   会把真实缺陷掩盖成跨场景 flake。

要开的话必须满足两个前提，缺一不可：① 有一条**真正的**失效通道（媒体侧变更 → 对本会话
`Notifier::inval_entry`/`delete`），而不是靠 TTL 猜；② 回归覆盖 2/3/5/14 + 29（热更新）+
32/33（MediaProvider 重启与热重载）。此时把常量改成 `Duration::from_secs(1)` 即可，代码路径
无需其他改动（`reply.entry(&ENTRY_TTL, ...)` 已在四处统一引用）。

---

## 5. 风险与对策

| 风险 | 影响 | 对策 |
|---|---|---|
| 共享会话退出影响面从单应用扩到全部应用 | 高 | 接入默认开启（`SRT_FUSE_HOST_ATTACH` 仅作 kill switch，等价落盘开关 `.disable_fuse_host`）；宿主会话由 `srx_fuse_host` 自愈重建，会话死亡让状态判为失效并重挂；任一接入失败立即降级为 namespace bind |
| 宿主把 MediaProvider 的 FUSE 变成长期依赖 | 高 | 固定化的克隆会停在旧连接上（宿主命名空间建会话时已 `MS_REC\|MS_PRIVATE`，收不到 MP 重启后的新挂载），而旧连接是「挂载记录还在、无人应答」形态——经它的 syscall 会无限期挂在 FUSE 队列里，把宿主 worker 一个个赔进去。现在宿主对 MP 视图只有**一次性**用途：`-shm` 毒化自愈时由一个一次性子进程 `setns` 进 init 命名空间 → `unshare` 私有副本 → 克隆**当前一代** MP 视图 → 删除 → 随进程退出消失（`fuse_redirect::media_view`），没有任何跨调用的挂载状态，因此不存在陈旧；调用方用 `pidfd`+`poll` 有界裁决，超时 SIGKILL，最长阻塞的是子进程而不是宿主 worker |
| uid 感知改造触碰 35 处策略读取点 | 高 | 阶段 1 单独提交，行为不变，用场景全绿验证 |
| 按 uid 直通回退可能漏改写 | 高 | 宿主会话未命中 uid 一律**拒绝**（`deny_all` → `ENOENT`），绝不回退直通；落点越权无法靠事后清理恢复，必须在决策前挡住 |
| 已登记应用对无规则路径 Real 直写绕过 MP 权限层 | 高 | 应用会话的写操作按原生 scoped storage 语义门控：仅自有私有目录、自身映射、配置放行目录与公共媒体集合（Download/DCIM 等 12 个根一级目录）可直写真实后端，其余拒绝并留痕（`fuse host write leak blocked`）；系统回退与系统代写会话豁免（2026-10-27 真机实证：支付宝/微信借宿主视图在存储根创建 `alipay/`、`tencent/`） |
| 宿主 pid 被当成 scoped 子进程记账 | 高 | 状态文件按 `host_session` 分流：宿主挂载写 `fuse_host=` 只判活、不终止；回滚对宿主挂载只卸载。守卫测试锁定"不得写进 `fuse_child=`" |
| 策略未进宿主会话就接入 | 高 | 登记改为同步应答（`(uid, 表大小)`），未确认即不接入（降级 namespace bind） |
| 已重建会话留下的层被当成有效层保留 | 中 | 保留判据拒绝 `is_stale_host_source` 的层，按摘除重建处理；否则保留的是一条已断开的 FUSE 连接（`ENOTCONN`） |
| 接入落在子根导致按整根解析 | 中 | 闸门只在 `mount_root` 就是该 uid 的存储视图根时放行；其余情况不接入（降级 namespace bind） |
| 跨命名空间搬运挂载写成了 `mount(MS_BIND)` | 高 | bind 的源挂载必须属于调用方当前命名空间，跨命名空间时内核直接 `EINVAL`；接入改用 `open_tree(OPEN_TREE_CLONE)` + `move_mount`，并有守卫测试钉住顺序（见 §2.1） |
| 附着进来的克隆继承了宿主挂载点的 shared 传播组 | 高 | 各应用的挂载会结成同一 peer group，互相传播挂载/卸载；附着后立即在本命名空间内改为 `MS_REC\|MS_PRIVATE` |
| 宿主会话策略照搬应用命名空间的锚点覆盖 | 高 | 锚点绑定只存在于应用命名空间，宿主子进程看到空目录 → 仅映射模式应用丢失公共存储视图；登记时传 `real_root_override=None`，由宿主子进程使用自建私有锚点 `real_media_anchor/<user>` 作为后端根 |
| 宿主接入的挂载经 shared 传播组回写 `/data/media/<user>` | 高 | 传播副本会覆盖宿主后端直连根，backend 路径解析命中自家连接的 dentry 重验证而死锁；锚点在应用接入前建立，宿主侧解析统一经锚点与 `media_real_form_of` 回转 |
| 启用开关写在 daemon 的环境变量里 | 中 | 该变量现仅作 daemon 侧 kill switch；companion 接入不依赖它，而依赖 daemon 发布的宿主会话快照（`tmp/fuse_host.snapshot`，含已登记 uid），跨进程一致性由快照与预登记保证 |
| SELinux 对宿主挂载路径的标签限制 | 中 | 宿主路径放在模块目录下，沿用现有 `fs::create_directory` 的属主/模式处理 |
| poisoned 后应用失去重定向（回退到真实存储） | 中 | 这是刻意选择的"可用性优先、拒绝叠加"策略；`doctor` 与日志显式暴露，等待摘除成功或重启 |

---

## 6. 与现有约束的兼容性

- **普通应用不安装 native/inline/PLT hook**：本改造全部走 companion mount / mount
  namespace / FUSE 路径，未新增任何进程内 hook；
- **测试流识别两类 FUSE 挂载源**：`srx_fuse_host` 是当前唯一的 FUSE 数据面；`srx_fuse_redirect` 只用于识别旧版本遗留层。场景断言不能只匹配其中一种。
- **能力熔断快照**：共享宿主改造本身未改快照语义；后续 `schema=3` 已引入按应用分桶（设备级 `unavailable` 需 ≥2 个不同应用失败）与 `retry_at_ms` 退避自愈，当前语义见 [存储后端架构](storage-backend.md)。
- **后端选择仍由 `auto` 统一控制**：文档、测试和诊断不应把 FUSE 或 namespace 单独描述成所有设备的固定后端。
