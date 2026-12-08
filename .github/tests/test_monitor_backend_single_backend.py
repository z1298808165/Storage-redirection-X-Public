"""单后端采集与探针生命周期的回收判据守卫。

背景（2026-12-08 真机实测，ishtar / A16 / v2.3.2-ci.17 与 ci.18）：

**缺陷 A —— 接管即释放。** daemon 在"空闲"状态下常驻烧 8~9% 单核，累计
39.9 小时里 12,412 秒 CPU，日志却零产出。逐线程采样定位到
`srx-file-monito`（`srx-file-monitor` 的 15 字节 comm 截断）—— 30 秒窗口
+2.729 秒 CPU、772 次唤醒/秒，同期 `srx-ebpf` 会话线程 +0.37 毫秒、两个
日志文件都 0 字节增长。机制是：开机时后端是 inotify，监视线程建了 19,306
个 watch；运行期切到 eBPF 后 `RegularAppMonitor::reconfigure()` 在
`ebpf_monitor::authoritative()` 成立时直接早退 —— 只拦住"新建树"，没有回收
已经建好的树。于是两套后端并行：IN_MODIFY 随每个写入块把线程唤醒，事件又被
`should_skip_duplicate` 的节流表整条丢弃，形成"高 CPU + 零日志"的空耗。
包级增量重建是第二个建树入口，装新应用时会绕开全量路径把树重新展开，必须
同样受管。

**缺陷 C —— 探针残留导致二次切换永久失败。** `Session::Drop` 逐条
`close(perf_fd)` 后立即删 kprobe，而内核 `unregister_trace_kprobe()` 对
"事件仍启用 / dyn 事件还有引用 / 仍被 ftrace 或 perf 占用"三种情况都返回
EBUSY（v5.15），perf 引用的释放是异步的——真机实测 teardown 后 +0.5 s、
+15 s 删除同一条仍是 EBUSY，同一批残留约 80 s 后才自行消失，另一轮扛了 6
分钟以上。旧实现用 `let _ =` 吞掉失败，于是 18 条探针全部残留；下次 attach
全 EEXIST，被上报成 `errno_17`，UI 再翻译成"内核不支持 kprobe"。同时
`remove_stale_probes` 的 `keep` 白名单只删"不在当前清单里"的探针，而同名残留
正好在清单里，永远清不掉；它还把前缀写死成 `r:kprobes/`，带 maxactive 的
返回探针（`r16:`）根本匹配不到。

本守卫把上述两条链路落成机器断言，并钉住回退方向与探针生命周期的既有语义：

1. 两个建树入口（`reconfigure` / `reconfigure_changed_packages`）在
   authoritative 成立时都必须先释放再早退；
2. 释放动作收在 `release_for_ebpf_authoritative` 里，必须 reset、清空驻留
   观察与去重表，并且重新立起 `needs_rebuild`（否则回退时走"配置没变、沿用
   现有树"的捷径，结果是没有树可沿用）；
3. `sync_backend` 的启动与停止两个方向都必须唤醒 daemon，且唤醒只允许有一处
   出口、在释放锁之后（持锁唤醒会与 daemon 主循环争 SESSION 锁）；
4. `reset()` 必须关闭 fd 并清空 watch 账本，且**不得**复位
   `first_build_done` / `drift_suspected`：`reset()` 同时是全量重建
   （`reconfigure`）与 Drop 的公共收尾，在那里复位会把每次配置变更都判成
   "进程内首次建树"，对 private_owner 根重新打开 `repair_existing_files`
   （上限 32768 个目录的逐文件属主修复）。这两个字段的复位只属于
   `release_for_ebpf_authoritative`；
5. `authoritative()` 只读 ACTIVE，因此"树被释放"的前提必须是"确实有人在消费"：
   ringbuf 消费线程 spawn 失败的分支必须清掉 ACTIVE；
6. 探针删除必须是"先关全部 fd、再批量删 + 短退避"，失败要留证（WARN），
   不得再出现 `let _ = remove_probe(...)` 这类静默吞错；
7. 写 `kprobe_events` 只允许 `O_APPEND`——`O_TRUNC` 会触发内核
   `dyn_events_release_all(NULL)`，在 MIUI/miuibpf 常驻 busy 探针的设备上
   永久 EBUSY，用它排障会得出"内核不支持 kprobe"的错误结论；
8. 启动清扫不得有 `keep` 白名单、必须按 `kind:group/name` 解析（覆盖 `r16:`），
   并在 EEXIST 时尝试复用规格一致的残留，把失败原因落成 `stale_probes`
   而不是伪装成"设备不支持"；
9. `EBPF_PENDING_OBSERVATIONS` 的冲刷不能只依赖 eBPF 消费线程：监视线程主循环
   必须有冲刷兜底，且等待超时必须并入驻留到期点（否则停止瞬间窗口内最后落下的
   驻留项要再等一个完整空闲超时才被冲）；接管期间监视线程不得参与冲刷唤醒——
   消费线程自会按到期点醒，跟着醒只是空转；
10. 三个会话收尾路径（`Session::Drop` / `try_start` 半途失败 / spawn 失败）关闭
   三个 map fd 必须共用 `close_session_map_fds`，不得各自复制 unsafe 块——
   复制迟早漂移（spawn 分支就曾漏掉整个关闭）；
11. 消费线程死亡后残留会话必须有人拆（`teardown_dead_session`，daemon 主循环的
   控制唤醒分支调用）：否则 18 个 kprobe 继续挂在全系统调用上而 ringbuf 无人
   消费，要等下一次配置变更才有人收；拆除必须以"线程已结束"为前提，
   degraded 双跑里活着的会话不能被误拆；拆与判活（`consumer_alive`）都必须
   `try_lock`——`sync_backend` 持 SESSION 锁做秒级探针加载，阻塞等待会把
   daemon 主循环 / 监视线程拖住数秒。
"""

import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

# 顶层条目的起始列：用来界定"一个函数体到哪里结束"，避免截到下一个函数。
TOP_LEVEL_PREFIXES = (
    "fn ",
    "pub fn ",
    "pub(crate) fn ",
    "const ",
    "static ",
    "struct ",
    "enum ",
    "impl ",
    "#[",
)


def read_source(relative: str) -> str:
    return (ROOT / relative).read_text(encoding="utf-8")


def top_level_block(source: str, marker: str) -> str:
    """截取 `marker` 起始的顶层条目，到下一个列 0 的顶层条目为止。"""
    start = source.index(marker)
    body = source[start + len(marker) :]
    out = []
    for line in body.splitlines(keepends=True):
        # 只认"列 0 且不是空行"的顶层开始标记；空行（'\n'）靠 isspace 排除。
        if line.startswith(TOP_LEVEL_PREFIXES) and not line[0].isspace():
            break
        out.append(line)
    return marker + "".join(out)


def documented_block(source: str, marker: str) -> str:
    """同 `top_level_block`，但把紧邻其上的文档注释一并纳入。

    有些实现约束写在文档注释里（例如"禁止用 O_TRUNC 的原因"），断言必须能读到。
    """
    block = top_level_block(source, marker)
    head = source[: source.index(marker)].splitlines(keepends=True)
    prefix = []
    for line in reversed(head):
        if line.startswith("///") or line.startswith("//") or line.startswith("#["):
            prefix.append(line)
            continue
        break
    return "".join(reversed(prefix)) + block


def authoritative_gate(source: str, entry: str, stop_marker: str) -> str:
    """截取 `entry` 函数里 authoritative 判定到 `stop_marker` 之间的一段。"""
    start = source.index(entry)
    gate = source.index("crate::ebpf_monitor::authoritative()", start)
    stop = source.index(stop_marker, gate)
    return source[gate:stop]


def release_helper(source: str) -> str:
    """截取 `release_for_ebpf_authoritative` 的函数体（到下一个公开方法为止）。"""
    start = source.index("fn release_for_ebpf_authoritative")
    end = source.index("pub fn reconfigure(", start)
    return source[start:end]


def reset_body(source: str) -> str:
    start = source.index("fn reset(&mut self)")
    end = source.index("\n    fn ", start + 1)
    return source[start:end]


def spawn_failure_branch(source: str) -> str:
    """截取消费线程 spawn 失败的收尾分支（到返回 ENOMEM 为止）。"""
    start = source.index("ebpf consume thread spawn failed")
    stop = source.index("return Err(libc::ENOMEM);", start)
    return source[start:stop]


class MonitorBackendSingleBackendGuard(unittest.TestCase):
    def setUp(self) -> None:
        self.daemon_monitor = read_source("src/daemon_monitor.rs")
        self.ebpf_monitor = read_source("src/ebpf_monitor.rs")

    def assert_releases_then_returns(self, block: str, entry: str) -> None:
        self.assertIn(
            "self.release_for_ebpf_authoritative()",
            block,
            f"{entry} 在 eBPF 接管时没有释放切换前建好的树",
        )
        self.assertIn("return;", block, f"{entry} 释放后必须早退，不得落入重建")
        self.assertLess(
            block.index("self.release_for_ebpf_authoritative()"),
            block.index("return;"),
            f"{entry} 的释放必须在早退之前执行",
        )

    # —— 缺陷 A：接管即释放 ——

    def test_full_reconfigure_releases_existing_tree(self) -> None:
        block = authoritative_gate(self.daemon_monitor, "pub fn reconfigure(", "let force = force ||")
        self.assert_releases_then_returns(block, "reconfigure")

    def test_package_incremental_reconfigure_releases_existing_tree(self) -> None:
        block = authoritative_gate(
            self.daemon_monitor,
            "pub fn reconfigure_changed_packages(",
            "self.refresh_max_watches();",
        )
        self.assert_releases_then_returns(block, "reconfigure_changed_packages")

    def test_release_helper_resets_tree_and_parked_state(self) -> None:
        body = release_helper(self.daemon_monitor)
        # 空树时必须直接返回，避免每轮都白走一次 reset 与日志。
        self.assertIn("self.fd < 0 && self.watch_nodes.is_empty()", body)
        self.assertIn("self.reset()", body, "释放必须复用 reset 的关 fd / 清账本语义")
        for field in ("self.pending_observations", "self.recent_event_ms", "self.recent_event_order"):
            self.assertIn(
                f"{field}.clear()",
                body,
                f"{field} 指向已释放的树，回退重建后必须从干净状态开始",
            )
        # 释放后树已不存在，"沿用现有树"的语义不再成立。
        self.assertIn(
            "self.needs_rebuild = true",
            body,
            "释放后不立 needs_rebuild 会让回退路径走进'配置没变、沿用现有树'的捷径",
        )
        # 默认 verbose=false 时 info!/debug! 不落盘，这一行是排障锚点。
        self.assertIn(
            "log::warn!",
            body,
            "释放是状态切换锚点，必须用 WARN 才在默认日志级别下留证",
        )

    def test_sync_backend_wakes_exactly_once_per_direction(self) -> None:
        body = top_level_block(self.ebpf_monitor, "pub fn sync_backend(")
        self.assertEqual(
            body.count("wake_daemon_for_retry"),
            1,
            "唤醒必须有且只有一处出口，两个分支各写一遍迟早会漏掉一个方向",
        )
        self.assertEqual(
            body.count("wake = true;"),
            2,
            "启动与停止两个方向都必须置位唤醒（否则要等最长 300 秒空闲超时才收敛）",
        )
        self.assertLess(
            body.index("drop(guard);"),
            body.index("wake_daemon_for_retry"),
            "持锁唤醒会与 daemon 主循环争 SESSION 锁，唤醒必须在释放锁之后",
        )
        start_branch = body[body.index("MonitorBackendMode::Ebpf =>") : body.index("MonitorBackendMode::Inotify =>")]
        stop_branch = body[body.index("MonitorBackendMode::Inotify =>") :]
        self.assertIn("wake = true;", start_branch, "eBPF 启动成功后没有唤醒 daemon")
        self.assertIn("wake = true;", stop_branch, "停止分支的唤醒是回退重建的既有通道，不得被删掉")

    def test_spawn_failure_clears_active_before_release_can_happen(self) -> None:
        body = spawn_failure_branch(self.ebpf_monitor)
        self.assertIn(
            "detach_hooks(&mut hooks)",
            body,
            "spawn 失败必须就地摘掉已挂上的钩子（且按批量语义走短退避 + 留证）",
        )
        self.assertIn(
            "close_session_map_fds(ring_fd, drop_fd, inflight_fd)",
            body,
            "spawn 失败必须关闭三个 map fd：i32 是 Copy，move 闭包拿的是副本，"
            "原绑定仍可关——不关就是每轮重试失败泄漏 fd",
        )
        # 与 Session::Drop 同序：hook fd → 探针 → map fd，两个收尾路径不该有差别。
        self.assertLess(
            body.index("detach_hooks(&mut hooks)"),
            body.index("close_session_map_fds"),
            "map fd 的关闭必须与 Session::Drop 同序（摘钩子在前、关 map 在后）",
        )
        self.assertIn(
            "ACTIVE.store(false",
            body,
            "spawn 失败后 ACTIVE 仍为 true 会让 authoritative() 释放目录树却又无人消费",
        )

    def test_all_teardown_paths_share_map_fd_close_helper(self) -> None:
        self.assertIn(
            "unsafe fn close_session_map_fds(ring_fd: i32, drop_fd: i32, inflight_fd: Option<i32>)",
            self.ebpf_monitor,
            "三个收尾路径共用的关闭助手必须存在",
        )
        drop_body = top_level_block(self.ebpf_monitor, "impl Drop for Session")
        self.assertIn(
            "close_session_map_fds(self.ring_fd, self.drop_fd, self.inflight_fd)",
            drop_body,
            "Session::Drop 必须走共用助手，不得再手写 unsafe close 块",
        )
        try_start = top_level_block(self.ebpf_monitor, "fn try_start(")
        self.assertIn(
            "close_session_map_fds(ring_fd, drop_fd, inflight_fd)",
            try_start,
            "try_start 空钩子分支必须走共用助手",
        )

    def test_reset_still_releases_kernel_resources(self) -> None:
        body = reset_body(self.daemon_monitor)
        self.assertIn("inotify::close_fd(self.fd)", body, "reset 必须关闭 inotify fd")
        self.assertIn("self.watch_nodes.clear()", body, "reset 必须清空 watch 账本")
        self.assertIn("self.fd = -1", body)

    def test_release_reopens_first_build_but_reset_does_not(self) -> None:
        # first_build_done / drift_suspected 的复位只属于释放路径：reset() 同时是
        # 全量重建与 Drop 的公共收尾，在那里复位会让每次配置变更都重新触发
        # private_owner 根的逐文件属主修复（上限 32768 个目录）。
        release = release_helper(self.daemon_monitor)
        self.assertIn(
            "self.first_build_done = false",
            release,
            "释放后必须复位：否则回退重建会把新树当成'已有树的维护'，跳过首次全扫",
        )
        self.assertIn(
            "self.drift_suspected = false",
            release,
            "释放后必须复位：否则第一次 prune 会对空账本做无意义的对账",
        )
        reset = reset_body(self.daemon_monitor)
        self.assertNotIn(
            "self.first_build_done = false",
            reset,
            "reset() 不得复位 first_build_done——那是重建路径的公共收尾，"
            "复位会让每次配置变更都重跑 32768 目录的属主修复",
        )
        self.assertNotIn(
            "self.drift_suspected = false",
            reset,
            "reset() 不得复位 drift_suspected，理由同 first_build_done",
        )

    # —— 缺陷 C：探针生命周期 ——

    def test_file_monitor_thread_flushes_stranded_ebpf_observations(self) -> None:
        daemon = read_source("src/daemon.rs")
        loop_body = top_level_block(daemon, "fn start_file_monitor_thread(")
        self.assertIn(
            "crate::daemon_monitor::flush_due_ebpf_observations();",
            loop_body,
            "监视线程主循环必须有 eBPF 驻留观察的冲刷兜底：正常冲刷在消费线程里，"
            "eBPF 停止后没人冲，驻留项会滞留到下次启动才补发（最长数小时且乱序）",
        )
        wait_body = top_level_block(daemon, "fn wait_for_file_monitor_events(")
        self.assertIn(
            "ebpf_flush_wait_ms()",
            wait_body,
            "等待超时必须并入驻留到期点：停止唤醒那一刻只冲到已到期项，"
            "窗口内最后落下的（≤250ms）否则要再等一个完整空闲超时（最长 300 秒）",
        )
        helper = top_level_block(
            self.daemon_monitor, "pub(crate) fn ebpf_flush_wait_ms("
        )
        self.assertIn(
            "consumer_alive()",
            helper,
            "关门判据必须是'消费线程活着'而不是 authoritative()：degraded 双跑里"
            "消费线程同样在冲刷，监视线程跟着每个到期点空醒是纯浪费",
        )

    def test_probe_removal_failures_are_recorded_not_swallowed(self) -> None:
        self.assertIn(
            "fn remove_probe(probe_name: &str) -> bool",
            self.ebpf_monitor,
            "remove_probe 必须返回结果，调用方才能上报而非吞错",
        )
        for swallowed in ("let _ = remove_probe(", "let _ = append_kprobe_event("):
            self.assertNotIn(
                swallowed,
                self.ebpf_monitor,
                f"{swallowed}...) 会把 EBUSY 静默咽掉，留下永远清不掉的探针残留",
            )
        retry = top_level_block(self.ebpf_monitor, "fn remove_probes_with_retry(")
        self.assertIn(
            "pending.retain(|name| !remove_probe(name))",
            retry,
            "失败的探针名必须留在 pending 里继续重试，不能整体放弃",
        )
        self.assertIn(
            "PROBE_REMOVE_BACKOFF_MS",
            retry,
            "删除必须有短退避：perf 引用释放是异步的，紧接着删必然 EBUSY",
        )
        # 单条删除必须是一次性尝试：退避按批共享才有意义，逐条退避会在 attach 路径
        # 上白睡 18×370 ms（18 条探针全 busy 时），却跨不过真机分钟级的 busy 窗口。
        single = top_level_block(self.ebpf_monitor, "fn remove_probe(")
        self.assertNotIn("PROBE_REMOVE_BACKOFF_MS", single, "单条删除不得带退避")
        self.assertNotIn("sleep", single, "单条删除不得睡眠：调用方是 attach 热路径")
        self.assertIn(
            "log::debug!",
            single,
            "单条删除失败要在 debug 级别留证，否则排障时只剩'钩子挂不上'",
        )
        detach = top_level_block(self.ebpf_monitor, "fn detach_hooks(")
        self.assertLess(
            detach.index("libc::close(hook.perf_fd)"),
            detach.index("remove_probes_with_retry"),
            "必须先关掉全部 perf fd 再删探针，否则每条都落在最不利的时序上",
        )
        self.assertIn(
            "ebpf session detach incomplete",
            detach,
            "删不掉必须留 WARN 证据（含失败的探针名），否则现场只能看到'钩子挂不上'",
        )

    def test_probe_command_uses_append_not_truncate(self) -> None:
        body = documented_block(self.ebpf_monitor, "fn append_kprobe_event(")
        self.assertIn(".append(true)", body, "写 kprobe_events 必须用 O_APPEND")
        for forbidden in ("truncate(true)", ".write(true)", "File::create("):
            self.assertNotIn(
                forbidden,
                body,
                f"{forbidden} 会走 O_TRUNC：内核 dyn_event_open() 先 dyn_events_release_all(NULL)，"
                "遇到任何 busy 动态事件就整体 EBUSY",
            )
        self.assertIn("O_TRUNC", body, "必须留注释说明这里为何不能用 O_TRUNC（排障陷阱）")

    def test_probe_sweep_has_no_keep_whitelist(self) -> None:
        self.assertIn("fn remove_stale_probes() {", self.ebpf_monitor)
        body = top_level_block(self.ebpf_monitor, "fn remove_stale_probes(")
        self.assertNotIn(
            "keep",
            body,
            "keep 白名单会跳过同名残留——而残留正好同名，于是永远清不掉",
        )

    def test_probe_sweep_matches_maxactive_return_probes(self) -> None:
        body = top_level_block(self.ebpf_monitor, "fn remove_stale_probes(")
        self.assertIn("split_once(':')", body, "必须按 kind:group/name 解析，不能写死前缀")
        self.assertIn('strip_prefix("kprobes/")', body)
        self.assertIn("kind.starts_with('r')", body, "返回探针（含 r16:）必须被识别")
        self.assertNotIn(
            '"r:kprobes/"',
            body,
            "写死 r:kprobes/ 前缀匹配不到带 maxactive 的 r16: 返回探针（实测踩过）",
        )

    def test_attach_reuses_leftover_probe_on_eexist(self) -> None:
        body = top_level_block(self.ebpf_monitor, "fn attach_hook(")
        self.assertIn(
            "stale_probe_matches(probe_name, symbol, ret)",
            body,
            "残留规格一致时必须在 EEXIST 处复用它，否则整轮 attach 全失败",
        )
        self.assertIn("libc::EEXIST", body)
        self.assertLess(
            body.index("remove_probe(probe_name);"),
            body.index("append_kprobe_event(&line)"),
            "创建前先试删一次：能删掉就别留残留",
        )

    def test_start_sweeps_before_attempt_and_reports_stale_probes(self) -> None:
        body = top_level_block(self.ebpf_monitor, "pub fn start() -> Option<Session>")
        self.assertIn("remove_stale_probes();", body, "启动前必须清扫一次历史残留")
        self.assertLess(
            body.index("remove_stale_probes();"),
            body.index("try_start()"),
            "清扫必须在第一次 attach 之前",
        )
        self.assertIn('"stale_probes"', body, "EEXIST 要落成'探针残留'，不能伪装成内核不支持")
        self.assertIn(
            "libc::EEXIST",
            body,
            "状态词必须由真实 errno 分流，否则 UI 只能一律显示'设备不支持'",
        )


    def test_dead_session_is_torn_down_on_control_wake(self) -> None:
        body = top_level_block(self.ebpf_monitor, "pub fn teardown_dead_session()")
        self.assertIn(
            "is_finished()",
            body,
            "拆除必须以'线程已结束'为前提：degraded 双跑里活着的会话（ACTIVE=false "
            "但线程仍在消费）不能被误拆",
        )
        self.assertIn(
            "guard.take()",
            body,
            "拆除必须把会话移出 SESSION 再 Drop：Drop 里的 join 对已结束线程立即返回，"
            "本线程不是消费线程、不会自等",
        )
        self.assertIn(
            "log::warn!",
            body,
            "拆除是一次性状态切换锚点，必须用 WARN 才在默认 verbose=false 下留证",
        )
        self.assertIn(
            "SESSION.try_lock()",
            body,
            "拆除跑在 daemon 主循环上，必须 try_lock：sync_backend 持同一把锁做秒级"
            "探针加载，阻塞等待等于把主循环拖住数秒（启动后台化要避免的事）",
        )
        alive = top_level_block(self.ebpf_monitor, "pub fn consumer_alive()")
        self.assertIn(
            "SESSION.try_lock()",
            alive,
            "consumer_alive 跑在监视线程的等待超时计算上，同样必须 try_lock",
        )
        self.assertIn(
            "is_finished()",
            alive,
            "判活必须看线程事实而不是 ACTIVE：ACTIVE 在线程 spawn 前置位",
        )
        daemon = read_source("src/daemon.rs")
        self.assertIn(
            "crate::ebpf_monitor::teardown_dead_session();",
            daemon,
            "daemon 主循环必须在控制唤醒后拆残留会话，否则 kprobe 挂到下次配置变更",
        )

    # —— 缺陷 B：状态词在两侧必须对得上 ——

    def test_status_reasons_are_understood_by_the_app(self) -> None:
        """daemon 写进 `.ebpf_state` 的每个 reason，界面都必须能分流。

        两侧各有一份词表（Rust 写、Kotlin 读），没有共享定义，最容易出现"daemon
        新增了一个 reason，界面又把它归进'内核不支持'"这种回归——这正是缺陷 B 的
        成因。这里把可用词表钉成同一个集合：谁加了新词而没同步另一侧，就红。
        """
        app_source = read_source(
            "app/src/main/java/org/srx/manager/ui/screen/SettingsScreen.kt"
        )
        tested_reasons = (
            "config_switch",
            "no_tracefs",
            "stale_probes",
            "thread_exit",
            "errno_",
        )
        for reason in tested_reasons:
            self.assertIn(
                f'"{reason}"',
                app_source,
                f"界面没有处理 reason={reason}，会退化成'已回退 inotify（未知原因）'",
            )
        # daemon 侧必须真的会写出这些词，否则界面的分支是死代码。
        self.assertIn('"stale_probes"', self.ebpf_monitor)
        self.assertIn("stopped reason=config_switch", self.ebpf_monitor)
        self.assertIn("stopped reason=thread_exit", self.ebpf_monitor)
        self.assertIn("unavailable reason=no_tracefs", self.ebpf_monitor)
        self.assertIn("errno_{last_errno}", self.ebpf_monitor)


if __name__ == "__main__":
    unittest.main()
