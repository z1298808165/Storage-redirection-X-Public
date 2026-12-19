from collections import Counter
import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest

import yaml
from pathlib import Path
from fixture_shell import fixture_bash

from source_readers import read_daemon_mount_module, read_fuse_host_module, read_paths_module

ROOT = Path(__file__).resolve().parents[2]

BASH = fixture_bash()

def read(path: str) -> str:
    return (ROOT / path).read_text(encoding="utf-8")


def section(source: str, start: str, end: str) -> str:
    return source[source.index(start) : source.index(end, source.index(start))]

def bash_path(path: Path) -> str:
    """把路径转成子进程 `bash` 认得的相对形式。

    子进程继承当前工作目录，用相对路径在 Windows 与 Linux 上都成立；跨盘符时
    `os.path.relpath` 无解（Windows 会抛 ValueError），此时退回绝对路径，由调用方
    保证该路径在目标 bash 中可见。
    """
    try:
        return Path(os.path.relpath(Path(path), Path.cwd())).as_posix()
    except ValueError:
        return Path(path).resolve().as_posix()

def load_workflow(path: str) -> dict:
    return yaml.safe_load(read(path))["jobs"]

def android17_matrix_entry(jobs: dict) -> dict:
    for entry in jobs["test-flow"]["strategy"]["matrix"]["android"]:
        if entry.get("version") == 17 and entry["page"] == "4k":
            return entry
    raise AssertionError("test-flow 矩阵中未包含 Android 17 条目")

def _assert_android17_unified(jobs: dict, label: str) -> dict:
    """校验 Android 17 已并入统一矩阵（无独立 job），且 17 特有参数与统一门禁都正确。

    返回 17 的矩阵条目，供调用方进一步断言。
    """
    if "test-flow-android17" in jobs:
        raise AssertionError(f"{label}: 不应保留独立的 test-flow-android17 job")
    matrix = jobs["test-flow"]["strategy"]["matrix"]["android"]
    if sorted((e["api_level"], e["page"]) for e in matrix) != [("35", "4k"), ("36", "4k"), ("37.0", "4k"), ("37.2", "16k")]:
        raise AssertionError(f"{label}: unexpected API/page-size matrix")
    entry = android17_matrix_entry(jobs)
    if entry["api_level"] != "37.0":
        raise AssertionError(f"{label}: api_level 应为 37.0，实际 {entry['api_level']}")
    if jobs["test-flow"]["env"].get("ADB_ROOT_MODE") != "su0":
        raise AssertionError(f"{label}: 统一 KernelSU root shell 应为 su0")
    if entry.get("fresh_app_scenarios") != "1,2,29,32,33":
        raise AssertionError(f"{label}: 17 的 fresh_app_scenarios 应为 1,2,29,32,33")
    if entry["gpu_mode"] != "swiftshader_indirect":
        raise AssertionError(f"{label}: gpu_mode 应为 swiftshader_indirect")
    if entry["fresh_app_per_case"] != 1:
        raise AssertionError(f"{label}: 17 的 fresh_app_per_case 应为 1")
    if "timeout_minutes" in entry:
        raise AssertionError(
            f"{label}: 17 不应在矩阵写死 timeout_minutes——job 级预算由 prepare 按场景数自适应产出"
        )
    if entry["boot_timeout"] != 1800:
        raise AssertionError(f"{label}: 17 的 boot_timeout 应为 1800")
    if entry["disable_animations"] is not False:
        raise AssertionError(f"{label}: 17 的 disable_animations 应为 false")
    if entry["disable_linux_hw"] is not False:
        raise AssertionError(f"{label}: 17 的 disable_linux_hw 应为 false")
    others = [e for e in jobs["test-flow"]["strategy"]["matrix"]["android"] if e["version"] != 17]
    if sorted(e["version"] for e in others) != [15, 16]:
        raise AssertionError(f"{label}: 矩阵应仅覆盖 A15-A17")
    for e in others:
        if e["fresh_app_per_case"] != 0:
            raise AssertionError(f"{label}: 其余版本 fresh_app_per_case 应为 0")
        if "timeout_minutes" in e:
            raise AssertionError(
                f"{label}: 其余版本不应在矩阵写死 timeout_minutes——job 级预算由 prepare 自适应产出"
            )
        if e["boot_timeout"] != 1500:
            raise AssertionError(f"{label}: 其余版本 boot_timeout 应为 1500")
        if e["disable_animations"] is not True:
            raise AssertionError(f"{label}: 其余版本 disable_animations 应为 true")
        if e["disable_linux_hw"] != "auto":
            raise AssertionError(f"{label}: 其余版本 disable_linux_hw 应保持上游默认 auto")
    expected_fail_fast = "${{ !inputs.device_audit }}" if "init-ci-release" in jobs else True
    if jobs["test-flow"]["strategy"]["fail-fast"] != expected_fail_fast:
        raise AssertionError(f"{label}: 矩阵必须跨版本 fail-fast")
    required_needs = jobs["test-flow-required"]["needs"]
    if "test-flow" not in required_needs:
        raise AssertionError(f"{label}: 门禁必须校验统一的 test-flow 矩阵")
    if "test-flow-android17" in required_needs:
        raise AssertionError(f"{label}: 门禁不应再单列 test-flow-android17")
    return entry

def _const_product(source: str, name: str) -> int:
    """读取 `const NAME: T = <算式>;` 的数值结果，支持整数字面量与 `a * b` 形式。"""
    expression = re.search(
        re.escape(name) + r"\s*:\s*\w+\s*=\s*([0-9_\s*]+);", source
    ).group(1)
    product = 1
    for factor in expression.replace("_", "").split("*"):
        factor = factor.strip()
        if factor:
            product *= int(factor)
    return product

def powershell_case_values(label: str) -> list[str]:
    condition = re.search(r"@\(([^)]+)\)", label)
    if condition:
        return [value.strip() for value in condition.group(1).split(",")]
    return [value.strip() for value in re.split(r"[,|]", label) if value.strip()]

class ScenarioConsistencyTest(unittest.TestCase):

    def test_preview_channel_never_touches_release(self) -> None:
        ci = read(".github/workflows/ci.yml")
        release = read(".github/workflows/release.yml")
        self.assertIn("branches: [SRX-R, preview]", ci)
        jobs = yaml.safe_load(ci)["jobs"]
        for job, upload in (("module", "Upload module to draft CI release"),
                            ("app", "Upload manager APK to draft CI release")):
            step, = [s for s in jobs[job]["steps"] if s.get("name") == upload]
            self.assertIn("github.ref_name != 'preview'", step["if"])
        self.assertIn("preview-module-v", ci)
        self.assertIn("preview-manager-v", ci)
        self.assertIn("tags:", release)
        self.assertNotIn("preview", release)

    @classmethod
    def setUpClass(cls) -> None:
        manifest = json.loads(read(".github/tests/storage-redirect-scenarios.json"))
        cls.scenarios = manifest["scenarios"]
        cls.ids = [item["id"] for item in cls.scenarios]
        cls.bash = read(".github/tests/run-storage-redirect-scenarios.sh")
        cls.powershell = read(".github/tests/run-storage-redirect-scenarios.ps1")
        cls.android_wrapper = read(".github/tests/run-android-test-flow.sh")

    def test_own_private_restore_source_is_fixed(self) -> None:
        """issue #22：自有私有目录的恢复源固定，不按设备 fuse-bpf 状态分流。

        `Android/{data,obb}/<pkg>` 恒从 f2fs 后端直连恢复；`Android/media/<pkg>` 恒留在
        MediaProvider 视图。历史：2026-11-29 之前按「fuse-bpf 属性链 ∧ pinned prog」分流，
        实测（属主直连后端、MediaStore 对 `Android/data` 相对路径在策略层即拒）确认 MP 在
        data/obb 上不存在代写代读路径，那套判定连同状态文件一起删除。

        两侧脚本都必须保留这条固定判据的失败标记，否则错层时「数据没分叉」会让所有写入
        断言照过（见 fix：media 错层 → owner-only 边车 → SQLITE_CANTOPEN）。
        """
        self.assertIn("own_private_restore_source_failed", self.bash)
        self.assertIn("own private dir must be served by f2fs backend", self.powershell)
        self.assertIn("media subtree must stay on MediaProvider view", self.powershell)
        self.assertIn("reason=backend-required", self.bash)
        self.assertNotIn("fuse_bpf_state_for_own_private", self.bash)
        self.assertNotIn("Get-FuseBpfStateForOwnPrivate", self.powershell)

    def test_android_wrapper_preserves_prepare_scenario_scope(self) -> None:
        self.assertIn(
            'scenario_scope="${SRT_SCENARIOS_OVERRIDE:-${SRT_SCENARIOS:-}}"',
            self.android_wrapper,
        )

    def test_watchdog_budget_counts_full_range_from_manifest(self) -> None:
        # 看门狗预算按场景数算，而全量时 SRT_SCENARIOS 的字面值是 `all`：按逗号
        # token 数只能得到 1，预算缩到 990s，40 场景的版本必被腰斩。run
        # 40324023063 实证：A14 跑到场景 29 被 124 杀掉，A17 只是刚好赶上（40 场景
        # 全过），差别只在一路快几秒。因此场景数必须回落到清单条目数。
        self.assertIn("storage-redirect-scenarios.json", self.android_wrapper)
        self.assertIn('scenario_total="$(grep -c', self.android_wrapper)
        self.assertIn("''|all|ALL) scenario_count=\"$scenario_total\"", self.android_wrapper)
        self.assertIn("scenario_watchdog=$((900 + scenario_count * 90))", self.android_wrapper)

    def test_own_private_backend_is_stable_for_new_files(self) -> None:
        policy = read("src/fuse_redirect/policy.rs")
        backend = section(
            policy,
            "fn real_backend_root_for_storage_rel(",
            "fn should_exclude_media_sqlite_passthrough_rel(",
        )
        # 自有 Android 私有目录必须从首次创建起固定使用真实存储根，不能按数据库族
        # 是否存在或 MediaProvider 视图状态在真实根与其它后端之间切换。
        self.assertIn("if is_android_private_storage_subtree_relative_path(rel)", backend)
        self.assertIn("&self.private_real_root", backend)
        self.assertNotIn("media_sqlite_real_root", backend)
        self.assertNotIn("exists()", backend)

        decision = section(policy, "fn backend_decision(", "fn matches_any(")
        # 用户显式映射仍由路径映射分支优先处理，自有目录的默认行为才是 Real。
        # 映射解析在函数入口只做一次（路由热路径去重），其命中结果以 mapping_hit
        # 参与 Real 分支判定，语义与逐处内联 resolve_mapping(...).is_some() 等价。
        self.assertIn("let own_mapping_target = self.resolve_mapping(storage_path);", decision)
        self.assertIn("own_mapping_target.is_some()", decision)
        self.assertIn("|| mapping_hit", decision)
        self.assertIn("self.is_own_private_storage_path(storage_path)", decision)

    def test_public_view_selection_is_backend_based_not_directory_allowlist(self) -> None:
        policy = read("src/fuse_redirect/policy.rs")
        uses = section(policy, "pub(super) fn uses_public_view(", "pub(super) fn is_shared_public_backend_path(")
        self.assertIn("backend.is_shared_public_backend", uses)
        self.assertIn("is_real_backend_path_for_storage_rel", uses)
        real_backend = section(
            policy,
            "pub(super) fn is_real_backend_path_for_storage_rel(",
            "pub(super) fn redirect_backend_for_storage_rel(",
        )
        self.assertIn("resolve_mapping", real_backend)
        self.assertNotIn("NATIVE_PUBLIC_MEDIA_TOP_DIRS", uses)
        self.assertNotIn("split_once('/')", uses)

    def test_public_view_covers_directory_and_metadata_mutations(self) -> None:
        callbacks = read("src/fuse_redirect/callbacks.rs")
        mod = read("src/fuse_redirect/mod.rs")
        public = read("src/fuse_redirect/public_view.rs")
        for symbol in ("public_view::mkdir", "public_view::chmod", "public_view::chown", "public_view::utimens"):
            self.assertIn(symbol, callbacks)
        self.assertIn("public_view::unlink", mod)
        self.assertIn("pub(super) fn mkdir", public)
        self.assertIn("pub(super) fn unlink", public)
        self.assertIn("pub(super) fn utimens", public)
        self.assertIn("view.check_entry", public)
        self.assertIn("view.check_file", public)
        self.assertIn("fn check_visible(", public)
        self.assertIn("fn check_visible_file(", public)
        self.assertNotIn("check_entry(&visible, &visible)", public)
        setattr = section(callbacks, "fn setattr(", "fn access(")
        for symbol in (
            "public_view::chmod_fd",
            "public_view::chown_fd",
            "public_view::truncate_fd",
            "public_view::utimens_fd",
        ):
            self.assertIn(symbol, setattr)
        self.assertIn("open_file.as_ref()", setattr)
        for symbol, call in (
            ("pub(super) fn chmod_fd", "libc::fchmod"),
            ("pub(super) fn chown_fd", "libc::fchown"),
            ("pub(super) fn truncate_fd", "libc::ftruncate"),
            ("pub(super) fn utimens_fd", "libc::futimens"),
        ):
            helper = section(public, symbol, "\n}\n")
            self.assertIn(call, helper)
        # 公共视图新条目由系统 MediaProvider FUSE 创建并派生原生属主/mode，模块不得
        # 在系统视图上再覆写属主或 mode；但 create 应答展示属性必须与后续 lookup/
        # getattr 一样归一到策略 uid，mknod 普通文件也必须走同一系统视图链。
        open_routed = section(mod, "fn open_routed_file(", "fn open_backend_file_for_create(")
        self.assertIn("public_view::open(policy, backend, flags, mode)", open_routed)
        # 公共路径读、写、创建必须共享同一系统视图 inode/页缓存，不能按写意图把
        # 只读 open 退回后端直读；唯一保留的例外是仅作路径定位的 O_PATH。
        self.assertIn("flags & libc::O_PATH == 0", open_routed)
        self.assertNotIn("open_flags_write", open_routed)
        create_fn = section(callbacks, "fn create(", "fn mknod(")
        self.assertIn("Some(metadata)", create_fn)
        self.assertIn("attr.uid = policy.uid.cast_unsigned()", create_fn)
        self.assertIn("attr.gid = MEDIA_RW_GID", create_fn)
        mknod = section(callbacks, "fn mknod(", "fn mkdir(")
        self.assertIn("public_view::open", mknod)
        mkdir = section(callbacks, "fn mkdir(", "fn unlink(")
        self.assertIn("public_view::mkdir(&policy, &backend, public_mode)", mkdir)
        self.assertNotIn("apply_fd_metadata", public)

    def test_public_view_scenario_config_does_not_use_directory_allowlist(self) -> None:
        # 公共视图必须由后端与真实路径策略判定，场景 46 不得用逐目录 allowed_real_paths
        # 把统一生效的公共目录修成"只对列出的目录可用"；未命中映射的公共目录保持真实路径
        # 由仅映射模式表达。
        bash_config = section(self.bash, "apply_config()", "target_path()")
        ps_config = section(self.powershell, "function Apply-ScenarioConfig", "function Clear-Results")
        bash_block = re.search(r"(?ms)^    46\)\n(.*?)(?=^    [0-9|]+\))", bash_config)
        ps_block = re.search(
            r"(?ms)^        46 \{(.*?)(?=^        (?:[0-9|]+|default) \{)", ps_config
        )
        self.assertIsNotNone(bash_block)
        self.assertIsNotNone(ps_block)
        for block in (bash_block.group(1), ps_block.group(1)):
            self.assertNotIn('"allowed_real_paths"', block)
            self.assertIn('"mapping_mode_only":true', block)
            self.assertIn("Download/SrtProbe26", block)
            self.assertIn("Download/Test26", block)

    def test_media_formats_preserve_original_bytes_and_motion_payload(self) -> None:
        app = ROOT / "tests/storage-redirect-test/app/src"
        directory = app / "main/assets/media-regression"
        samples = "still.jpg/still.png/lossy.webp/lossless.webp/animated.webp/motion.jpg/animated.gif/still.heic/still.avif"
        files = {name: (directory / name).read_bytes() for name in samples.split("/")}
        self.assertTrue(files["still.jpg"].startswith(b"\xff\xd8"))
        self.assertTrue(files["still.png"].startswith(b"\x89PNG"))
        self.assertEqual(files["lossy.webp"][12:16], b"VP8 ")
        self.assertEqual(files["lossless.webp"][12:16], b"VP8L")
        self.assertEqual(files["animated.webp"].count(b"ANMF"), 2)
        self.assertEqual(files["animated.gif"].count(b"\x21\xf9\x04"), 2)
        for ext in ("avif", "heic"):
            self.assertEqual(files[f"still.{ext}"][4:12], b"ftyp" + ext.encode())
        video = (app / "androidTest/assets/preview-red.mp4").read_bytes()
        self.assertTrue(files["motion.jpg"].endswith(video))
        self.assertIn(f'MicroVideoOffset="{len(video)}"'.encode(), files["motion.jpg"])
        for runner in (self.bash, self.powershell):
            self.assertIn(samples, runner)
            self.assertIn("mediastore_save_exif", runner)
        self.assertIn('check_published_media "$scenario" "$pid"', self.bash)
        self.assertIn("Test-PublishedMedia $Scenario $appPid", self.powershell)

    def test_media_publish_replaces_existing_target_without_predelete(self) -> None:
        cases = read("tests/storage-redirect-test/app/src/main/java/me/fakerqu/test/storageredirect/test/FileTestCases.kt")
        rename = section(cases, "fun rename(args:", "fun renameDenied(args:")
        self.assertNotIn("target.delete", rename)
        self.assertIn("previous.read() == -1", rename)
        self.assertIn("oldFdVerified", rename)
        for runner in (self.bash, self.powershell):
            self.assertIn("dual-view-compose", runner)
            self.assertIn("dual-view-replace-$round", runner)
            self.assertIn("oldFdVerified=true", runner)
            self.assertIn("viewDev=", runner)
            self.assertIn("file_media_provider_read", runner)
            self.assertIn("mediaViewDev", runner)
            self.assertIn("sha256", runner)
            self.assertIn("${expected}still", runner)
        # 系统视图必须由真实系统提供器（MediaProvider）回读，
        # 不能再以 root shell 的 /mnt/user 路径近似，避免探针所见与原生调用语义不一致。
        ps_scenario = section(
            self.powershell,
            "function Invoke-FuseDualViewSizeScenario {",
            "function Invoke-CreateCase {",
        )
        bash_scenario = section(
            self.bash,
            "run_fuse_dual_view_size_scenario() {",
            "run_nested_mapping_chain_scenario() {",
        )
        for scenario, helper in (
            (ps_scenario, "Invoke-SystemProviderReadCase"),
            (bash_scenario, "run_system_provider_read_case"),
        ):
            self.assertNotIn("/mnt/user/", scenario)
            self.assertIn(helper, scenario)
            self.assertIn("mediaViewDev", scenario)
            self.assertIn("sha256", scenario)
        cases = read(
            "tests/storage-redirect-test/app/src/main/java/me/fakerqu/test/storageredirect/test/FileTestCases.kt"
        )
        provider_read = section(cases, "fun mediaProviderRead(", "fun write(args:")
        self.assertIn("MediaScannerConnection.scanFile", provider_read)
        self.assertIn("openFileDescriptor", provider_read)
        self.assertIn("Os.fstat", provider_read)
        self.assertIn("mediaViewDev", provider_read)
        self.assertIn("sha256", provider_read)
        self.assertIn("scanForMediaUri", provider_read)
        self.assertNotIn('startsWith(".")', provider_read)

    def test_media_view_never_outlives_the_deletion(self) -> None:
        # 宿主对 MediaProvider 视图的唯一用途是「毒化 -shm 自愈时经 MP 删一遍文件」。
        # 历史实现把它做成宿主命名空间里的长期绑定，由此生出两个根问题：①MP 重启 /
        # `vold volume abort_fuse` 后宿主命名空间（建会话时已 MS_REC|MS_PRIVATE）收不到
        # 新挂载，克隆永远停在旧连接上；②旧连接是「挂载记录还在、无人应答」形态，任何经
        # 它的 syscall 会无限期挂在 FUSE 队列里——而这条路径在 FUSE LOOKUP 回调中，
        # 挂住一个就是永久失去一个 worker。所以视图必须是**一次性**的：每次自愈现克隆、
        # 用完随子进程命名空间一起消失；并且调用方必须有界等待。
        media_view = read("src/fuse_redirect/media_view.rs")
        self.assertIn("pub(crate) fn unlink_relative(", media_view)
        # 一次性：进 init 命名空间（唯一保证是当前一代）→ 私有副本 → 克隆 → 删除。
        self.assertIn('c"/proc/1/ns/mnt"', media_view)
        self.assertIn("libc::unshare(libc::CLONE_NEWNS)", media_view)
        self.assertIn("libc::SYS_open_tree", media_view)
        self.assertIn("libc::SYS_move_mount", media_view)
        # 有界：等内核事件（pidfd + poll，缺失时 SIGCHLD + sigtimedwait），不是定时轮询；
        # 超时必须 SIGKILL。等待机制是可替换的实现细节，不能变成「没有 pidfd 就停用视图」
        # 这类功能开关——视图删除是毒化 -shm 自愈唯一无副作用的路径。
        self.assertIn("libc::SYS_pidfd_open", media_view)
        self.assertIn("libc::poll(", media_view)
        self.assertIn("libc::sigtimedwait(", media_view)
        self.assertIn("libc::SIGKILL", media_view)
        # 不得退化成定时轮询子进程状态：`sleep` 循环既缩短不了等待，又会在连接停摆时把
        # 宿主线程拖成轮询机。（`WNOHANG` 允许出现，但只作为一次非阻塞状态复查。）
        self.assertNotIn("thread::sleep", media_view)
        self.assertNotIn("std::time::Duration", media_view)
        self.assertIn("fn pidfd_available()", media_view)
        # 不得再出现「整会话失效标记」这类长生命周期状态：视图按次重建即是自愈，
        # 一旦留下会话级毒化标记，MP 恢复后本代宿主再也用不上视图。
        self.assertNotIn("VIEW_UNUSABLE", media_view)
        self.assertNotIn("is_usable", media_view)

        # 子进程泄漏面必须被结构钉死：宿主的直接子进程只能是「监督进程」（不接触任何
        # FUSE，必在有限时间内退出），worker 由它收尸、放弃时被 init 收养——僵尸不会
        # 跨父进程存活，也就不会在宿主名下按失败次数累积。
        self.assertIn("fn supervise_worker(", media_view)
        self.assertIn("fn child_view_unlink(", media_view)
        supervisor = section(media_view, "fn supervise_worker(", "/// 读回监督进程的结论")
        self.assertIn("libc::fork()", supervisor)
        self.assertNotIn("SYS_open_tree", supervisor)
        self.assertNotIn("libc::setns", supervisor)
        # 残留进程台账：没离开进程表之前不再起新的 worker，泄漏上界钉成 1。
        self.assertIn("PENDING_CHILD_PID", media_view)
        self.assertIn("INFLIGHT", media_view)
        pending = section(media_view, "fn pending_child_alive(", "/// 经 MediaProvider 视图删除")
        self.assertIn("PENDING_CHILD_PID.load", pending)
        self.assertIn("/proc/{pid}", pending)
        # 任何失败都要进冷却（含起不了子进程），否则毒化反复命中会打成 fork 风暴。
        self.assertIn("enter_fail_cooldown();", section(media_view, "ChildOutcome::Failed => {", "}\n    }\n}"))

        # 长生命周期绑定必须整条移除：策略里不再缓存视图根，宿主模块不再有绑定函数，
        # 登记路径也不再做绑定准备（否则又会在调用方进程内阻塞）。
        policy = read("src/fuse_redirect/policy.rs")
        self.assertNotIn("media_sqlite_real_root", policy)
        self.assertNotIn("media_sqlite_view_root", policy)
        host = read_fuse_host_module()
        self.assertNotIn("ensure_host_media_fuse_view", host)
        self.assertNotIn("FUSE_HOST_MEDIA_VIEW_DIR.join", policy)

        callbacks = read("src/fuse_redirect/callbacks.rs")
        self.assertIn("super::media_view::unlink_relative(user_id, rel)", callbacks)
        heal = section(
            callbacks,
            "fn heal_poisoned_sqlite_shm_backend(",
            "fn recreate_empty_sqlite_shm(",
        )
        # 视图侧删除不得在回调里直接 unlinkat（那条路径等不起停摆的连接）；f2fs 直删
        # 兜底保留，它是毒化数据消失的最终保证。
        self.assertNotIn("c_view", heal)
        self.assertIn("libc::SYS_unlinkat", heal)

    def test_monitor_only_heals_cross_owner_sqlite_sidecars(self) -> None:
        policy = read("src/fuse_redirect/policy.rs")
        callbacks = read("src/fuse_redirect/callbacks.rs")
        self.assertIn("should_heal_media_sqlite_shm_rel", policy)
        self.assertIn("is_monitor_only_private_sqlite", policy)
        self.assertIn("is_android_private_sqlite_relative_path", policy)
        self.assertIn("policy.should_heal_media_sqlite_shm_rel(&rel)", callbacks)
        self.assertIn("policy.should_heal_media_sqlite_shm_rel(&backend.rel)", callbacks)

    def test_media_sqlite_passthrough_exclusion_covers_whole_family(self) -> None:
        """同一库家族的 `.db`/`-wal`/`-shm`/`-journal` 必须同层。

        passthrough backing fd 上的 write/ftruncate 不更新 FUSE inode 的 size，
        而 MediaProvider 的 attr timeout 是无限的；只排除 `-shm` 会让另一条通道
        永久读到旧 size，SQLite 判损坏后删库。这里钉住两个入口的判定集合。
        """
        policy = read("src/fuse_redirect/policy.rs")
        exclude = section(
            policy,
            "fn should_exclude_media_sqlite_passthrough_rel(",
            "fn should_exclude_passthrough_mmap_log_rel(",
        )
        self.assertIn("paths::is_sqlite_database_or_sidecar_path(rel)", exclude)
        self.assertNotIn('ends_with("-shm")', exclude)
        callbacks = read("src/fuse_redirect/callbacks.rs")
        self.assertEqual(
            callbacks.count(".should_exclude_media_sqlite_passthrough_rel(&backend.rel)"),
            2,
            "open 与 create 两个入口都必须使用整族 passthrough 排除",
        )
        self.assertNotIn("should_exclude_media_sqlite_shm_passthrough_rel", callbacks)

    def test_media_provider_generation_change_refreshes_own_private_restore(self) -> None:
        """MP 换代后必须重绑 `Android/media/<pkg>`，不能只看 mountinfo root 字符串。

        旧恢复 bind 仍指向上一代 MP FUSE 连接，root 不变但 `major:minor` 已换代；
        只比 root 会把陈旧连接当成“已恢复”，应用继续写旧视图，另一侧读新视图，
        SQLite 因而读到旧 size。daemon 在 MP 从最后已知代际切换到新代际时刷新
        当前运行且存在 media 目录的应用，恢复流程再按 dev 代际决定是否重绑。
        """
        targets = read("src/mount/apply_targets.rs")
        apply = read("src/mount/apply.rs")
        pending = read("src/mount/own_private_pending.rs")
        daemon = read("src/daemon.rs")
        self.assertIn("mountinfo_own_private_restore_layer_dev", targets)
        self.assertIn("mountinfo_own_private_restore_layer_dev", apply)
        self.assertIn("libc::major(metadata.dev())", apply)
        self.assertIn("own private restore stale generation", apply)
        self.assertIn("pub fn note_refresh", pending)
        self.assertIn("media provider generation changed; queued own private refresh", daemon)
        self.assertIn("note_refresh(&package)", daemon)
        self.assertIn("own_private_media_dir_exists(&package)", daemon)
        self.assertIn("static LAST_MEDIA_PROVIDER_GENERATION", daemon)
        self.assertIn("preserved last known generation", daemon)
        self.assertIn("|| self.media_restore_stale", daemon)
        self.assertIn("own_private_pending::is_pending(&request.package_name)", read("src/daemon_mount.rs"))
        mount = read("src/mount.rs")
        self.assertIn("media restore source unavailable", mount)
        self.assertIn("own private system view missing", apply)
        self.assertIn("system view anchor is not media provider", apply)
        self.assertIn("visible_mount_at", apply)

    def test_sqlite_ghost_scenario_checks_real_media_restore(self) -> None:
        source = read(".github/tests/run-storage-redirect-scenarios.ps1")
        body = section(
            source,
            "function Invoke-SqliteSidecarGhostScenario {",
            "function Add-ScenarioFailure {",
        )
        self.assertIn('"sqlite_open"', body)
        self.assertIn("srxctl reconcile-app", body)
        self.assertIn("media-bind-not-restored", body)
        self.assertIn("file_path = $viewFile", body, "第二阶段必须复用同名库路径")
        self.assertIn("exercise_sidecars = \"true\"", body)
        self.assertIn("$backendFile-journal", body, "必须验证同名 -journal 后端节点")
        bash = read(".github/tests/run-storage-redirect-scenarios.sh")
        bash_body = section(
            bash,
            "run_sqlite_sidecar_ghost_scenario() {",
            "# 场景 43：",
        )
        self.assertIn("srxctl reconcile-app", bash_body)
        self.assertIn('[ "$restored" -eq 1 ]', bash_body)
        self.assertIn('--es file_path "$view_file"', bash_body, "Bash 也必须复用同名库路径")
        self.assertIn("--es exercise_sidecars true", bash_body)
        self.assertIn("$backend_file-journal", bash_body)

    def test_media_restore_accepts_view_directory_when_backend_is_missing(self) -> None:
        """后端目录被绕过视图删除、MP 视图仍在时，不能跳过 media 恢复 bind。

        这种幽灵目录下，只检查后端存在性会把应用留在 namespace 沙盒镜像里：
        应用继续写 Android/data/<pkg>/sdcard/...，另一个进程经 MediaProvider
        读取真实 Android/media/<pkg>，SQLite 两个视图无法共享页缓存与锁。
        """
        apply = read("src/mount/apply.rs")
        body = section(
            apply,
            "let Some(anchor) = anchor.as_ref()",
            "let restore_dev = mountinfo_own_private_restore_layer_dev(",
        )
        self.assertIn("backend_source_exists", body)
        self.assertIn("view_source_exists", body)
        self.assertIn("media_view_source", body)
        self.assertIn("note_failure(", body)
        self.assertLess(
            body.index("let Some(anchor) = anchor.as_ref()"),
            body.index("let media_view_source"),
            "必须先确认系统视图锚点，未知状态不能当成目录不存在",
        )
        self.assertIn(
            "if !backend_source_exists && !view_source_exists {",
            body,
            "只有视图与后端都不存在时才能跳过 media 恢复",
        )
        self.assertNotIn(
            "if !fs::is_directory(&backend_source) {",
            body,
            "不能只按后端目录存在性跳过；幽灵视图目录仍需恢复",
        )
        self.assertIn("if backend_source_exists {", body)

    def test_system_writer_preserves_minimum_sqlite_shm_size(self) -> None:
        mutation = read("src/hook/ops/mutation/meta.rs")
        truncate = section(
            mutation,
            "fn confirm_private_owner_sqlite_ftruncate(",
            "fn clamp_sqlite_shm_truncate(",
        )
        self.assertIn("clamp_sqlite_shm_truncate(path_for_decision, length)", truncate)
        self.assertIn("libc::ftruncate(retry_fd, effective_length)", truncate)
        clamp = section(
            mutation,
            "fn clamp_sqlite_shm_truncate(",
            "fn confirm_private_owner_sqlite_futimens(",
        )
        self.assertIn("requested < SQLITE_SHM_MIN_SIZE", clamp)
        self.assertIn('ends_with("-shm")', clamp)
        self.assertIn("SQLITE_SHM_MIN_SIZE", clamp)

    def test_system_writer_heals_sqlite_shm_before_open(self) -> None:
        open_source = read("src/hook/ops/open.rs")
        media = read("src/hook/media_fuse.rs")
        self.assertIn("prepare_private_owner_sqlite_sidecar", open_source)
        # 闸门必须覆盖全部 SQLite 边车（-shm/-wal/-journal），不能退回只认 shm。
        # 2026-12-02 真机：`Android/media/<包名>` 下的 `-journal` 名字被绕过 MediaProvider
        # 视图删除后，MP 把该名字记成不可创建，同名 `O_CREAT` 恒 ENOENT，只有重启 MP 才恢复；
        # 当时闸门只放行 shm，补位能力写了却永远够不到 journal。
        self.assertIn("is_system_writer && paths::is_sqlite_sidecar_path", open_source)
        self.assertIn("let removed_storage = unlink_path(storage_path)", media)
        self.assertIn("let removed_backend =", media)

    def test_ksu_emulator_death_is_detected_and_retried(self) -> None:
        """开机等待须检测模拟器提前退出，并只对此类失败重试一次。"""
        script = read(".github/tests/install-storage-redirect-module.sh")
        start = section(script, "start_emulator()", "start_emulator_and_boot()")
        self.assertIn("EMULATOR_PID=$!", start, "必须记下自启模拟器的 pid")
        boot = section(script, "wait_for_boot()", "wait_for_emulator_shutdown()")
        self.assertIn('kill -0 "$EMULATOR_PID"', boot, "等待开机时要检查进程是否还活着")
        self.assertIn("return 2", boot, "进程死亡要用独立返回码区别于普通超时")
        retry = section(script, "start_emulator_and_boot()", "detect_root_su_form()")
        self.assertIn("for attempt in 1 2; do", retry, "启动失败要重试一次")
        self.assertIn("wait_for_boot 300", retry)
        # 调用点必须走带重试的入口，不能再裸调 start_emulator + wait_for_boot。
        self.assertNotIn("start_emulator\nwait_for_boot 300", script)

    @unittest.skipUnless(BASH, "需要 Bash 验证模拟器重启恢复")
    def test_ksu_reboot_requires_new_stable_boot_and_recovers_emulator_death(self) -> None:
        script = read(".github/tests/install-storage-redirect-module.sh")
        reboot = section(script, "wait_for_reboot() {", "# 先固定可用的 su 形式")
        root_wait = section(script, "wait_for_root_shell() {", "dump_root_diagnostics() {")
        self.assertIn("previous_boot_id", reboot)
        self.assertIn('current_boot_id" != "$previous_boot_id"', reboot)
        self.assertIn("stable_attempts", reboot)
        self.assertIn("start_emulator_and_boot", reboot)
        self.assertIn("start_emulator_and_boot", root_wait)
        self.assertEqual(3, script.count("wait_for_reboot 420"))

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            boot_id = root / "boot-id"
            boot_id.write_text("old\n", encoding="utf-8")
            adb = root / "adb"
            adb.write_text(
                "#!/bin/sh\n"
                "case \"$*\" in\n"
                "  reboot) printf 'reboot\\n' >> \"$MOCK_REBOOT_EVENTS\"; kill -TERM \"$EMULATOR_PID\" 2>/dev/null || true ;;\n"
                "  'shell cat /proc/sys/kernel/random/boot_id') cat \"$MOCK_BOOT_ID\" ;;\n"
                "  'shell getprop sys.boot_completed') printf '1\\n' ;;\n"
                "  'kill-server') : ;;\n"
                "  *) echo \"unexpected adb call: $*\" >&2; exit 2 ;;\n"
                "esac\n",
                encoding="utf-8", newline="\n",
            )
            adb.chmod(0o755)
            harness = (
                'export PATH="$PWD:$PATH" MOCK_BOOT_ID=boot-id MOCK_REBOOT_EVENTS=reboot-events\n'
                "export CURRENT_BOOT=old\n"
                "adb_root() { [ \"$*\" = sync ] && printf 'sync\\n' >> \"$MOCK_REBOOT_EVENTS\"; }\n"
                "sleep() { command sleep 0.01; }\n"
                "wait_for_emulator_shutdown() { wait \"$EMULATOR_PID\" 2>/dev/null || true; }\n"
                "start_emulator_and_boot() {\n"
                "  command sleep 30 </dev/null >/dev/null 2>&1 & EMULATOR_PID=$!\n"
                "  export EMULATOR_PID\n"
                "  CURRENT_BOOT=new; export CURRENT_BOOT\n"
                "  printf 'new\\n' > \"$MOCK_BOOT_ID\"\n"
                "}\n"
                "command sleep 30 </dev/null >/dev/null 2>&1 & EMULATOR_PID=$!; export EMULATOR_PID\n"
                "trap 'kill \"$EMULATOR_PID\" 2>/dev/null || :; wait \"$EMULATOR_PID\" 2>/dev/null || :' EXIT\n"
                + reboot
                + "\nwait_for_reboot 20\n"
            )
            result = subprocess.run(
                [BASH, "-eu", "-c", harness],
                cwd=root, text=True, encoding="utf-8", capture_output=True, timeout=15,
            )
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("重新启动已打补丁的 AVD", result.stderr)
            self.assertIn("boot_id=new", result.stdout)
            self.assertEqual(["sync", "reboot"], (root / "reboot-events").read_text().splitlines())

    @unittest.skipUnless(BASH, "需要 Bash 验证重启前落盘失败")
    def test_ksu_reboot_stops_when_sync_fails(self) -> None:
        source = read(".github/tests/install-storage-redirect-module.sh")
        reboot = section(source, "wait_for_reboot() {", "# 先固定可用的 su 形式")
        harness = (
            "EMULATOR_PID=''\n"
            "adb_root() { echo sync_failed >&2; return 1; }\n"
            + reboot + "\nwait_for_reboot 1\n"
        )
        with tempfile.TemporaryDirectory() as directory:
            adb = Path(directory) / "adb"
            events = Path(directory) / "reboot-events"
            adb.write_text(
                "#!/bin/sh\ncase \"$*\" in\n"
                "  'shell cat /proc/sys/kernel/random/boot_id') printf 'old\\n' ;;\n"
                "  *) printf '%s\\n' \"$*\" >> \"$MOCK_REBOOT_EVENTS\"; exit 2 ;;\n"
                "esac\n",
                encoding="utf-8", newline="\n",
            )
            adb.chmod(0o755)
            result = subprocess.run(
                [BASH, "-eu", "-c", 'export PATH="$PWD:$PATH" MOCK_REBOOT_EVENTS=reboot-events\n' + harness],
                cwd=directory, text=True, encoding="utf-8", capture_output=True, timeout=5,
            )
            self.assertFalse(events.exists(), "落盘失败后不得发起重启或继续轮询")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("sync_failed", result.stderr)
        self.assertIn("重启前落盘失败", result.stderr)

    def test_module_verify_skips_wait_when_post_fs_data_missed(self) -> None:
        script = read(".github/tests/install-storage-redirect-module.sh")
        marker = section(script, "module_boot_marker_state()", "verify_storage_redirect_module_loaded()")
        self.assertIn(".boot_pending", marker)
        self.assertIn("ran | missed", marker)
        verify = section(script, "verify_storage_redirect_module_loaded()", "verify_storage_redirect_module_loaded_with_reboot_retry()")
        self.assertIn('"$(module_boot_marker_state)" = "missed"', verify)
        self.assertIn("本次开机未执行 post-fs-data", verify)
        self.assertLess(verify.index("module_boot_marker_state"), verify.index("sleep 2"))

    def test_installer_asset_urls_match_release_tags(self) -> None:
        installer = read(".github/tests/install-storage-redirect-module.sh")
        for variable, pattern in (
            ("KERNELSU_APK_URL", r"/download/(v[\d.]+)/(KernelSU_(v[\d.]+)_\d+-release\.apk)"),
            ("ZYGISK_NEXT_URL", r"/download/(v[\d.]+)/(Zygisk-Next-([\d.]+)-\d+-[0-9a-f]+-release\.zip)"),
        ):
            match = re.search(variable + "=.*?" + pattern, installer)
            self.assertIsNotNone(match, variable)
            self.assertEqual(match.group(1).removeprefix("v"), match.group(3).removeprefix("v"))

    def test_shared_host_precedes_namespace_redirect(self) -> None:
        daemon = read("src/daemon_mount.rs")
        companion = read("src/lifecycle/companion_mount.rs")
        for source, label in ((daemon, "daemon"), (companion, "companion")):
            preattach = section(source, "fn preattach_shared_host(", "\n}")
            self.assertIn("try_bind_to_fuse_host", preattach, label)
            self.assertNotIn("start_fuse_service_for_root", preattach, label)
            self.assertNotIn("rollback_scoped_fuse_services", preattach, label)
            self.assertIn("StorageBackendMode::Auto", source, label)
            self.assertIn("request.is_monitor_only", source, label)
            self.assertLess(
                source.index("preattach_shared_host("),
                source.index("apply_sdcard_redirect(", source.index("preattach_shared_host(")),
                f"{label} 必须先接入共享宿主再执行 namespace 重定向",
            )
            # 接入点唯一且返回 Result：Ok(Some(挂载)) 表示本次新建、Ok(None) 表示视图根
            # 已由既有层服务、Err(原因) 表示本轮按 bind 继续。
            self.assertIn("match preattached_host {", source)
            self.assertIn("Ok(state) => (vec![state], ScopedMountAttempt::Ready", source)
            # 已服务判定必须只认**当前**宿主会话：旧代际的层已经失效，仍需重新挂。
            # 判据是超级块身份（dev）——挂载源已原生化，源文本不再能区分代际。
            self.assertIn("host_storage_aliases_current(", preattach)
            monitor_only = source.index("else if request.is_monitor_only")
            redirect = source.index("apply_sdcard_redirect(", source.index("preattach_shared_host("))
            self.assertLess(monitor_only, redirect, label)
            self.assertIn("ensure_mount_namespace_prepared()", source[monitor_only:redirect], label)

    def test_companion_requires_current_shared_host_policy(self) -> None:
        companion = read("src/lifecycle/companion_mount.rs")
        request = read("src/lifecycle/companion_request.rs")
        payload = read("src/lifecycle/specialize_pre/payload.rs")
        fuse_config = read("src/fuse_redirect/config.rs")
        host = read("src/fuse_host.rs")
        host_control = read("src/fuse_host_control.rs")

        self.assertIn("pub policy_fingerprint: u64", request)
        self.assertIn('get("policy_fingerprint")', request)
        self.assertIn('"policy_fingerprint": crate::fuse_redirect::request_policy_fingerprint(request)', payload)
        self.assertIn("pub fn request_policy_fingerprint<", fuse_config)
        self.assertIn("config.app_pid = 0", fuse_config)
        self.assertIn("config.app_start_time_ticks = None", fuse_config)
        self.assertIn("request.policy_fingerprint", companion)
        self.assertIn("view.policy_fingerprints.get(&request.uid.cast_unsigned())", companion)
        self.assertIn(
            "wait_for_host_session_view(request.uid, request.policy_fingerprint)", companion
        )
        self.assertIn("policies={}", host)
        self.assertIn("BTreeMap<u32, u64>", host)
        record = section(host, "pub(crate) fn record_registered_policy(", "pub fn read_host_session_view(")
        self.assertIn("view.child_pid != pid", record)
        self.assertIn("view.policy_fingerprints.insert(uid, policy_fingerprint)", record)
        self.assertIn("publish_host_snapshot(&view)", record)
        self.assertIn("crate::fuse_host::record_registered_policy(uid.cast_unsigned(), content_fp)", host_control)
        self.assertIn("request_policy_fingerprint(&request)", read("src/daemon.rs"))

    def test_mapping_only_storage_root_is_real_only_without_mapping_rules(self) -> None:
        policy = read("src/fuse_redirect/policy.rs")
        constructor_start = policy.index("impl RedirectPolicy")
        constructor = policy[constructor_start : policy.index("        let mut path_mappings", constructor_start)]
        self.assertIn("is_mapping_root_passthrough", constructor)
        self.assertIn("config.path_mappings.is_empty()", constructor)
        self.assertIn("config.sandboxed_paths.is_empty()", constructor)
        self.assertIn("paths::eq_ignore_case(&redirect_storage, &storage_root)", constructor)

    def test_optional_diagnostics_accept_empty_output(self) -> None:
        body = section(self.powershell, "function Invoke-CaptureScenario2MediastoreHookDiag", "function Invoke-StandardScenario")
        # 日志轮转或过滤无匹配属于正常情况，空诊断不能中断后面的行为断言。
        for name in ("logcatOut", "dirOut", "runningOut", "installStateOut", "markerOut"):
            self.assertIn(f"$lines.AddRange([string[]]@(${name} | Where-Object {{ $null -ne $_ }}))", body)
        self.assertIn('Join-Path $script:ArtifactDir "scenario-2-mediastore-hook-diag.txt"', body)

    def test_powershell_clear_targets_batches_contiguous_commands(self) -> None:
        # 真机每次 su 启动约 0.5-1 秒；Clear-Targets 原先 20+ 次调用把每场景
        # fixtures 拖到 17-32 秒。连续命令合并为一次，但 Test-Su / LASTEXITCODE
        # 边界必须显式冲刷，不能把检查提前到命令执行之前。
        ps = section(self.powershell, "function Clear-Targets", "function Remove-TestTargetArtifacts")
        self.assertGreaterEqual(ps.count("Add-ClearTargetsCommand "), 20)
        self.assertEqual(1, ps.count("Invoke-ClearTargetsBatch | Out-Null"))
        self.assertNotIn('Invoke-Su "', ps)
        self.assertNotIn("Test-Su", ps)
        for marker in (
            "monitor_fixture_prepare_failed",
            "映射夹具目录预置失败",
            "own_dir_cleanup_failed",
            "own_dir_cleanup_failed path=",
            "cleanup_tolerated reason=own_dir_fuse",
        ):
            self.assertIn(marker, ps)
        batch = ps.index("Invoke-ClearTargetsBatch | Out-Null")
        self.assertIn(
            'if ($LASTEXITCODE -ne 0) {\n        throw "clear_targets_failed',
            ps[batch:],
        )
        self.assertLess(
            batch,
            ps.index("Fix-OwnPrivateFixturePermissions"),
        )
    def test_private_fixture_is_prepared_after_nested_mapping_cleanup(self) -> None:
        # 场景 37 清理的父目录包含场景 34 的 data 子目录，顺序反转会产生 ENOENT。
        ps = section(self.powershell, "function Clear-Targets", "function Remove-TestTargetArtifacts")
        self.assertLess(ps.index("'$NestedMappingRequestRoot'"),
                        ps.index("mkdir -p '$BackendOwnPrivateDataRoot'"))
        bash = self.bash.split("clean_targets() {", 1)[1].split("\n}", 1)[0]
        self.assertLess(bash.index("  prepare_any_path_targets"),
                        bash.index("mkdir -p '${BACKEND_OWN_PRIVATE_DATA_ROOT}'"))
        self.assertLess(bash.index("mkdir -p '${BACKEND_OWN_PRIVATE_DATA_ROOT}'"),
                        bash.index("  fix_private_backend_permissions"))

    def test_own_private_fixture_is_materialized_through_visible_path(self) -> None:
        # 自有私有目录在应用视图里是模块 FUSE 锚点的 bind；只写真实后端时锚点可能继续
        # 以否命中文档响应应用首个 lookup（场景 34 own-data 在 Android 13 上返回 ENOENT）。
        bash = self.bash.split("clean_targets() {", 1)[1].split("\n}", 1)[0]
        self.assertIn("mkdir -p '${OWN_PRIVATE_DATA_ROOT}'", bash)
        self.assertLess(bash.index("mkdir -p '${BACKEND_OWN_PRIVATE_DATA_ROOT}'"),
                        bash.index("mkdir -p '${OWN_PRIVATE_DATA_ROOT}'"))
        ps = section(self.powershell, "function Clear-Targets", "function Remove-TestTargetArtifacts")
        self.assertIn("mkdir -p '$OwnPrivateDataRoot'", ps)

    def test_own_private_write_keeps_strict_assertions_on_retry(self) -> None:
        # 重试只重建夹具并重启应用，断言集合必须与首次一致，不得放宽或跳过落点校验。
        bash = section(self.bash, "run_own_private_directories_scenario() {", "run_any_path_mapping_scenario() {")
        self.assertIn("run_own_private_write_case", bash)
        retry = section(self.bash, "run_own_private_write_case() {", "run_any_path_mapping_scenario() {")
        for token in ("run_write_case", "check_own_private_real_landing", "check_file_missing", "own_private_write_retry", "clean_targets"):
            self.assertIn(token, retry)
        self.assertIn("export -f run_own_private_directories_scenario run_own_private_write_case", self.bash)
        ps = section(self.powershell, "function Invoke-OwnPrivateWriteCase", "function Invoke-OwnPrivateDirectoriesScenario")
        for token in ("Invoke-WriteCase", "Require-OwnPrivateRealLanding", "Require-Missing", "own_private_write_retry", "Clear-Targets"):
            self.assertIn(token, ps)
        ps_scenario = section(self.powershell, "function Invoke-OwnPrivateDirectoriesScenario", "function Invoke-AnyPathMappingScenario")
        self.assertIn("Invoke-OwnPrivateWriteCase", ps_scenario)

    def test_own_private_real_landing_accepts_version_specific_volume(self) -> None:
        # app-specific 存储在部分版本是独立卷（Android 13 的 Android/data|obb），此时可见路径
        # 与 /data/media/0 下的同名路径是两份目录；断言只接受二者之一，且沙盒必须为空。
        landing = section(self.bash, "check_own_private_real_landing() {", "run_rule_sandbox_scenario() {")
        self.assertIn("test -f '$visible_path'", landing)
        self.assertIn("test -f '$backend_path'", landing)
        self.assertLess(landing.index("test -f '$visible_path'"), landing.index("test -f '$backend_path'"))
        self.assertIn("return 1", landing)
        self.assertIn("check_own_private_real_landing", self.big_bash_export_line())
        ps_landing = section(self.powershell, "function Require-OwnPrivateRealLanding", "function Test-PublicDirectoryOwner")
        self.assertIn("test -f '$VisiblePath'", ps_landing)
        self.assertIn("test -f '$BackendPath'", ps_landing)
        self.assertLess(ps_landing.index("test -f '$VisiblePath'"), ps_landing.index("test -f '$BackendPath'"))
        ps_case = section(self.powershell, "function Invoke-OwnPrivateWriteCase", "function Invoke-OwnPrivateDirectoriesScenario")
        self.assertIn("Require-OwnPrivateRealLanding", ps_case)

    def test_own_private_visible_fixture_creation_reports_failure(self) -> None:
        # 可见路径是自有私有目录的权威落点；预置失败必须显式上报，否则症状会退化成
        # 应用侧 file_write 的裸 ENOENT（场景 34 own-data 曾如此）。
        bash = self.bash.split("clean_targets() {", 1)[1].split("\n}", 1)[0]
        self.assertIn("if ! adb_su \"mkdir -p '${OWN_PRIVATE_DATA_ROOT}'", bash)
        self.assertNotIn("mkdir -p '${OWN_PRIVATE_DATA_ROOT}' '${OWN_PRIVATE_MEDIA_ROOT}' '${OWN_PRIVATE_OBB_ROOT}' 2>/dev/null", bash)
        self.assertIn("自有目录可见路径预置失败", bash)
        ps = section(self.powershell, "function Clear-Targets", "function Remove-TestTargetArtifacts")
        self.assertIn("Add-ClearTargetsCommand \"mkdir -p '$OwnPrivateDataRoot'", ps)
        self.assertIn("cleanup_tolerated reason=own_dir_fuse", ps)
        self.assertIn("自有目录可见路径预置失败", ps)

    def test_own_private_fixture_ownership_normalized(self) -> None:
        # Android 13 上应用的自有私有目录视图经系统 FUSE 锚点恢复，MediaProvider 按属主
        # 过滤目录项；root 预置的夹具必须按应用属主修正，否则对应用不可见（写入 ENOENT）。
        # 两个运行器都必须把后端拷贝与可见路径两份夹具统一 chown 成应用 uid。
        bash_fix = self.bash.split("fix_own_private_fixture_permissions() {", 1)[1].split("\n}", 1)[0]
        for token in ("test_app_uid", "chown -R", "BACKEND_OWN_PRIVATE_DATA_ROOT", "OWN_PRIVATE_DATA_ROOT", "2771"):
            self.assertIn(token, bash_fix)
        bash_targets = self.bash.split("clean_targets() {", 1)[1].split("\n}", 1)[0]
        self.assertIn("fix_own_private_fixture_permissions", bash_targets)
        self.assertIn("fix_own_private_fixture_permissions", self.big_bash_export_line())
        ps_fix = section(self.powershell, "function Fix-OwnPrivateFixturePermissions", "function Clear-Targets")
        for token in ("Test-AppUid", "chown -R", "$BackendOwnPrivateDataRoot", "$OwnPrivateDataRoot", "2771"):
            self.assertIn(token, ps_fix)
        ps_targets = section(self.powershell, "function Clear-Targets", "function Remove-TestTargetArtifacts")
        self.assertIn("Fix-OwnPrivateFixturePermissions", ps_targets)

    def test_shared_fixture_ownership_normalized(self) -> None:
        # root shell 创建的公共目录必须保留 media_rw 属主，应用的 emulated-storage 视图才能遍历。
        bash_fix = section(self.bash, "fix_shared_fixture_permissions() {", "adb_root() {")
        self.assertIn("chown -R 1023:1023", bash_fix)
        self.assertIn("$BACKEND_FIXTURE_PATHS", bash_fix)
        bash_targets = self.bash.split("clean_targets() {", 1)[1].split("\n}", 1)[0]
        self.assertIn("fix_shared_fixture_permissions", bash_targets)
        ps_fix = section(self.powershell, "function Fix-SharedFixturePermissions", "function Assert-FixtureRootsEmpty")
        self.assertIn("chown -R 1023:1023", ps_fix)
        self.assertIn("$script:PublicFixturePaths[$BackendRoot]", ps_fix)
        self.assertIn("$script:PublicFixturePaths[$RealRoot]", ps_fix)
        ps_targets = section(self.powershell, "function Clear-Targets", "function Remove-TestTargetArtifacts")
        self.assertIn("Fix-SharedFixturePermissions", ps_targets)
        self.assertIn("Fix-SharedFixturePermissions", self.powershell[self.powershell.index("function Invoke-Scenario"):])

    def test_backend_view_invalidation_covers_rule_fixture_aliases(self) -> None:
        bash_invalidation = section(self.bash, "invalidate_backend_fixture_view() {", "clean_targets() {")
        self.assertIn("$BACKEND_FIXTURE_PATHS", bash_invalidation)
        self.assertIn("$script:PublicFixturePaths[$RealRoot]", self.powershell)
        fixtures = read(".github/tests/public-fixture-directories.txt").splitlines()
        self.assertIn("SrtRuleSandbox", fixtures)
        self.assertIn("DCIM/SrtRuleSibling", fixtures)

    def test_fixture_operations_bypass_app_visible_view(self) -> None:
        # /storage/emulated/0 是应用视图，刚应用的只读/映射配置会覆盖夹具父目录，root shell
        # 从该视图 mkdir 会被 EPERM 拒绝（Android 17 场景 17）。clean_targets 内的夹具操作
        # 必须整体改走原始后端路径；但共享探针的 FUSE 失效清理必须仍在可见路径上先行，
        # 否则底层删除不会通知系统 FUSE 失效其 inode 缓存（与 PowerShell 侧语义一致）。
        bash = self.bash.split("clean_targets() {", 1)[1].split("\n}", 1)[0]
        self.assertIn('local REAL_ROOT="${BACKEND_ROOT}"', bash)
        self.assertLess(bash.index("rm -f '${REAL_ROOT}/Download/SrtProbe/$TEST_FILE'"),
                        bash.index('local REAL_ROOT="${BACKEND_ROOT}"'))
        self.assertLess(bash.index('local REAL_ROOT="${BACKEND_ROOT}"'),
                        bash.index("mkdir -p '${REAL_ROOT}/Download/SrtProbe'"))

    def test_own_private_diagnostics_is_exported_and_wired(self) -> None:
        self.assertIn("capture_own_private_diagnostics", self.big_bash_export_line())
        self.assertIn("capture_own_private_diagnostics || true", self.bash)

    def big_bash_export_line(self) -> str:
        # 文件里有多条 export -f；场景函数集中导出的是以 detect_adb_root_mode 开头的大列表。
        for line in self.bash.splitlines():
            if line.startswith("export -f detect_adb_root_mode"):
                return line
        self.fail("big export -f list not found")
        return ""

    def test_run_scenario_calls_only_exported_functions(self) -> None:
        """场景进程会触达的脚本函数都必须先 export -f。

        子 shell 只继承显式导出的函数；漏掉一个会使对应路径调用失败，而且**症状极其隐蔽**：
        调用点被当成外部命令，shell 打一行 `command not found` 就继续往下跑，断言从未真正
        执行过（真机 2026-11-12：新加的 `require_own_private_system_view_identity` 漏了导出，
        场景 34 在 A15 上以 `environment: line 23: ...: command not found` 失败）。

        判据取**传递闭包**而非只扫 `run_scenario` 那一段：场景主体在 `run_scenario` 里，
        但它调用到的场景函数（如 `run_own_private_directories_scenario`）定义在别处、也会
        在子 shell 里执行，它们的调用同样受导出约束。此前的实现只扫 `run_scenario` 段与
        `clean_targets`，段外函数的漏导出检不出来。
        """
        # 函数体表：名字 -> 源码片段（以顶层 `名字() {` 起，到下一个顶层定义前止）。
        definitions = list(re.finditer(r"(?m)^([a-z_][a-z0-9_]*)\(\) \{", self.bash))
        bodies: dict[str, str] = {}
        for index, match in enumerate(definitions):
            start = match.end()
            end = definitions[index + 1].start() if index + 1 < len(definitions) else len(self.bash)
            bodies[match.group(1)] = self.bash[start:end]
        defined = set(bodies)

        exported: set[str] = set()
        for line in self.bash.splitlines():
            if line.startswith("export -f "):
                exported.update(line[len("export -f ") :].split())

        # 从场景入口出发做可达性遍历：只沿**已导出**函数继续下钻（未导出的函数在子 shell 里
        # 根本不存在，其内部调用无从谈起，必须先把自身报出来）。
        reachable = {"run_scenario", "clean_targets"}
        pending = list(reachable)
        while pending:
            current = pending.pop()
            body = bodies.get(current)
            if body is None:
                continue
            for name in defined:
                if name in reachable:
                    continue
                if re.search(rf"(?<![\w-]){re.escape(name)}(?![\w-])", body):
                    reachable.add(name)
                    pending.append(name)

        missing = sorted(name for name in reachable if name != "run_scenario" and name not in exported)
        self.assertEqual([], missing, f"场景进程会调用但未 export -f 的函数：{missing}")

    def test_shared_probe_invalidation_precedes_backend_cleanup(self) -> None:
        # 前序场景已查询过的文件应经系统 FUSE 删除，不能仅修改底层文件系统。
        ps = section(self.powershell, "function Clear-Targets", "function Remove-TestTargetArtifacts")
        self.assertLess(ps.index("rm -f '$RealRoot/Download/SrtProbe/$TestFile'"),
                        ps.index("rm -rf '$BackendRoot/Download/SrtProbe'"))
        bash = self.bash.split("clean_targets() {", 1)[1].split("\n}", 1)[0]
        self.assertIn("rm -f '${REAL_ROOT}/Download/SrtProbe/$TEST_FILE'", bash)
        self.assertLess(bash.index("rm -f '${REAL_ROOT}/Download/SrtProbe/$TEST_FILE'"),
                        bash.index("rm -rf '${REAL_ROOT}/Download/SrtProbe'"))

    def test_fixture_directory_removal_stays_on_visible_view(self) -> None:
        # 夹具目录的删除必须留在**可见路径**上，且先于 REAL_ROOT 切到后端。
        #
        # 只删探针文件不够：模块对重定向目录的 unlink 返回 EDOM（`rm: ...: Math result
        # not representable`），该次删除不生效；目录级 `rm -rf` 才会让模块丢弃该目录项、
        # 使后续 lookup 不再命中残留。若把这条目录删除一并改走后端，前序场景写入可见
        # SrtProbe 的探针会一路存活到后续场景的控制组，被 `file_unexpected` 判失败
        # （Android 17 场景 20 `mount-ns-control-real`，残留 mtime 早于该场景十余分钟）。
        #
        # 反向证据：run `35128270269`（公开 `3565c0f4`）此处两条都在可见路径，整轮 EDOM
        # 仅 2 次、场景 20 通过；run `35238174287`（公开 `36abe4b0`）只剩文件级一条，
        # 整轮 EDOM 14 次、场景 20 失败。
        bash = self.bash.split("clean_targets() {", 1)[1].split("\n}", 1)[0]
        switch = bash.index('local REAL_ROOT="${BACKEND_ROOT}"')
        visible_dirs = bash.index("rm -rf '${REAL_ROOT}/Download/SrtProbe'")
        # 目录级删除必须存在，且必须排在 local REAL_ROOT 覆盖之前（此时 REAL_ROOT 是可见路径）。
        self.assertLess(visible_dirs, switch)
        # 覆盖范围不能靠硬编码清单：可见语句删掉的每个目录，都必须同样出现在切换后的
        # 删除语句集合里。两处都写作 `${REAL_ROOT}/...`（切换后 REAL_ROOT 即后端根），
        # 因此只要后端补了新夹具目录而被漏在可见分支，本守卫就会报出缺失项 —— 正是
        # 「只删 SrtProbe 而漏掉别名目录」这一静默缺口的拦截点。
        visible_targets = self.removal_targets(self.line_with(bash[:switch], "rm -rf '${REAL_ROOT}/Download/SrtProbe'"))
        backend_targets = self.removal_targets(bash[switch:])
        self.assertGreaterEqual(len(visible_targets), 8)
        self.assertEqual(
            sorted(visible_targets - backend_targets),
            [],
            "可见路径删除的目录必须同时出现在后端删除语句中",
        )
        # 后端路径的目录删除仍须保留（确定性落点由它保证），只是排在切换之后。
        self.assertLess(switch, bash.index("rm -rf '${REAL_ROOT}/Download/SrtProbe", switch))

        ps = section(self.powershell, "function Clear-Targets", "function Remove-TestTargetArtifacts")
        self.assertLess(ps.index("rm -rf '$RealRoot/Download/SrtProbe'"),
                        ps.index("rm -rf '$BackendRoot/Download/SrtProbe'"))
        visible_ps = self.removal_targets(self.line_with(ps, "rm -rf '$RealRoot/Download/SrtProbe'"), "$RealRoot")
        backend_ps = self.removal_targets(ps, "$BackendRoot")
        self.assertGreaterEqual(len(visible_ps), 8)
        self.assertEqual(sorted(visible_ps - backend_ps), [],
                         "可见路径删除的目录必须同时出现在后端删除语句中")

    @staticmethod
    def line_with(text: str, needle: str) -> str:
        # 取含指定片段的**单行**：两处对应语句各自成行，避免把同函数内其它删除语句混入比对。
        for line in text.splitlines():
            if needle in line:
                return line
        raise AssertionError("line containing %r not found" % needle)

    @staticmethod
    def removal_targets(text: str, prefix: str = "${REAL_ROOT}") -> set:
        # 收集 `rm -rf '<prefix>/X' ...` 语句里的目录目标。可见分支只传单行、后端分支传
        # 整段，两种用法都能正确取集合；`find ... -delete` 的目标不以 rm -rf 开头，不会误收。
        targets: set = set()
        for group in re.findall(r"rm -rf((?:\s+'[^']+')+)", text):
            targets.update(re.findall(r"'" + re.escape(prefix) + r"/([A-Za-z0-9_./-]+)'", group))
        return targets

    def test_alias_fixture_cleanup_uses_the_created_row(self) -> None:
        for source in (self.bash, self.powershell):
            self.assertNotRegex(source, r"(?:content delete|content query).*srt_qq_alias_existing")
        fixtures = read(".github/tests/public-fixture-files.txt").splitlines()
        self.assertIn("Download/QQ/srt_qq_alias_existing.bin", fixtures)

    def test_bash_case_patterns_use_posix_single_backslash(self) -> None:
        # 单引号不会折叠反斜杠，`\\[` 会原样传给 grep；ubuntu-latest 的 GNU grep 3.11 按
        # POSIX BRE 解析后不再匹配字面 `[`，断言会静默失配（场景 36 曾因此在 PASS 之后判失败）。
        patterns = re.findall(
            r"""run_service_case\s+"[^"]*"\s+"[^"]*"\s+"[^"]*"\s+'([^']*)'""",
            self.bash,
        )
        self.assertTrue(patterns)
        for pattern in patterns:
            self.assertNotIn("\\\\", pattern)

    def test_config_apply_wait_is_bounded_by_line_watermark(self) -> None:
        # daemon 输出 reload 标记后会立刻跟进大批挂载日志，固定尾部行数窗口会被冲出（场景 22
        # 应用超时），等待必须以行水位为界，并由记录水位、重写配置的辅助函数统一调用。
        body = section(self.bash, "wait_config_applied() {", "\nservice_case_timeout_seconds() {")
        self.assertIn("tail -n +$((watermark + 1))", body)
        self.assertNotIn("tail -240", body)
        self.assertIn("wc -l < '$LOG_PATH'", body)
        self.assertIn('write_config "$APP_CONFIG_CONTENT"', body)
        self.assertEqual(self.bash.count('wait_config_applied "'), 1)

    def test_mount_probe_refreshes_pid_inside_bounded_poll(self) -> None:
        ps = section(self.powershell, "function Test-FuseMountActive", "function Test-ScopedFuseDaemonStarted")
        self.assertLess(ps.index("for ($i = 0; $i -lt 20; $i++)"), ps.index("$appPid = Get-AppPid"))
        self.assertIn("/proc/$appPid/mountinfo", ps)
        self.assertNotIn("Restart-App", ps)
        bash = section(self.bash, "check_fuse_mount_active() {", "check_scoped_fuse_daemon_started() {")
        self.assertLess(bash.index("for _ in $(seq 1 20)"), bash.index('pid="$(app_pid)"'))
        self.assertIn("/proc/${pid}/mountinfo", bash)
        self.assertNotIn("start_app", bash)

    def test_device_lock_precedes_backup_and_outlives_cleanup(self) -> None:
        # 两种运行器使用同一个设备锁，抢锁失败的实例不得恢复别人的配置。
        lock_path = "/data/local/tmp/srx-test-flow.lock"
        self.assertIn(lock_path, self.powershell)
        self.assertIn(lock_path, self.bash)
        ps_start = self.powershell[self.powershell.index("$script:ExitCode = 0") :]
        self.assertLess(ps_start.index("Enter-DeviceRunLock"),
                        ps_start.index("Grant-TestAppStoragePermissions"))
        self.assertLess(ps_start.index("Grant-TestAppStoragePermissions"),
                        ps_start.index("Get-ConfigBackup"))
        # 清理、权限恢复、放锁和 ADB 会话关闭必须保持这个顺序。
        ps_finish = ps_start[ps_start.index("} finally {") :]
        self.assertLess(ps_finish.index("Invoke-TestArtifactCleanup"),
                        ps_finish.index('scenario-permission-state.py\" restore'))
        self.assertLess(ps_finish.index('scenario-permission-state.py\" restore'),
                        ps_finish.index("Exit-DeviceRunLock"))
        self.assertLess(ps_finish.index("Exit-DeviceRunLock"),
                        ps_finish.index("Stop-AdbSessionProcess"))
        bash_start = self.bash[self.bash.index("trap finish_test_run EXIT") :]
        self.assertLess(bash_start.index("acquire_device_run_lock"),
                        bash_start.index("/grant-storage-test-permissions.sh"))
        self.assertLess(bash_start.index("/grant-storage-test-permissions.sh"),
                        bash_start.index("read_config_backup"))
        finish = section(self.bash, "finish_test_run() {", "cleanup_done=0")
        self.assertIn('if [ "$device_run_lock_held" -eq 1 ]', finish)
        self.assertLess(finish.index("cleanup_test_artifacts"), finish.index("release_device_run_lock"))
        self.assertIn('exit "$status"', finish)

    def test_manifest_is_contiguous_and_unique(self) -> None:
        self.assertEqual(list(range(1, max(self.ids) + 1)), self.ids)
        self.assertEqual(len(self.ids), len(set(self.ids)))

    def test_powershell_function_names_are_unique(self) -> None:
        names = re.findall(r"(?m)^function\s+([a-z_]\w*)\b", self.powershell)
        duplicates = sorted(name for name, count in Counter(n.casefold() for n in names).items() if count > 1)
        self.assertEqual([], duplicates, "PowerShell later definitions silently shadow earlier functions")

    def test_powershell_device_probes_keep_the_selected_serial(self) -> None:
        """后台/直接 ADB 探针不得绕过 runner 的显式设备选择。"""
        self.assertIn(
            'Start-Process -FilePath "adb" -ArgumentList @("-s", $Serial, "shell",',
            self.powershell,
        )
        self.assertIn(
            'Invoke-AdbWithTimeout -Arguments @("shell", "sleep $delay; exec mkdir',
            self.powershell,
        )
        self.assertNotIn(
            'Start-Process -FilePath "adb" -ArgumentList @("shell",',
            self.powershell,
        )
        self.assertNotIn(
            '& adb shell "sleep $delay; exec mkdir',
            self.powershell,
        )

    def test_powershell_backend_config_uses_requested_mode(self) -> None:
        body = section(
            self.powershell,
            "function Get-TestGlobalConfig",
            "function Set-BackendConfig",
        )
        self.assertIn('"storage_backend_mode":"\' + $StorageBackendMode + \'"', body)
        self.assertNotIn('"storage_backend_mode":"auto"', body)

        bash_body = section(self.bash, "test_global_config() {", "set_backend_config() {")
        self.assertIn('"storage_backend_mode":"%s"', bash_body)
        self.assertNotIn('"storage_backend_mode":"auto"', bash_body)

    def test_both_runners_cover_every_config_and_title(self) -> None:
        bash_config = section(self.bash, "apply_config()", "target_path()")
        ps_config = section(self.powershell, "function Apply-ScenarioConfig", "function Clear-Results")
        bash_titles = section(self.bash, "scenario_title()", "clean_targets()")
        ps_titles = section(self.powershell, "function Get-ScenarioTitle", "function Invoke-WriteCase")

        bash_config_ids = [
            int(value)
            for group in re.findall(r"(?m)^\s{4}([0-9|]+)\)", bash_config)
            for value in group.split("|")
        ]
        ps_config_ids = [
            int(value)
            for label in re.findall(
                r"(?m)^\s{8}((?:[0-9|, ]+)|(?:\{\s*\$_\s+-in\s+@\([^)]+\)\s*\}))\s*\{",
                ps_config,
            )
            for value in powershell_case_values(label)
        ]
        self.assertEqual(self.ids, sorted(bash_config_ids))
        self.assertEqual(self.ids, sorted(ps_config_ids))
        self.assertEqual(len(self.ids), len(set(bash_config_ids)))
        self.assertEqual(len(self.ids), len(set(ps_config_ids)))
        for item in self.scenarios:
            self.assertIn(f'{item["id"]}) echo "{item["bash_title"]}"', bash_titles)
            self.assertIn(f'{item["id"]} {{ "{item["powershell_title"]}" }}', ps_titles)

    def test_auto_backend_config_is_used_by_all_runner_switches(self) -> None:
        bash_config = section(self.bash, "apply_config()", "target_path()")
        ps_config = section(self.powershell, "function Apply-ScenarioConfig", "function Clear-Results")
        for item in self.scenarios:
            scenario_id = item["id"]
            bash_block = next(
                (
                    match
                    for match in re.finditer(
                        r"(?ms)^\s{4}([0-9|]+)\)\n(.*?)(?=^\s{4}(?:[0-9|]+|\*)\))",
                        bash_config,
                    )
                    if str(scenario_id) in match.group(1).split("|")
                ),
                None,
            )
            ps_block = next(
                (
                    match
                    for match in re.finditer(
                        r"(?ms)^\s{8}((?:[0-9|, ]+)|(?:\{\s*\$_\s+-in\s+@\([^)]+\)\s*\}))\s*\{(.*?)(?=^\s{8}(?:[0-9|, ]+|\{\s*\$_\s+-in\s+@\([^)]+\)\s*\}|default)\s*\{)",
                        ps_config,
                    )
                    if str(scenario_id) in powershell_case_values(match.group(1))
                ),
                None,
            )
            self.assertIsNotNone(bash_block, scenario_id)
            self.assertIsNotNone(ps_block, scenario_id)
            bash_text = bash_block.group(2)
            ps_text = ps_block.group(2)
            mode = item["config_mode"]
            self.assertNotIn("enable_fuse_daemon_config", bash_text)
            self.assertNotIn("Enable-FuseDaemonConfig", ps_text)
            self.assertNotIn("use_mount_namespace_fallback_config", bash_text)
            self.assertNotIn("Use-MountNamespaceFallbackConfig", ps_text)
            if mode.startswith("monitor_"):
                self.assertIn("FileMonitorEnabled $true", ps_text)
                self.assertIn("set_backend_config auto", self.bash)

    def test_workflows_run_manifest_scenarios(self) -> None:
        # Release 始终全量：硬编码 SRT_SCENARIOS: "all"，不得被单场景标记收窄。
        release_values = re.findall(
            r'SRT_SCENARIOS:\s*"([^"]+)"', read(".github/workflows/release.yml")
        )
        self.assertTrue(release_values, ".github/workflows/release.yml")
        self.assertTrue(
            all(value == "all" for value in release_values),
            ".github/workflows/release.yml",
        )

        # CI 的范围由 prepare outputs 统一决定，不得在 job 内硬编码全量，
        # 也不得再用 dispatch/commit 标记就地二次解析（避免与 prepare 双源头）。
        ci = read(".github/workflows/ci.yml")
        self.assertIn("SRT_SCENARIOS: ${{ needs.prepare.outputs.scenarios }}", ci)
        self.assertNotIn("SRT_SCENARIOS_OVERRIDE:", ci)
        self.assertNotIn("SRT_COMMIT_MESSAGE:", ci)

        any_path_workflow = ROOT / ".github/workflows/ci-any-path.yml"
        if any_path_workflow.exists():
            any_path_values = re.findall(
                r'SRT_SCENARIOS:\s*"([^"]+)"', read(".github/workflows/ci-any-path.yml")
            )
            self.assertTrue(any_path_values)
            self.assertTrue(all(value == "all" for value in any_path_values))

    def test_ci_limited_scope_publishes_nothing_and_uses_prepare_outputs(self) -> None:
        # 「单场景」标记或 dispatch 收窄范围时，CI 只跑指定场景所需构建+测试+门禁，
        # 不发布 CI 资产、不更新 update.json、不额外触发全量 CI。范围与发布开关来自
        # prepare 的 outputs，下游统一引用，避免与 job 内就地解析双源头。
        ci = read(".github/workflows/ci.yml")
        prepare = section(ci, "  prepare:", "  init-ci-release:")
        self.assertIn("parse_scenario_scope.py", prepare)
        self.assertIn("scenarios: ${{ steps.scope.outputs.scenarios }}", prepare)
        self.assertIn("publish_ci: ${{ steps.scope.outputs.publish_ci }}", prepare)

        # 发布相关 job 在范围受限时整体跳过（publish_ci=false）。
        self.assertIn(
            "if: github.event_name == 'push' && !contains(github.event.head_commit.message, '仅验证CI') && needs.prepare.outputs.publish_ci == 'true'",
            ci,
        )
        # update-manifest 必须带 always()：它的依赖链经过 module，单侧发布时 module 被跳过，
        # 跳过会沿依赖链传播——历史上 8 次单侧发布的 update.json 全部没更新，用户端的
        # 「检查更新」因此永远看不到只改一侧的那次发布。
        self.assertIn(
            "if: always() && github.event_name == 'push' && needs.prepare.result == 'success' "
            "&& needs.create-ci-release.result == 'success' "
            "&& needs.prepare.outputs.publish_ci == 'true'",
            ci,
        )

        # module/app 构建 job 在受限范围时跳过（仅保留测试流所需的 test-flow-build）。
        module = section(ci, "  module:", "  app:")
        app = section(ci, "  app:", "  test-flow-build:")
        self.assertIn("needs.prepare.outputs.publish_ci == 'true'", module)
        self.assertIn("needs.prepare.outputs.publish_ci == 'true'", app)

        # 失败清理只在本就发布时才尝试删除草稿 Release。
        self.assertIn("PUBLISH_CI: ${{ needs.prepare.outputs.publish_ci }}", ci)

    def test_ci_release_title_uses_resolved_component_versions(self) -> None:
        # 单侧发布时另一侧沿用上一版构件：标题若写「CI Build <检测版本>」就会出现
        # 「标题说 ci.11、模块资产其实是 ci.10」的错位。标题统一由 release_title.py
        # 从已解析的资产名算出，create-ci-release 发布时设置、update-manifest 沿用。
        ci = read(".github/workflows/ci.yml")
        self.assertNotIn('--title "CI Build', ci)
        self.assertIn("python .github/scripts/release_title.py", ci)
        self.assertIn('--title "${{ steps.title.outputs.release_title }}"', ci)
        self.assertIn('--title "${{ needs.create-ci-release.outputs.release_title }}"', ci)
        self.assertIn("release_title: ${{ steps.title.outputs.release_title }}", ci)

    def test_ci_release_tag_is_stable_across_rerun_attempts(self) -> None:
        # 失败任务重跑会让 github.run_attempt 递增，而 init-ci-release（唯一创建
        # 草稿 Release 的 job）首轮已成功、重跑时不执行：标签一旦掺入 attempt，
        # 重跑后的发布环节就按新标签查不到草稿，报 release not found（run
        # 40331496700 实证：attempt 1 建 `-1`，重跑 attempt 2 找 `-2` 直接失败）。
        # 标签只按 run_id 生成，五处引用必须一致；重跑命中已有草稿时复用不重建。
        ci = read(".github/workflows/ci.yml")
        self.assertNotIn("github.run_attempt", ci)
        self.assertNotIn("GITHUB_RUN_ATTEMPT", ci)
        self.assertEqual(ci.count("CI_TAG: ci-build-${{ github.run_id }}"), 5)
        init = section(ci, "  init-ci-release:", "  module:")
        self.assertIn('if gh release view "$CI_TAG"', init)
        self.assertIn("draft CI release already exists", init)

    def test_ci_failed_draft_release_survives_for_rerun(self) -> None:
        # 草稿 Release 是 module/app 构建产物的唯一副本。此前失败清理会直接删掉
        # 本轮草稿，导致「只重跑失败任务」时既没有标签、也没有资产，发布永远补
        # 不回来（run 40331496700）。清理逻辑已下沉到 prune_ci_drafts.py：本轮
        # 草稿永不删除；发布成功时才按「被本轮取代」立即清理其它轮次，未发布时
        # 只清理超过 24 小时续发窗口的草稿（单轮 CI 最长 2 小时，不会误删在跑的）。
        ci = read(".github/workflows/ci.yml")
        cleanup = section(ci, "  cleanup-build-artifacts:", "  update-manifest:")
        self.assertNotIn('gh release delete "$CI_TAG"', cleanup)
        self.assertIn("prune_ci_drafts.py", cleanup)
        self.assertIn('--current-tag "$CI_TAG"', cleanup)
        self.assertIn('--current-run-created "$run_created"', cleanup)
        # 清理逻辑在仓库脚本里，必须先 checkout，否则 cleanup 直接 command not found。
        self.assertIn("actions/checkout@v5", cleanup)
        # 只有发布环节成功才允许「已被本轮取代」的立即清理；失败轮一律走时间窗口。
        self.assertIn("PUBLISHED: ${{ needs.create-ci-release.result == 'success'", cleanup)
        self.assertIn('if [ "$PUBLISHED" = "true" ]', cleanup)

        # 发布前只校验资产，不再要求草稿态：完整重跑时上一轮可能已经发布过，
        # 此时 `gh release edit --draft=false` 是幂等的。
        release = section(ci, "  create-ci-release:", "  cleanup-build-artifacts:")
        self.assertNotIn("--json isDraft", release)
        # 资产名由 release_assets.py 按各自版本算好（未重编的一侧还会被复制进来），
        # 工作流只消费解析结果并逐个校验；不再在 YAML 里手工拼文件名。
        self.assertIn("release_assets.py", release)
        self.assertIn("APP_ASSET: ${{ steps.assets.outputs.app_asset }}", release)
        self.assertIn("MODULE_ASSET: ${{ steps.assets.outputs.module_asset }}", release)
        self.assertIn('grep -Fx "$name" release-assets.txt', release)

        # app job 的 VERSION 必须是 App 自己的版本，否则 APK 的 versionName 会退回模块 semver。
        app_job = section(ci, "  app:", "  test-flow-build:")
        self.assertIn("VERSION: ${{ needs.prepare.outputs.app_version }}", app_job)
        self.assertIn("storage-redirect-x-manager-v${VERSION}.apk", app_job)

        # 正式发布的 app job：Gradle 读 App 版本，Release tag 必须用发布版本，不能共用 VERSION。
        release_ci = section(read(".github/workflows/release.yml"), "  app:", "  test-flow-build:")
        self.assertIn("RELEASE_VERSION: ${{ needs.prepare.outputs.version }}", release_ci)
        self.assertNotIn('"v${VERSION}"', release_ci)

    def test_ci_release_carries_the_unchanged_component(self) -> None:
        # 单侧发布时另一侧没有新构件：发布 job 必须把上一版里那个构件复制进本轮发布，
        # 否则用户跨版本升级时点「查看更新」只会看到一个文件。
        ci = read(".github/workflows/ci.yml")
        release = section(ci, "  create-ci-release:", "  cleanup-build-artifacts:")
        self.assertIn("release_assets.py", release)
        self.assertIn('--app-changed "$APP_CHANGED"', release)
        self.assertIn('--module-changed "$MODULE_CHANGED"', release)
        self.assertIn("app_asset: ${{ steps.assets.outputs.app_asset }}", release)
        self.assertIn("module_asset: ${{ steps.assets.outputs.module_asset }}", release)

        manifest_job = ci.split("  update-manifest:")[1]
        self.assertIn("APP_ASSET: ${{ needs.create-ci-release.outputs.app_asset }}", manifest_job)
        self.assertIn(
            "MODULE_ASSET: ${{ needs.create-ci-release.outputs.module_asset }}", manifest_job
        )
        # 资产名只能来自发布 job，不能在这里又按 changed 重新拼一遍。
        self.assertNotIn('APP_ASSET="storage-redirect-x-manager-v${APP_VERSION}.apk"', manifest_job)

    def test_ci_test_flow_step_timeout_follows_scenario_scope(self) -> None:
        # 模拟器异常时编排脚本可能停在场景脚本之前的准备阶段，脚本内看门狗覆盖
        # 不到；写死的 job 级 45/50 分钟又比 40 场景的看门狗（75 分钟）还小，
        # 结果看门狗永不触发、永远被 job 硬杀（run 40272962460 五个版本同时被
        # 拖住 33 分钟、取消请求也不立即生效）。步骤级与 job 级超时必须都由
        # prepare 按场景数自适应产出，且 job 严格大于 step，场景增加时自动跟上。
        ci = read(".github/workflows/ci.yml")
        release = read(".github/workflows/release.yml")
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            source = read(workflow)
            self.assertIn(
                "timeout-minutes: ${{ fromJSON(needs.prepare.outputs.test_flow_timeout_minutes) }}",
                source,
                workflow,
            )
            self.assertIn(
                "timeout-minutes: ${{ fromJSON(needs.prepare.outputs.test_flow_job_timeout_minutes) }}",
                source,
                workflow,
            )
            # 矩阵不得再写死 job 级超时，否则会盖住自适应预算。
            parsed = yaml.safe_load(source)["jobs"]
            for entry in parsed["test-flow"]["strategy"]["matrix"]["android"]:
                self.assertNotIn("timeout_minutes", entry, workflow)
        prepare = section(ci, "  prepare:", "  init-ci-release:")
        self.assertIn(
            "test_flow_timeout_minutes: ${{ steps.scope.outputs.test_flow_timeout_minutes }}",
            prepare,
        )
        self.assertIn(
            "test_flow_job_timeout_minutes: ${{ steps.scope.outputs.test_flow_job_timeout_minutes }}",
            prepare,
        )
        self.assertIn("test_flow_job_timeout_minutes", release)
        scope = read(".github/scripts/parse_scenario_scope.py")
        self.assertIn("test_flow_timeout_minutes", scope)
        self.assertIn("_test_flow_timeout_minutes", scope)
        self.assertIn("_test_flow_job_timeout_minutes", scope)

    def test_setup_phase_budget_covers_pre_scenario_hangs(self) -> None:
        # 「还没开跑就卡住」发生在场景循环之前（设备健康检查、模块安装、包服务
        # 恢复），层叠的场景看门狗覆盖不到，只能靠独立的基础设置预算兜底；
        # 没有这道预算就只能等 step/job 级超时硬杀，拿不到 preflight 快照。
        flow = read(".github/tests/run-android-test-flow.sh")
        self.assertIn("SETUP_BUDGET_SECONDS=", flow)
        self.assertIn("run_setup_phase()", flow)
        # 非整数（如 15m）会让算术展开报 "arithmetic expression" 这种看不出根因的
        # 错误，必须有显式校验并给出可读信息。
        self.assertIn("*[!0-9]*)", flow)
        self.assertIn("SETUP_BUDGET_SECONDS 必须是非负整数秒", flow)
        # 模块安装必须以基础设置预算包裹，它是这段里最容易无限阻塞的一步。
        self.assertIn('run_setup_phase "模块安装"', flow)
        # timeout 超时回 124，--kill-after 升级 SIGKILL 时回 137（实测确认）；
        # 只认 124 会把「卡死」误报成「阶段失败」，两个码都必须判成超时。
        self.assertIn('[ "$code" -eq 124 ] || [ "$code" -eq 137 ]', flow)
        # 各等待函数自己的固定上限必须被压到基础设置预算内，否则预算只是「边界处
        # 检查」，wait_for_adb_ready(300s)/wait_for_emulated_storage(180s) 仍能在
        # 预算用尽后继续跑，把「15 分钟内判定」拖成 20 分钟。
        self.assertIn("setup_bounded_seconds()", flow)
        self.assertIn("$(setup_bounded_seconds 300)", flow)
        self.assertIn('setup_bounded_seconds "${1:-120}"', flow)
        # 预算把等待裁到 0 秒 ≠ 设备真不可用：三处设备等待的失败归因必须区分，
        # 否则排查会照着设备方向走错路（实测预算归零时原本只报「设备未进入可用状态」）。
        self.assertIn("report_device_wait_failure()", flow)
        self.assertIn("期间已用尽 ${SETUP_BUDGET_SECONDS}s 预算", flow)
        # A17 分片有意不上传诊断资产（ci.yml 的 `matrix.android.version != 17`），
        # preflight 快照必须同时打到 step 日志，否则那一版失败时看不到任何现场。
        self.assertIn('cat "$PREFLIGHT_DIAGNOSTICS" >&2', flow)
        for call in (
            'report_device_wait_failure "等待设备就绪"',
            'report_device_wait_failure "模拟器重启恢复"',
            'report_device_wait_failure "模块重启后等待设备恢复"',
        ):
            self.assertIn(call, flow)
        # 预算耗尽的判定必须在场景脚本启动之前。
        self.assertLess(
            flow.index("基础设置超时：场景循环开始前已用尽"),
            flow.index('"${scenario_watchdog}s" bash'),
        )
        # 基础设置区间内的 adb 调用必须**全部**带超时：设备半死时 adb 客户端自身
        # 就可能无限阻塞，而等待函数只在两轮之间检查 deadline——单次调用被挂住，
        # 15 分钟预算就永远走不到判定点，「预算权威」只是名义上的。
        region = flow[flow.index("setup_started=") : flow.index("scenario_watchdog=$((")]
        unbounded = [
            line.strip()
            for line in region.splitlines()
            if not line.lstrip().startswith("#")
            and re.search(r"\badb\b", line)
            and "timeout" not in line
            and "adb_bounded" not in line
        ]
        self.assertEqual(unbounded, [], "基础设置区间存在无超时的 adb 调用")
        self.assertIn("adb_bounded()", flow)
        self.assertIn('timeout "${SETUP_ADB_TIMEOUT_SECONDS}s" adb "$@"', flow)
        # 包枚举三条（普通/root/cmd）也各带上限，且必须被剩余预算裁剪。裁剪不能
        # 直接用 setup_bounded_seconds：GNU `timeout 0` 表示「不设超时」，预算耗尽时会
        # 把「立即失败」变成「无限等待」，正好反过来——所以要走下限 1 秒的包装。
        self.assertIn("setup_bounded_timeout()", flow)
        self.assertIn('[ "$left" -ge 1 ] || left=1', flow)
        self.assertEqual(
            flow.count('timeout "$(setup_bounded_timeout 60)" adb shell'),
            3,
            "包枚举三条都要被预算裁剪",
        )
        # 包服务等待同样要被预算裁剪：否则预算耗尽后它还能再跑满 120 秒，
        # 把「15 分钟内判定」拖成 17 分钟，并吃掉留给 step 的收尾余量。
        self.assertIn(
            'setup_bounded_seconds "${PACKAGE_SERVICE_TIMEOUT_SECONDS:-120}"', flow
        )
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            # 用解析后的值断言，避免「注释里写了同样的字」也算通过。
            env = yaml.safe_load(read(workflow))["jobs"]["test-flow"]["env"]
            self.assertEqual(env["SETUP_BUDGET_SECONDS"], 900, workflow)

    def test_release_test_flow_mirrors_ci_test_flow(self) -> None:
        """发布测试流必须与 CI 测试流共用同一套执行环境。

        两条链路跑的是同一份编排脚本，任何一侧参数漂移都会造成「CI 全绿、发布
        失败」或反向的假阳性。历史上 release 曾缺 `-dns-server`（A17 镜像网络
        验证）与步骤级超时，CI 早已修好却传不过去；这里把两侧钉死，避免再次漂移。
        """
        ci = yaml.safe_load(read(".github/workflows/ci.yml"))["jobs"]
        release = yaml.safe_load(read(".github/workflows/release.yml"))["jobs"]

        def emulator_step(jobs: dict) -> dict:
            return next(
                step
                for step in jobs["test-flow"]["steps"]
                if step.get("uses") == "./.github/actions/run-android-emulator"
            )

        ci_emulator = emulator_step(ci)
        release_emulator = emulator_step(release)
        # 用解析后的值断言，避免「注释里写了同样的表达式」也算通过。
        self.assertEqual(
            ci_emulator.get("timeout-minutes"),
            "${{ fromJSON(needs.prepare.outputs.test_flow_timeout_minutes) }}",
        )
        self.assertEqual(
            ci["test-flow"]["timeout-minutes"],
            "${{ fromJSON(needs.prepare.outputs.test_flow_job_timeout_minutes) }}",
        )
        self.assertEqual(ci_emulator.get("with"), release_emulator.get("with"))
        self.assertEqual(
            ci_emulator.get("timeout-minutes"),
            release_emulator.get("timeout-minutes"),
        )
        self.assertEqual(
            ci["test-flow"]["timeout-minutes"],
            release["test-flow"]["timeout-minutes"],
        )
        self.assertEqual(
            ci["test-flow"]["env"]["SETUP_BUDGET_SECONDS"],
            release["test-flow"]["env"]["SETUP_BUDGET_SECONDS"],
        )
        # 发布侧 job 级预算引用 prepare 输出，必须显式要求 prepare 成功，
        # 否则 prepare 未成功时表达式拿到空值会直接解析失败。
        self.assertIn("needs.prepare.result == 'success'", release["test-flow"]["if"])

    def test_only_ci_uses_concurrency_group(self) -> None:
        # 两侧并发策略相反且都是有意的：
        # - CI：新 push 取代旧验证，用并发组取消挂起的旧 run，避免新旧各自占满
        #   3 个模拟器 runner。
        # - 发布：tag 触发的一次性发布必须完整跑完，取消会留下资产不全的半成品
        #   Release 与未更新的 update.json。
        # 这条断言把「有意不设」固化下来，避免后人当成遗漏顺手补上。
        self.assertIn("concurrency", yaml.safe_load(read(".github/workflows/ci.yml")))
        self.assertNotIn(
            "concurrency", yaml.safe_load(read(".github/workflows/release.yml"))
        )

    def test_scenario_timeout_kills_whole_process_group(self) -> None:
        """单场景超时必须整组终止，否则 adb 孙进程成孤儿并占住 stdout。

        `timeout --foreground` 不建新进程组、只终止直接子进程；场景内拉起的 adb
        会变成孤儿并继续持有 stdout 写端，GitHub runner 判定 step 未结束、job
        静默挂到步骤超时（run 40286639350：11 分 44 秒零输出）。宿主侧同形命令
        实测：--foreground 下管道要等孙进程结束才关（15s vs 2s）。
        """
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        self.assertIn(
            'timeout --kill-after=30s "${SRT_SCENARIO_TIMEOUT_SECONDS}s" bash -e -o pipefail',
            script,
        )
        self.assertNotIn(
            'timeout --foreground "${SRT_SCENARIO_TIMEOUT_SECONDS}s"', script
        )
        # 唯一允许保留 --foreground 的是 adb_su_timeout：包的是单个 adb 客户端进程
        # （自身不派生子进程），且处于 happy path；其余超时一律整组终止。
        foreground = [
            line.strip()
            for line in script.splitlines()
            if "timeout --foreground" in line and not line.lstrip().startswith("#")
        ]
        self.assertEqual(len(foreground), 1, foreground)
        self.assertIn("ADB_ROOT_TIMEOUT_SECONDS", foreground[0])

    def test_download_server_killed_even_on_early_return(self) -> None:
        """取数服务必须在早退时也被关闭，否则 python 孤儿占住 stdout。

        从 `exec python3 -m http.server` 启动点到线性 kill 之间还有
        `restart_media_provider_with_hook_ready` / `start_app_and_confirm_mount` /
        `wait_storage_ready` 三处 `|| return 1`；任何一处失败都会跳过 kill，python
        继续监听并持有 step 的 stdout 写端 —— 表现为「场景脚本早就失败、action
        收尾也打完日志，job 却静默挂到步骤超时」。

        2026-10-26 run 40272962460 就是这个形态：五版本同时挂 45-50 分钟，取消时
        清理出 adb / bash / python3 三个孤儿，而场景在 68 秒时就已经失败了。

        **trap 引用的变量不能是函数 local**：`dl_server_pid` 是
        `run_download_owner_attribution_scenario` 的 local，`return 1` 之后作用域
        立即弹出，而 EXIT trap 是在子 shell 退出时才求值——那时取到空值，trap 成了
        空壳（本地实测：这种写法的后台进程存活、换全局镜像变量后被正常收掉）。
        这类「写了但没生效」只能靠真跑一遍发现，所以下面既断言结构、也实际执行。
        """
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        trap_match = re.search(r"trap '([^']*kill[^']*)' EXIT", script)
        self.assertIsNotNone(trap_match, "取数服务的 EXIT trap 已缺失")
        assert trap_match is not None
        body = trap_match.group(1)
        self.assertIn("SRT_DL_SERVER_PID", body, "trap 必须引用非 local 的镜像变量")
        self.assertNotIn(
            "dl_server_pid", body, "trap 不得引用函数 local——早退后它已不在作用域"
        )
        # 镜像变量必须真的被赋值，并在正常收尾后清空（避免对已回收的 PID 再 kill）。
        self.assertIn('SRT_DL_SERVER_PID="$dl_server_pid"', script)
        self.assertIn('SRT_DL_SERVER_PID=""', script)
        self.assertLess(
            script.index('SRT_DL_SERVER_PID="$dl_server_pid"'),
            script.index(trap_match.group(0)),
            "镜像变量必须在使用它的 trap 之前赋值",
        )
        # 该 trap 只在场景子进程里生效（run_scenario 由 `bash -c` 拉起、trap 不继承），
        # 不会顶掉父进程的 cleanup_frozen_daemon / finish_test_run。
        self.assertIn("'run_scenario \"$1\"' _ \"$scenario\"", script)
        self.assertIn("trap cleanup_frozen_daemon EXIT", script)
        self.assertIn("trap finish_test_run EXIT", script)
        # 行为验证：用与脚本同形的结构（函数 local + export -f + bash -c）实际跑一遍。
        self.assertIn("CLEANED", self._run_exit_trap_probe(body))
        self.assertIn("LEAKED", self._run_exit_trap_probe("set_download_test_network restore"))

    def _run_exit_trap_probe(self, trap_body: str) -> str:
        """在真实 bash 里复现「函数 local + EXIT trap + 早退」，返回 CLEANED/LEAKED。

        结构必须与脚本一致：函数内 `local dl_server_pid`、装 trap、设镜像变量、
        `return 1`，再由 `bash -c` 调用——只有这样 trap 才会在函数作用域弹出之后
        求值，才测得出「变量取不到值」这类空壳 trap。
        """
        if BASH is None:
            self.skipTest("bash 不可用：本次仅做结构断言")
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            pid_file = Path(tmp) / "pid.txt"
            probe = Path(tmp) / "probe.sh"
            # 子进程以临时目录为工作目录，脚本内全部使用相对文件名，避免 Windows
            # 跨盘符路径在 bash 里出现 127 假失败。
            pid_path = pid_file.name
            probe_path = probe.name
            probe.write_text(
                "#!/usr/bin/env bash\n"
                "set -euo pipefail\n"
                "set_download_test_network() { :; }\n"
                "probe() {\n"
                '  local dl_server_pid=""\n'
                "  sleep 30 </dev/null >/dev/null 2>&1 &\n"
                "  dl_server_pid=$!\n"
                '  SRT_DL_SERVER_PID="$dl_server_pid"\n'
                f"  trap '{trap_body}' EXIT\n"
                f'  echo "$dl_server_pid" > "{pid_path}"\n'
                "  return 1\n"
                "}\n"
                "export -f probe set_download_test_network\n"
                "\"$BASH\" -e -o pipefail -c 'probe' || true\n"
                f'pid=$(cat "{pid_path}")\n'
                'if kill -0 "$pid" 2>/dev/null; then\n'
                "  echo LEAKED\n"
                '  kill -9 "$pid" 2>/dev/null || true\n'
                "else\n"
                "  echo CLEANED\n"
                "fi\n",
                encoding="utf-8",
                newline="\n",
            )
            proc = subprocess.run(
                [BASH, probe_path],
                cwd=tmp,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=15,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            return proc.stdout

    def test_exit_path_adb_calls_are_bounded(self) -> None:
        """退出路径上的 adb 调用必须带超时，否则脚本结束时卡住、只能等看门狗硬杀。

        `cleanup_frozen_daemon` 与 `release_device_run_lock` 都由 EXIT trap 触发。
        设备半死时 `adb shell` 客户端会无限阻塞：trap 卡住 = 脚本不退出 = job 干等到
        看门狗（全量 75 分钟）才被杀——正是本批要消灭的「脚本早该结束、job 却干等」
        形态。两处都必须走 `adb_su_timeout <秒>`，不能用裸 `adb_su`。
        """
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        self.assertIn("adb_su_timeout() {", script)
        for name in ("cleanup_frozen_daemon", "release_device_run_lock"):
            start = script.index(f"{name}() {{")
            body = script[start : script.index("\n}\n", start)]
            self.assertIn(
                "adb_su_timeout 20", body, f"{name} 的 adb 调用必须带超时"
            )
            self.assertNotIn(
                'adb_su "', body, f"{name} 不允许无超时的裸 adb_su（会阻塞 EXIT trap）"
            )

    def test_ci_concurrency_isolates_self_pushed_commits(self) -> None:
        """并发组必须把 workflow 自己 push 的维护提交隔离出去。

        `update-manifest` 会 push `CI：更新更新清单`，发布链路会 push
        `发布：更新更新清单`——这两个提交都会再触发一次 CI。它们触发的 run 所有
        job 都被 if 守卫跳过（纯空跑），若与产出它们的上一轮同组，空跑会把上一轮
        取消，而上一轮此刻可能正在 create-ci-release / cleanup-build-artifacts。
        调用方必须确保这类提交走独立分组。
        """
        ci = yaml.safe_load(read(".github/workflows/ci.yml"))
        group = ci["concurrency"]["group"]
        self.assertTrue(ci["concurrency"]["cancel-in-progress"])
        for prefix in ("CI：更新更新清单", "Releases:", "发布：更新更新清单"):
            self.assertIn(prefix, group, prefix)
        # 分组必须真的按前缀分叉，而不是只把前缀写进注释/常量里。
        self.assertIn("maintenance", group)
        self.assertIn("build", group)

    def test_download_scenario_avoids_local_network_on_api37(self) -> None:
        # 两种运行器在 API 37+ 模拟器上通过 adb reverse 使用回环地址；真机保留内置 URL。
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        powershell = read(".github/tests/run-storage-redirect-scenarios.ps1")
        self.assertIn('adb reverse --no-rebind "tcp:$dl_port" "tcp:$dl_port"', script)
        self.assertIn('"reverse", "--no-rebind", "tcp:$dlPort", "tcp:$dlPort"', powershell)
        self.assertIn('dl_url="http://127.0.0.1:$dl_port/srt_download.bin"', script)
        self.assertIn('if [ "${dl_api:-0}" -ge 37 ] 2>/dev/null', script)
        self.assertIn('if (-not $dlUrl -and $isEmulator)', powershell)
        self.assertIn('if ($deviceSdk -ge 37)', powershell)
        self.assertNotIn('or -not $isEmulator', powershell)
        self.assertIn('$dlUrl = "http://127.0.0.1:$dlPort/srt_download.bin"', powershell)
        self.assertIn('using the test app default download URL', powershell)
        self.assertIn('if (-not [string]::IsNullOrWhiteSpace($dlUrl)) { $extras.url = $dlUrl }', powershell)
        ps_download = section(
            powershell,
            "function Invoke-DownloadOwnerAttributionScenario {",
            "function Invoke-SystemUidAttributionScenario",
        )
        self.assertIn("Confirm-MediaProviderHookReady", ps_download)
        # 较旧的模拟器继续使用宿主机别名路由。
        self.assertIn('dl_url="http://10.0.2.2:$dl_port/srt_download.bin"', script)
        self.assertIn('$dlUrl = "http://10.0.2.2:$dlPort/srt_download.bin"', powershell)

    def test_powershell_media_provider_restart_preserves_api37_storage(self) -> None:
        powershell = read(".github/tests/run-storage-redirect-scenarios.ps1")
        restart = section(
            powershell,
            "function Restart-MediaProvider {",
            "function Ensure-MonitorCollector",
        )
        self.assertIn("$sdk -le 34 -or $sdk -ge 37", restart)

    def test_download_scenario_cleans_before_mount_restart(self) -> None:
        # 场景 39 的探测目录清理必须排在应用重启**之前**：应用重启会触发一轮挂载，
        # 挂载阶段负责补建映射目标（`ensure_app_owned_mapping_target`）。先重启后清理
        # 会把刚补建出来的目录当场删掉，让挂载期补建永远白做——2026-10-26 本地实证：
        # 顺序调换后连续两轮 PASS（653ms/611ms，文件落映射目标、请求路径零穿透）；
        # 调换前稳定报 "Failed to create parent for /storage/emulated/0/Download/..."。
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        clean_at = script.index(
            "rm -rf '${BACKEND_ROOT}/${DL_OWNER_REQUEST_REL}' "
            "'${BACKEND_ROOT}/${DL_OWNER_MAPPED_REL}'"
        )
        provider_restart_at = script.index(
            'restart_media_provider_with_hook_ready "scenario-${scenario}-dlowner-provider"'
        )
        app_restart_at = script.index(
            'start_app_and_confirm_mount "scenario-${scenario}-dlowner-apprestart" 1'
        )
        self.assertLess(clean_at, provider_restart_at, "清理必须先于 MediaProvider 重启")
        self.assertLess(
            clean_at, app_restart_at, "清理必须先于测试应用重启，否则挂载期补建被删"
        )

    def test_download_scenario_diag_proves_verbose_gate_first(self) -> None:
        # 失败诊断不能只看 running.log 的 tail 窗口：下载窗口的判定记录会被随后的
        # 调度/reconcile 日志冲出窗口（run 40286639350 只截尾部，于是拿不到 realpath
        # 的任何一行，与「回退没生效」无法区分）。同时必须先验证 verbose 门禁本身：
        # 门禁值由各 hook 进程启动时读取一次，不确认它，任何「某条 debug 日志不存在」
        # 的结论都不成立。
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        self.assertIn("grep -a 'SrtDlOwner' '$LOG_DIR'/running.log*", script)
        self.assertIn("debug_lines=", script)
        self.assertIn("hook registered profile", script)
        # running.log 会按大小轮转成 running.log.1（本地实测 514 : 17709 行）。只搜主
        # 文件会把 hook 安装记录整段漏掉——run 40291854472 的 hook_registered 全空
        # 就是这个原因，当时被误读成「hook 没装」。
        self.assertNotIn("grep -a 'SrtDlOwner' '$LOG_PATH'", script)
        self.assertIn("'$LOG_DIR'/running.log*", script)
        # 「进程没加载模块」与「日志被轮转」在"没有记录"上完全同形，必须留下
        # /proc/<pid>/maps 证据才能归因，否则只能在重定向判定里空转。
        self.assertIn(r"grep -ac -e 'storage.redirect' -e 'libsrx_core' /proc/\$pid/maps", script)
        self.assertIn("srx_maps=", script)
        # 诊断里不能引用不存在的变量名，否则整段静默失效（守卫发现的真实笔误）。
        self.assertNotIn("$DL_OWNER_PROBE_NAME", script)

    def test_provider_sandbox_accepts_both_governance_topologies(self) -> None:
        # system-writer 在进程内接管而不请求 companion 挂载；场景 38 接受任一拓扑，
        # 但 hook 路径必须以安装完成为准，开始安装的日志不足以证明接管成功。
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        body = section(
            script, "run_provider_sandbox_scenario() {", "\nrun_download_owner_attribution_scenario()"
        )
        self.assertIn(
            "perf companion mount pkg=${PROVIDER_PACKAGE} pid=[0-9]+ .*ok=true", body
        )
        self.assertIn(
            "hook install done profile=system-writer pkg=${PROVIDER_PACKAGE}([[:space:]]|$)", body
        )
        # 两条判据必须落在同一个 if 里（`||` 串联），否则等于只有一条生效。
        lines = body.splitlines()
        hook_index = [
            index
            for index, line in enumerate(lines)
            if "hook install done profile=system-writer" in line and "adb_su" in line
        ]
        self.assertTrue(hook_index, "缺少 system-writer hook 判据")
        # `||` 写在上一条 stderr 检查行的行尾，因此看前一行的结尾。
        self.assertTrue(
            lines[hook_index[0] - 1].rstrip().endswith("||"),
            "两条拓扑判据之间必须是「或」关系",
        )
        # 回归守卫本身不得被放宽：零规则挂载请求、策略登记失败、提供器自起 FUSE
        # 会话三种形态仍必须判失败。
        self.assertIn("sandbox=0", body)
        self.assertIn("policy_registration_failed", body)
        self.assertIn("fuse redirect mount start pkg=${PROVIDER_PACKAGE}", body)

        ps_body = section(
            self.powershell,
            "function Invoke-ProviderSandboxScenario {",
            "\nfunction Invoke-DownloadOwnerAttributionScenario",
        )
        self.assertIn("perf companion mount pkg=$ProviderPackage", ps_body)
        self.assertIn("hook install done profile=system-writer pkg=$ProviderPackage([[:space:]]|$)", ps_body)
        self.assertIn("if ($mountOk -or $hookOk)", ps_body)
        self.assertIn("sandbox=0", ps_body)
        self.assertIn("policy_registration_failed", ps_body)
        self.assertIn("fuse redirect mount start pkg=$ProviderPackage", ps_body)

    @unittest.skipUnless(BASH, "需要 Bash 和 grep 执行设备日志判据")
    def test_provider_hook_marker_requires_completed_install(self) -> None:
        package = "com.android.providers.downloads"
        for script, variable in ((self.bash, "${PROVIDER_PACKAGE}"), (self.powershell, "$ProviderPackage")):
            pattern = re.search(r"grep -Eq '(hook install done [^']+)'", script).group(1)
            pattern = pattern.replace(variable, package)
            for message, matches in (
                (f"hook install done profile=system-writer pkg={package}", True),
                (f"hook install done profile=system-writer pkg={package} extra=1", True),
                (f"hook install done profile=system-writer pkg={package}.other", False),
                (f"hook refresh start profile=system-writer pkg={package}", False),
            ):
                with self.subTest(script=variable, message=message):
                    result = subprocess.run([BASH, "-c", 'exec grep -Eq "$1"', "test", pattern],
                                            input=(message + "\n").encode("utf-8"))
                    self.assertEqual(result.returncode, 0 if matches else 1)

    def test_scenario_40_runs_all_attribution_checks_in_both_runners(self) -> None:
        bash_runner = section(self.bash, "run_scenario() {", "\n# 与 PowerShell 共用设备端锁")
        ps_runner = section(self.powershell, "function Invoke-Scenario {", "\nfunction Invoke-BasicAll {")
        for name in (
            "run_system_uid_attribution_scenario",
            "run_app_caller_media_provider_attribution_scenario",
            "run_shell_executor_boundary_scenario",
        ):
            self.assertIn(name, bash_runner)
        for name in (
            "Invoke-SystemUidAttributionScenario",
            "Invoke-AppCallerMediaProviderAttributionScenario",
            "Invoke-ShellExecutorBoundaryScenario",
        ):
            self.assertIn(name, ps_runner)
        self.assertIn("if ($Scenario -in @(38, 40))", ps_runner)
        ps_app_caller = section(
            self.powershell,
            "function Invoke-AppCallerMediaProviderAttributionScenario {",
            "\nfunction Invoke-ShellExecutorBoundaryScenario",
        )
        self.assertIn("mediastore_create_download", ps_app_caller)
        self.assertIn("identify_method=caller|identify_reliability=high", ps_app_caller)
        ps_prepare = section(
            self.powershell, "function Prepare-ServiceCase {", "\nfunction Test-FileExists"
        )
        self.assertIn("if (Test-LabelExpectsMount $Label)", ps_prepare)
        ps_recovery = section(
            self.powershell, "function Invoke-ServiceCase {", "\nfunction Test-FileExists"
        )
        self.assertIn('if (Test-LabelExpectsMount "$Scenario/$Label-recover")', ps_recovery)

    def test_mediastore_monitor_scenarios_match_camera_mapping_coverage(self) -> None:
        ps_config = section(
            self.powershell, "function Apply-ScenarioConfig", "function Clear-Results"
        )
        self.assertIn('"DCIM/Camera":"Pictures/SrtMonitorDing"', ps_config)
        ps_monitor = section(
            self.powershell,
            "function Invoke-MediaStoreMonitorScenario {",
            "\nfunction Get-AppPid",
        )
        self.assertIn("media-ding-camera-map", ps_monitor)
        self.assertIn("DCIM/Camera", ps_monitor)
        self.assertIn("Pictures/SrtMonitorDing", ps_monitor)

    def test_shared_fuse_host_b2a_contract(self) -> None:
        # B2-a 先建立独立宿主会话骨架：它必须在 daemon 的私有 namespace 中创建，
        # 使用 srx_fuse_host 前缀并设为 shared propagation；应用接入仍由后续 B2-b 完成。
        host = read_fuse_host_module()
        daemon = read("src/daemon.rs")
        config = read("src/fuse_redirect/config.rs")
        self.assertIn("pub fn spawn_fuse_host() -> Option<FuseHost>", host)
        self.assertIn("libc::unshare(libc::CLONE_NEWNS)", host)
        self.assertIn("libc::MS_REC | libc::MS_PRIVATE", host)
        self.assertIn("mount_host_fuse(", host)
        self.assertIn("libc::MS_SHARED", config)
        self.assertIn("if !crate::fuse_host::ensure_global()", daemon)
        self.assertIn("crate::fuse_host::ensure_global()", daemon)
        # 宿主不可用时应用照常拿到 namespace bind 视图（scoped 会话已退役）。
        self.assertIn("namespace bind remains active", daemon)
        # 挂载源必须与系统 MediaProvider 的 FUSE 同形：任何会话标识前缀都会让应用一读
        # 挂载表就认出本模块。归属改由超级块身份（dev + mount_id）承担，见账本的
        # known_module_fuse_devs 与宿主快照的 dev 字段。
        self.assertIn('pub const NATIVE_FUSE_SOURCE: &str = "/dev/fuse";', config)
        self.assertNotIn('"srx_fuse_host"', config)
        self.assertNotIn('"srx_fuse_redirect"', config)
        self.assertIn("pub fn known_module_fuse_devs(", read("src/mount_ledger.rs"))
        # 旧版本留下的 scoped/宿主死层仍要能识别并清理：机读判据保留在
        # module_mount_source 的固定前缀里（只用于识别历史层，不再用于生成）。
        self.assertIn('"srx_fuse_redirect"', read("src/module_mount_source.rs"))
        self.assertIn('"srx_fuse_host"', read("src/module_mount_source.rs"))

    def test_shared_fuse_host_registers_app_policy_before_attach(self) -> None:
        # 共享宿主会话只持有一份「直通」策略。按 uid 策略必须由 daemon 经控制通道登记进会话，
        # 否则把宿主树 bind 到应用存储根会让应用静默失去全部重定向。这里钉死三件事：
        # 1) 登记必须先于接入闸门判断，避免接入启用后跑在旧策略上；
        # 2) 策略虚拟根取整个存储根（`mount_root=None`），与宿主会话服务的完整视图一致；
        # 3) 闸门本身仍然存在——打开接入必须是一次有意的改动（默认由环境变量关闭）。
        for path in ("src/daemon_mount.rs", "src/lifecycle/companion_mount.rs"):
            source = read(path)
            end_marker = (
                "fn preattach_skip_reason("
                if path.endswith("daemon_mount.rs")
                else "fn shared_host_preattach_candidate("
            )
            body = section(source, "fn preattach_shared_host(", end_marker)
            compact = "".join(body.split())
            if path.endswith("daemon_mount.rs"):
                register_at = body.index("crate::fuse_host::register_app_policy(")
                gate_at = body.index("crate::fuse_host::can_attach_app(")
                self.assertLess(register_at, gate_at, f"{path} 必须先登记策略再判断接入闸门")
            else:
                snapshot_at = body.index("read_host_session_view()")
                gate_at = body.index("crate::fuse_host::can_attach_app(")
                self.assertLess(snapshot_at, gate_at, f"{path} 必须先读取已登记策略再判断接入闸门")
            # 登记进宿主会话的策略必须用整根虚拟根，且**丢掉 real_root_override**：那个锚点
            # 别名只存在于应用命名空间，宿主子进程在自己的私有命名空间里看到的是空目录，
            # 照搬会把真实根读成空（仅映射模式的应用会整个丢失公共存储视图）。
            if path.endswith("daemon_mount.rs"):
                self.assertIn("fuse_config_from_request(request,None,None)", compact)
            else:
                self.assertNotIn("register_app_policy(", compact)
                self.assertIn("read_host_session_view()", compact)

        host = read_fuse_host_module()
        self.assertIn("pub fn register_app_policy(", host)
        self.assertIn("pub fn can_attach_app(", host)
        self.assertIn("pub(crate) fn spawn_host_control_loop(", host)
        self.assertIn("set_host_control_fd(control_sockets[0])", host)

        policy = read("src/fuse_redirect/policy.rs")
        self.assertIn("pub(crate) struct SharedPolicyTable", policy)
        self.assertIn("pub(crate) fn register(&self, config: FuseRedirectConfig)", policy)

        # 宿主会话的未登记 uid 必须按设计拒绝，而不是回退到直通策略。回退到直通会让调用方
        # 直接读写真实存储（沙盒失效），而且这类越权落点无法靠事后清理恢复，只能在决策前挡住。
        self.assertIn(
            "pub(super) fn new(policy: RedirectPolicy, deny_unregistered: bool)", policy
        )
        self.assertIn("fn copied_as_deny_all(&self)", policy)
        decision = section(
            policy,
            "pub(super) fn backend_for_relative(",
            "let storage_path = self.storage_path_for_rel(",
        )
        self.assertIn("if self.deny_all {", decision)
        self.assertIn("deny_all: false,", policy)
        fs = read("src/fuse_redirect/mod.rs")
        self.assertIn("let deny_unregistered = config.is_passthrough_host;", fs)

        # 控制通道必须与会话同生命周期：挂载函数接收控制端，并在就绪之后启动读取循环。
        config = read("src/fuse_redirect/config.rs")
        self.assertIn("control_sock: Option<libc::c_int>", config)
        self.assertIn(
            "crate::fuse_host::spawn_host_control_loop(control_sock, policy_table)",
            config,
        )

    def test_cursor_row_action_is_single_entry_and_plan_gated(self) -> None:
        # 行循环此前每行跨 JNI 三到六次（改写 + 隐藏 + 两次存在性），并在每行跑一遍
        # 完整策略路由；原生 MediaProvider 的行循环不做任何判定。这里钉死「整行判定
        # 收敛为一次调用」，且「整库同判」只在没有任何规则与映射时才允许成立：
        # 1) Java 行循环只调 cursorRowAction，原生侧同签名注册（名字/签名错会整批失败）；
        # 2) 计划的准入条件必须同时包含「无路径规则」与「无映射」；
        # 3) 私有根与点开头的名字不得走同判（它们有独立视图/例外分支）；
        # 4) 详细日志下保留差分校验，用旧序列证明新入口等价。
        java = read("java_src/org/srx/hook/Hooker.java")
        self.assertIn(
            "private static native String cursorRowAction(",
            java,
        )
        self.assertIn("cursorRowAction(path, callerUid, allowMissingMappedTarget)", java)
        self.assertIn("verifyCursorRowAction(", java)
        self.assertIn("cursor row action mismatch path=", java)
        native = read("src/java_hook/hooker_class.rs")
        self.assertIn(
            'b"cursorRowAction' + chr(92) + '0"',
            native,
        )
        self.assertIn("(Ljava/lang/String;IZ)Ljava/lang/String;", native)
        self.assertIn("crate::hook::cursor_row_action(&original, caller_uid, allow_missing)", native)
        rewrite = read("src/hook/jni_query/rewrite.rs")
        self.assertIn("pub(crate) fn cursor_row_action(", rewrite)
        self.assertIn("writer::caller_has_no_path_rules(caller_package, caller_uid)", rewrite)
        self.assertIn("writer::get_caller_mappings(caller_package, caller_uid).is_empty()", rewrite)
        self.assertIn('path_text.contains("/Android/data/")', rewrite)
        self.assertIn("name.starts_with('.')", rewrite)
        # 退回完整判定时必须仍走原序列（改写 → 隐藏 → 原始存在性 → 改写目标存在性）。
        legacy = section(rewrite, "fn legacy_row_action(", "fn storage_path_exists_for_caller(")
        self.assertIn("rewrite_cursor_storage_path_for_caller(original_text", legacy)
        self.assertIn("should_hide_cursor_storage_path_for_caller(original_text", legacy)
        self.assertIn("storage_path_exists_for_caller(path_text", legacy)
        self.assertIn("is_mapping_view_rewrite(path_text", legacy)
        writer = read("src/redirect/writer.rs")
        self.assertIn("pub fn caller_has_no_path_rules(", writer)
        for field in (
            "allowed_real_paths",
            "excluded_real_paths",
            "sandboxed_paths",
            "read_only_paths",
            "read_only_excluded_paths",
        ):
            self.assertIn(field + ".is_empty()", writer)

    def test_cursor_row_existence_folds_by_directory(self) -> None:
        # MediaStore 行循环的存在性判定必须按父目录折叠枚举：逐行 faccessat 的 FUSE
        # 往返是 issue #7 冷启动相册首屏的主成本（实测单次约 250µs）。这里钉死三件事，
        # 任一条丢失都会让优化悄悄退回逐行系统调用：
        # 1) Java 行循环用的是行级入口，不是逐条 syscall 入口；
        # 2) 原生侧该入口存在且已注册（名字/签名错会在 RegisterNatives 时整批失败）；
        # 3) 折叠只按「父目录 + 名字」，目录不可枚举时必须退回逐条判定。
        java = read("java_src/org/srx/hook/Hooker.java")
        self.assertIn("private static native boolean pathExistsForCursorRow(String path);", java)
        self.assertIn("if (pathExistsForCursorRow(path)) return true;", java)
        native = read("src/java_hook/hooker_class.rs")
        self.assertIn('b"pathExistsForCursorRow' + chr(92) + '0"', native)
        self.assertIn("(Ljava/lang/String;)Z", native)
        self.assertIn("crate::hook::path_exists_for_cursor_row(&path_text)", native)
        snapshot = read("src/hook/jni_query/dir_snapshot.rs")
        self.assertIn("libc::SYS_getdents64", snapshot)
        self.assertIn("libc::X_OK", snapshot)
        # 不可枚举必须退回逐条判定，不能把失败态当成「不存在」。
        self.assertIn("DirState::Unlisted => (DirSnapshotState::Unlisted { at_ms }, None)", snapshot)
        self.assertIn("unwrap_or_else(|| path_exists_by_syscall(path))", snapshot)
        self.assertIn("names.contains(name)", snapshot)
        # 按代价切换：小分页逐条查、整库查询才枚举，避免枚举大目录反噬小分页。
        self.assertIn("DIR_ENUMERATE_AFTER_ROWS", snapshot)
        self.assertIn("Observation::Enumerate", snapshot)
        rewrite = read("src/hook/jni_query/rewrite.rs")
        compact = "".join(rewrite.split())
        self.assertIn("use super::dir_snapshot::path_exists_for_cursor_row as row_path_exists;", rewrite)
        self.assertIn("row_path_exists(&fallback_path)", compact)
        self.assertIn("row_path_exists(path_text)", compact)

    def test_host_namespace_policy_registered_ahead_of_uid_idempotency(self) -> None:
        # namespace 策略按 ns inode 绑定，而按 uid 的幂等指纹刻意不含应用 pid：应用重启后
        # namespace 换代但指纹仍然命中，跳过路径会让新 namespace 永久缺席，该 namespace
        # 里的 root 调用方（挂载子进程、MediaProvider 的 root 线程）请求随之落进
        # deny_all，表现为整片 ENOENT——自有私有目录恢复窗口的失败正是这个形态。
        # 这里钉死「补登早于按 uid 的幂等判断」，并锁定它只写 namespace 表。
        daemon_src = read_daemon_mount_module()
        pre_register = section(
            daemon_src, "pub(crate) fn pre_register_host_policy(", "fn write_mount_state("
        )
        compact = "".join(pre_register.split())
        self.assertIn("register_app_namespace_ahead(request);", compact)
        self.assertLess(
            compact.index("register_app_namespace_ahead(request);"),
            compact.index("PreRegisterOutcome::AlreadyRegistered"),
            "命名空间补登必须先于按 uid 的幂等跳过",
        )
        self.assertIn("register_app_namespace_only(", daemon_src)
        self.assertIn("REGISTERED_APP_NAMESPACES", daemon_src)
        control = read("src/fuse_host_control.rs")
        self.assertIn("pub fn register_app_namespace_only(", control)
        self.assertIn("config.namespace_policy_only = true;", control)
        # 只写 namespace 表时不得更新宿主快照：否则 companion 会在 uid 表仍为空时接入。
        namespace_only = section(
            control,
            "pub fn register_app_namespace_only(",
            "/// 把 daemon 自身的 mount namespace",
        )
        self.assertNotIn("record_registered_policy(", namespace_only)

    def test_write_parent_walk_stops_when_repair_disabled(self) -> None:
        # 写打开的父链治理此前对每一级都 fstatat + 可能的 chmod/chown，即使父目录已存在；
        # 原生写路径只创建缺失目录，不回头治理已存在的父级。元数据修复关闭时上溯是纯开销，
        # 这里钉死「父目录存在且修复关闭 → 立即返回」，避免以后又被改成逐级治理。
        runtime = read("src/hook/runtime.rs")
        body = section(runtime, "fn create_parent_dirs_recursive_until(", "fn process_redirect_path_for_runtime(")
        self.assertIn("if !crate::metadata_repair::enabled() {", body)
        self.assertLess(
            body.index("if !crate::metadata_repair::enabled() {"),
            body.index("normalize_redirect_dir_metadata(&parent, mode, owner)"),
            "修复关闭时必须先返回，不能继续逐级归一",
        )

    def test_shared_fuse_host_attach_contract(self) -> None:
        # 应用接入共享宿主会话的四条硬约束，任一条被放宽都会让应用静默失去重定向或让
        # 清理流程误伤其它应用：
        # 1) 挂载必须落在**应用自己的 mount namespace**，且只能用 `open_tree(OPEN_TREE_CLONE)`
        #    + `move_mount` 搬运。宿主会话建立时对整棵树做过 `MS_REC|MS_PRIVATE`，应用命名空间
        #    看不到宿主挂载点；而 `mount(MS_BIND)` 的源挂载必须属于调用方当前命名空间，跨命名
        #    空间时内核直接返回 `EINVAL`（真机实测）。正确顺序是：进宿主命名空间克隆游离挂载
        #    → 切回应用命名空间附着。任一处顺序写反都会让接入静默失效（应用读到真实存储）。
        # 2) 接入后必须**复核**，确认应用视图里那个目标最上层就是本次会话的挂载源。
        # 3) 挂载台账不得把宿主 pid 写进 `fuse_child=`：宿主会话跨应用共享，清理与回滚按
        #    这一行发信号会打掉所有接入应用的挂载。宿主会话单独记 `fuse_host=`，只判活。
        # 4) 接入默认开启（开关只用于显式关闭），且只允许落在存储视图根：宿主会话按 uid
        #    注册策略，虚拟根只能是整个存储视图根，落在更深的 scoped 子根会把该子树的请求
        #    按整根解析（读错内容却不报错）。
        host = read_fuse_host_module()
        self.assertIn("pub fn attach_app_to_host(", host)
        self.assertIn("pub fn can_attach_app(uid: i32, mount_root: &str) -> bool", host)
        self.assertIn('const HOST_ATTACH_ENV: &str = "SRT_FUSE_HOST_ATTACH";', host)
        self.assertIn("fn host_attach_enabled() -> bool", host)
        gate = "".join(
            section(host, "pub fn can_attach_app(", "pub fn is_current_host_mount(").split()
        )
        self.assertIn("if!host_attach_enabled(){", gate)
        # 开关方向必须与目标形态一致：只有显式写成关闭取值才关闭，未设置即接入。
        switch = section(host, "fn host_attach_enabled() -> bool", "/// 共享宿主会话当前")
        compact_switch = "".join(switch.split())
        self.assertIn('"0"|"false"|"no"|"off"', compact_switch)
        self.assertIn("!disabled", compact_switch)
        self.assertNotIn('"1"|"true"|"yes"', compact_switch)
        # 开关必须覆盖宿主的**全部**使用路径，而不只是应用接入：宿主会话建立与外部
        # abort 兜底监控只要漏掉一处，「关闭接入」就变成假关闭——宿主照样建立、照样
        # 换代，每次换代仍会给已附着命名空间留下死挂载层，设备侧用它做 A/B 归因时
        # 看到的现象与开启时没有差别。
        self.assertIn("HOST_ATTACH_DISABLE_FILE", compact_switch)
        ensure = section(host, "pub fn ensure_global() -> bool", "/// 等待宿主会话就绪的预算")
        self.assertIn("if!host_attach_enabled(){", "".join(ensure.split()))
        monitor = section(
            host, "pub fn spawn_external_abort_monitor()", "fn external_abort_monitor_main("
        )
        self.assertIn("if!host_attach_enabled(){", "".join(monitor.split()))
        # P5-c：接入目标上提一层后有两种合法形态（用户根 / 视图根），闸门必须同时放行；
        # 只认其中一种会让整族接入被判"根不允许接入"并静默回退 scoped。
        self.assertIn("normalized==paths::normalize_syntax(&view_root)", gate)
        self.assertIn("normalized==paths::normalize_syntax(&lifted_root)", gate)
        self.assertIn("host_attach_root_for_user(user_id)", gate)

        # 别名覆盖函数（attach_host_view_to_storage_aliases）使用同命名空间 MS_BIND，
        # 不属于「跨命名空间 bind 回退」禁令范围，因此 MS_BIND 检查只圈定 child_main 本体。
        attach = section(
            host, "fn host_attach_child_main(", "fn attach_host_view_to_storage_aliases("
        )
        aliases = section(
            host, "fn attach_host_view_to_storage_aliases(", "fn open_detached_mount("
        )
        # 别名先隔离传播再替换，失败必须回滚，不能只记录主入口成功。
        self.assertLess(aliases.index("detach_all_layers_at_target("), aliases.index("libc::MS_BIND"))
        self.assertLess(aliases.index("libc::MS_BIND"), aliases.index("make_mount_private(&c_alias)"))
        self.assertIn("rollback_host_view(", aliases)
        self.assertIn("storage_view_layers_replaceable(", aliases)
        host_ns_at = attach.index("setns(host_ns.get(), libc::CLONE_NEWNS)")
        clone_at = attach.index("open_detached_mount(&c_mount_point, false)")
        app_ns_at = attach.index("setns(app_ns.get(), libc::CLONE_NEWNS)")
        move_at = attach.index("move_detached_mount(tree_fd.get(), &c_target)")
        self.assertLess(host_ns_at, clone_at, "克隆游离挂载必须在宿主命名空间内完成")
        self.assertLess(clone_at, app_ns_at, "克隆之后要切回应用命名空间")
        self.assertLess(app_ns_at, move_at, "附着必须发生在应用命名空间内")
        # 复核判据是超级块身份（dev），不是挂载源文本：源原生化之后文本与系统
        # MediaProvider 的 FUSE 完全同形，按源比较会把"挂在别处"判成接入成功。
        self.assertIn("live.dev != view.dev", attach)
        self.assertNotIn("live.source != view.mount_source", attach)
        # 跨命名空间搬运只能用 open_tree + move_mount：`mount(MS_BIND)` 的源挂载必须属于
        # 调用方当前命名空间，跨命名空间时直接 EINVAL（真机实测），退回 bind 会让接入静默失效。
        self.assertIn("libc::SYS_open_tree", host)
        self.assertIn("libc::SYS_move_mount", host)
        self.assertNotIn("libc::MS_BIND", attach)

        # 登记必须有应答：只按 `send` 是否成功判断，会让应用在策略尚未进宿主会话时接入，
        # 结果是整片 ENOENT（未登记即拒绝）。应答带 uid，因为控制通道被所有挂载 worker 共用；
        # 等待受 ack 预算约束（全额用于应答等待：登记不再做任何挂载/视图绑定准备，
        # 因此没有需要先从预算里扣除的前置耗时），不无界阻塞。
        self.assertIn("fn await_policy_ack(", host)
        self.assertIn("await_policy_ack(&receiver, &expected, deadline)", host)
        self.assertIn("companion_socket::try_send(fd, &payload, Some(reply.as_raw_fd()))", host)


        # 开机竞态处理必须是"等待"而不是"事后迁移"：迁移要在应用命名空间里先卸旧
        # scoped 层、再挂新层，中间应用对该路径的访问会穿透到真实存储（fail-open 窗口）。
        # 等待发生在挂载应答返回之前，应用进程尚未恢复运行，一次挂载到位，无中间态。
        # 等待必须有界且带失败冷却——等待在 daemon 主循环的单线程挂载处理里执行，
        # 无界等待或请求风暴逐个空等都会把开机挂载全部拖死。
        self.assertIn("const HOST_WAIT_BUDGET_MS: u64 = 6_000;", host)
        self.assertIn("const HOST_WAIT_FAIL_COOLDOWN_MS: i64 = 30_000;", host)
        wait_pos = host.index("pub fn wait_for_host_session() -> bool")
        wait_fn = host[wait_pos:]
        self.assertIn("if !host_attach_enabled() {", wait_fn)
        self.assertIn("LAST_HOST_WAIT_FAIL_MS", wait_fn)
        self.assertIn("fallback=scoped_planning", wait_fn)
        # 规划层：Auto 模式先等待宿主就绪再收敛整根；等待失败的回退保持旧规划。
        daemon_main = read("src/daemon.rs")
        self.assertIn("pre_register_host_policy(&plan.request)", daemon_main)
        self.assertLess(
            daemon_main.index("pre_register_host_policy(&plan.request)"),
            daemon_main.index("let start_index = if uses_batch_cursor"),
            "daemon 必须在执行挂载计划前预登记策略，供 companion 快照发现",
        )
        daemon_src = read_daemon_mount_module()
        pre_register = section(
            daemon_src, "pub(crate) fn pre_register_host_policy(", "fn write_mount_state("
        )
        self.assertIn("fuse_config_from_request(request,None,None)", "".join(pre_register.split()))
        # 登记必须带指纹与 ack 预算（8992240b 起签名含 ack_budget_ms），缺预算会把
        # 开机风暴期的登记挂死在共享 dgram 上，被父进程误判 child stuck 后 SIGKILL。
        self.assertIn("register_app_policy(", pre_register)
        self.assertIn("request.policy_fingerprint,", pre_register)
        self.assertIn("HOST_POLICY_ACK_BUDGET_MAX_MS", pre_register)
        self.assertIn("request.policy_fingerprint", pre_register)
        self.assertIn("view.policy_fingerprints.get(&request.uid.cast_unsigned())", pre_register)
        collapse = section(
            daemon_src, "fn scoped_fuse_mount_roots(", "fn try_bind_to_fuse_host("
        )
        self.assertIn("crate::fuse_host::wait_for_host_session()", collapse)
        self.assertIn("crate::config::StorageBackendMode::Auto", collapse)
        self.assertIn("vec![view_root]", collapse)
        # 不得再出现"事后迁移"：幂等判据里没有迁移分支，宿主死亡只走既有的失效重挂。
        self.assertNotIn("scoped_state_should_migrate_to_host", daemon_src)
        self.assertNotIn("take_host_ready_transition", host)
        self.assertNotIn("take_host_ready_transition", read("src/daemon.rs"))

        for source_path, state_path in (
            ("src/daemon_mount.rs", "src/daemon_mount.rs"),
            (
                "src/lifecycle/companion_mount.rs",
                "src/lifecycle/companion_mount/mount_state.rs",
            ),
        ):
            source = read(source_path)
            # 跨命名空间的取句柄与 bind 只能有一份实现：两处各写一份时最常见的后果是只有
            # 一侧改对，而症状不会报错（挂载落在宿主命名空间，应用视图毫无变化）。
            self.assertNotIn("fn perform_host_bind", source, f"{source_path} 不应保留独立 bind 实现")
            self.assertIn("crate::fuse_host::attach_app_to_host(", source)
            # 回滚必须走共享模块：本地不得再留独立实现。
            self.assertNotIn("fn rollback_scoped_fuse_services(", source, source_path)
            self.assertIn("rollback_scoped_fuse_services", source, source_path)
            self.assertIn("use crate::fuse_session::", source, source_path)
            state = read(state_path)
            # 状态文件写入已下沉到共享模块；两侧只保留委托调用。
            self.assertIn("crate::fuse_session::write_mount_state(", state, state_path)
            self.assertNotIn("fuse_child={}:{}", state, state_path)

        # 状态行契约集中在共享实现里锚定：宿主会话与 scoped 会话必须分流记账。
        session = read("src/fuse_session.rs")
        self.assertIn("if state.host_session.is_some() {", session)
        self.assertIn("fuse_child={}:{}", session)
        self.assertIn("fuse_host={}:{}", session)

        # 会话回滚已下沉到共享模块：两条路径必须走同一份实现。
        rollback = section(
            session, "fn rollback_scoped_fuse_services(", "pub(crate) fn decode_wait_status("
        )
        self.assertIn("fuse rollback keeps shared host session", rollback)
        self.assertIn("continue;", rollback)

        daemon = read_daemon_mount_module()
        self.assertIn("fn read_fuse_host_session(", daemon)
        # 会话死亡后应用留下的是 ENOTCONN 死挂载：挂载表里看得到、访问全失败，因此判定
        # 必须把它当成"状态失效"触发重挂，而不是当成健康。
        dead = section(daemon, "fn has_dead_fuse_child(", "fn should_skip_for_stuck_children(")
        self.assertIn("read_fuse_host_session(state_path)", dead)
        # 已被重建的宿主会话留下的层必须摘掉重建：归属判定认它是本模块的层，
        # 但连接已断，保留只会让应用一直 ENOTCONN。
        keep = section(
            daemon,
            "fn should_keep_reload_redirect_root(",
            "fn sandbox_root_matches_redirect_target(",
        )
        # 判据按超级块身份（`is_stale_host_at` 读该路径当前服务层的 dev），不按挂载源
        # 文本：源原生化之后文本不再带会话标识，按源比较会把"上一代会话的层"判成健康。
        self.assertIn("crate::fuse_host::is_stale_host_at(target)", keep)

    def test_fuse_policy_resolution_is_per_request_uid(self) -> None:
        # 共享宿主 FUSE 会话要让同一个挂载点服务多个应用，策略解析就必须从「会话级常量」
        # 改成「每请求按调用方 uid 查表」。这里钉死阶段 1 的收敛结果：回调与挂载点日志
        # 都不得再直读会话绑定策略的字段，一律经注册表取值。
        source = read("src/fuse_redirect/mod.rs")
        # `shared_table()` 与 `for_uid_exact()` 都是注册表出口：前者交给宿主登记，后者用于
        # root 子进程跨 namespace 接续已由 inode/path 记住的应用策略（含 2026-10-21 fd 属主
        # 回退按 inode 属主 uid 解析）；除它们之外的 `self.policy.` 仍然只能走 `for_request` /
        # `session`。
        # `find_owner_policy_by_package()` 是系统读取者路径反解出口（2026-10-21）：跨进程
        # fd 的文件身份在 open 时刻固定，fstat/getxattr 不能按请求者 uid 重路由，只能按
        # inode 属主包经注册表解析；仅限 Read 且由 is_system_reader_uid 门控。
        allowed = (
            "self.policy.for_request(req.uid(), req.pid())",
            "self.policy.session()",
            "self.policy.shared_table()",
            "self.policy.for_uid_exact(",
            "self.policy.find_owner_policy_by_package(",
        )
        for number, line in enumerate(source.splitlines(), 1):
            if "self.policy." not in line:
                continue
            self.assertTrue(
                any(token in line for token in allowed),
                f"src/fuse_redirect/mod.rs:{number} 直读策略字段：{line.strip()}",
            )

        # 挂载点日志描述的是会话绑定策略，同样只能经注册表会话项取值。
        mount_source = read("src/fuse_redirect/config.rs")
        for number, line in enumerate(mount_source.splitlines(), 1):
            if "fs.policy." not in line:
                continue
            self.assertIn(
                "fs.policy.session()",
                line,
                f"src/fuse_redirect/config.rs:{number} 直读策略字段：{line.strip()}",
            )

        # 注册表必须提供按 uid 解析与会话级策略两个出口，并保证 uid 未命中时走回退策略：
        # 少了回退，宿主会话一旦接入就会把未登记调用方暴露在直通策略下。
        registry = read("src/fuse_redirect/policy.rs")
        self.assertIn("pub(super) struct PolicyRegistry", registry)
        self.assertIn(
            "pub(super) fn for_request(&self, uid: u32, pid: u32) -> Arc<RedirectPolicy>",
            registry,
        )
        self.assertIn("pub(super) fn session(&self) -> &RedirectPolicy", registry)
        # 未命中 uid 必须落到回退策略（scoped 回退到会话策略，宿主回退到拒绝策略）。
        self.assertIn("if let Ok(table) = self.by_uid.by_uid.read()", registry)
        self.assertIn("uid == 0", registry)
        self.assertIn("request_mount_namespace(pid)", registry)
        self.assertIn("registered_mount_namespace(&config)", registry)
        self.assertIn("Arc::clone(&self.fallback)", registry)

        callbacks = read("src/fuse_redirect/callbacks.rs")
        open_callback = section(callbacks, "fn open(", "fn read(")
        self.assertIn("if open_flags_write(flags.0)", open_callback)
        self.assertIn("self.policy_for_request(req)", open_callback)
        self.assertIn("self.policy_for_read_request(req, Some(ino), None)", open_callback)
        write_callback = section(callbacks, "fn write(", "fn release(")
        self.assertIn("self.policy_for_request(req)", write_callback)
        self.assertNotIn("policy_for_read_request", write_callback)

        route = section(
            source,
            "fn route_new_entry(",
            "fn attr_for_backend(",
        )
        self.assertIn("self.policy_for_request(req)", route)
        self.assertNotIn("policy_for_read_request", route)

    def test_all_selector_expands_to_every_manifest_scenario(self) -> None:
        expected_max = max(self.ids)
        self.assertIn(f"scenarios=($(seq 1 {expected_max}))", self.bash)
        # PowerShell 版同样以 1..max 作为全量范围（旧实现用手写清单且停在 37，
        # 本地全量验证会漏跑 38-40）。
        self.assertIn(f"@(1..{expected_max})", self.powershell)

    @unittest.skipUnless(BASH, "需要 Bash 校验场景选择")
    def test_default_and_explicit_all_execute_same_complete_scope(self) -> None:
        functions = section(
            self.bash, "prune_version_scenario_excludes() {", "remove_test_target_artifacts() {"
        )
        for selector in ("", "all"):
            with self.subTest(selector=selector):
                result = subprocess.run(
                    [BASH, "-eu", "-c", functions + '\nSRT_SCENARIOS=$1\n'
                     'SRT_VERSION_SCENARIO_EXCLUDE=\nbuild_scenario_list\nprintf "%s\\n" "${scenarios[@]}"',
                     "test-scope", selector], text=True, capture_output=True, check=True, timeout=10,
                )
                self.assertEqual(self.ids, [int(value) for value in result.stdout.splitlines()])

    def test_version_scenario_exclude_prunes_instead_of_replacing_scope(self) -> None:
        # 版本级限制只能从已确定的范围里剔除，不能替换范围本身：旧实现直接用它
        # 覆盖 SRT_SCENARIOS，既让默认范围退化成窄场景，也吞掉了 dispatch 输入与
        # 提交标记的单点回归（2026-10-25 修复）。
        for body in (self.bash, self.powershell):
            self.assertIn("SRT_VERSION_SCENARIO_EXCLUDE", body)
            self.assertNotIn("SRT_VERSION_SCENARIO_FILTER", body)
        self.assertIn("prune_version_scenario_excludes", self.bash)
        self.assertIn("Remove-ExcludedScenarios", self.powershell)

    def test_ci_matrix_does_not_hardcode_scenario_scope(self) -> None:
        # 场景范围必须由测试流参数动态决定（SRT_SCENARIOS / dispatch 输入 / 提交
        # 信息标记），矩阵只负责把版本级排除项透传给脚本。任何写死包含列表或排除
        # 项都会让默认范围或单点回归静默失真（2026-10-25：A17 也曾写死排除 39）。
        workflow = yaml.safe_load(read(".github/workflows/ci.yml"))
        matrix = workflow["jobs"]["test-flow"]["strategy"]["matrix"]["android"]
        self.assertTrue(matrix)
        for entry in matrix:
            version = entry.get("version")
            self.assertNotIn("version_scenario_filter", entry, f"A{version}")
            self.assertNotIn("version_scenario_exclude", entry, f"A{version}")
        env = workflow["jobs"]["test-flow"]["env"]
        self.assertIn("SRT_VERSION_SCENARIO_EXCLUDE", env)
        self.assertNotIn("SRT_VERSION_SCENARIO_FILTER", env)
        # 正式发布固定执行全量，不参与矩阵排除（环境问题必须在 CI 阶段暴露）。
        release = yaml.safe_load(read(".github/workflows/release.yml"))
        release_env = release["jobs"]["test-flow"]["env"]
        self.assertEqual(release_env["SRT_SCENARIOS"], "all")
        self.assertNotIn("SRT_VERSION_SCENARIO_EXCLUDE", release_env)

    def test_any_path_workflow_runs_all_android_test_flow_shards(self) -> None:
        if not (ROOT / ".github/workflows/ci-any-path.yml").exists():
            self.skipTest("主分支不包含实验分支专用 workflow")
        workflow = read(".github/workflows/ci-any-path.yml")
        for job in ("prepare:", "module:", "app:", "test-flow-build:", "test-flow:"):
            self.assertIn(f"  {job}", workflow)
        self.assertIn("test-flow-android17:", workflow)
        self.assertIn("api: 33", workflow)
        self.assertIn("api: 34", workflow)
        self.assertIn("api: 35", workflow)
        self.assertIn("api: 36", workflow)
        self.assertIn('ANDROID_API_LEVEL: "37.0"', workflow)
        self.assertIn("disable-linux-hw-accel: false", workflow)
        self.assertIn("test-flow-required:", workflow)
        self.assertIn("upload-branch-assets:", workflow)
        self.assertIn("build/test-flow/assets/*.zip", workflow)
        self.assertIn("*.apk", workflow)

    def test_workflow_optimizations_preserve_test_flow_gate(self) -> None:
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            source = read(workflow)
            prepare = section(source, "  prepare:", "  init-")
            init_job = section(source, "  init-", "  module:")
            app_job = section(source, "  app:", "  test-flow-build:")
            test_flow = section(source, "  test-flow:", "  test-flow-required:")
            self.assertNotIn("needs:", prepare)
            self.assertIn("- quality", init_job)
            self.assertIn("- prepare", init_job)
            self.assertIn(':app:testDebugUnitTest :app:assembleRelease', app_job)
            # app job 只构建 APK，不需要 NDK。断言「不安装 NDK」这件事本身，
            # 而不匹配具体版本号，否则升级 NDK 还要连带改测试。
            self.assertNotIn("ndk;", app_job)
            self.assertNotIn("fetch-depth: 0", test_flow)
            self.assertIn("- quality", test_flow)
            self.assertIn("needs.quality.result == 'success'", test_flow)
            # 矩阵级为 true：任一 Android 版本失败即取消其余，尽快释放模拟器资源。
            # 需要跨版本对比证据时用不带 --failed 的完整重跑单独获取。
            # 版本内的快速停止仍由 SRT_FAIL_FAST 负责。
            self.assertIn("fail-fast: ${{ !inputs.device_audit }}" if workflow.endswith("ci.yml") else "fail-fast: true", test_flow)
            self.assertIn("SRT_FAIL_FAST: ${{ inputs.device_audit && '0' || '1' }}" if "init-ci-release:" in source else "SRT_FAIL_FAST: 1", test_flow)
            # 17 并入矩阵后，SRT_FRESH_APP_PER_CASE 由矩阵字段驱动：17=1、其余=0。
            self.assertIn("SRT_FRESH_APP_PER_CASE: ${{ matrix.android.fresh_app_per_case }}", test_flow)
            self.assertIn("fresh_app_per_case: 0", test_flow)
            self.assertIn("fresh_app_per_case: 1", test_flow)
            self.assertIn('api_level: "37.0"', test_flow)
            for version in (15, 16):
                self.assertIn(f"version: {version}", test_flow)
            self.assertIn("version: 17", test_flow)
            # 统一门禁：校验 quality + 统一矩阵（已含 17），不再单列 android17 job。
            required = source[source.index("  test-flow-required:") :]
            self.assertIn("needs.quality.result", required)
            self.assertIn("needs.test-flow.result", required)
            self.assertNotIn("test-flow-android17", required)
            self.assertNotIn("needs.test-flow-android17.result", required)

    def test_local_powershell_defaults_to_ci_fresh_app_policy(self) -> None:
        powershell = read(".github/tests/run-storage-redirect-scenarios.ps1")
        policy = section(
            powershell,
            "function Resolve-LocalFreshAppPolicy {",
            "function Test-FreshAppEnabled",
        )
        self.assertIn('$script:DefaultFreshAppScenarios = @("1", "2", "29", "32", "33")', powershell)
        self.assertIn('if ($Sdk -ge 37) {', policy)
        self.assertIn('$script:FreshAppPerCase = $true', policy)
        self.assertIn('$script:FreshAppPerCase = $false', policy)
        self.assertIn('Test-Path Env:SRT_FRESH_APP_PER_CASE', policy)
        self.assertIn('Test-Path Env:SRT_FRESH_APP_SCENARIOS', policy)
        self.assertIn('local_fresh_app_policy', policy)

        entry = powershell[powershell.index('$script:ExitCode = 0'):]
        self.assertLess(
            entry.index('Resolve-LocalFreshAppPolicy'),
            entry.index('Enter-DeviceRunLock'),
        )

        jobs = load_workflow(".github/workflows/ci.yml")
        matrix = jobs["test-flow"]["strategy"]["matrix"]["android"]
        for version in (15, 16):
            entry = next(item for item in matrix if item.get("version") == version)
            self.assertEqual(0, entry["fresh_app_per_case"])
        android37 = next(
            item
            for item in matrix
            if item.get("version") == 17 and item.get("api_level") == "37.0"
        )
        self.assertEqual(1, android37["fresh_app_per_case"])
        self.assertEqual("1,2,29,32,33", android37["fresh_app_scenarios"])

        docs = read("docs/device-testing.md")
        self.assertIn("Android 35/36 默认复用应用进程", docs)
        self.assertIn("Android 37 默认只对 1,2,29,32,33 逐用例冷启动", docs)
    def test_android17_flow_is_integrated_without_diagnostic_artifact_upload(self) -> None:
        self.assert_android17_flow(".github/workflows/ci.yml", "Download test-flow runtime")

    def test_release_android17_flow_mirrors_matrix_gate(self) -> None:
        self.assert_android17_flow(".github/workflows/release.yml", "Download release test-flow runtime")

    def assert_android17_flow(self, workflow: str, download_step: str) -> None:
        source = read(workflow)
        self.assertNotIn("  test-flow-android17:", source)
        jobs = load_workflow(workflow)
        _assert_android17_unified(jobs, "A15-A17")
        # 17 并入矩阵后，统一 job 通过 17 特有参数承载差异；env 通过矩阵字段引用。
        test_flow = section(source, "  test-flow:", "  test-flow-required:")
        self.assertNotIn("MAGISK_URL", test_flow)
        self.assertIn("EMULATOR_GPU_MODE: ${{ matrix.android.gpu_mode }}", test_flow)
        self.assertIn('ANDROID_API_LEVEL: ${{ matrix.android.api_level }}', test_flow)
        self.assertIn("SRT_FRESH_APP_PER_CASE: ${{ matrix.android.fresh_app_per_case }}", test_flow)
        self.assertNotIn("MODULE_INSTALL_SCRIPT", test_flow)
        self.assertIn("ADB_ROOT_MODE: su0", test_flow)
        self.assertIn("SRT_FRESH_APP_SCENARIOS: ${{ matrix.android.fresh_app_scenarios || '' }}", test_flow)
        self.assertIn(download_step, test_flow)
        self.assertIn("emulator-options: -no-window -gpu swiftshader_indirect", test_flow)
        upload_start = test_flow.index("Upload test-flow artifacts")
        upload_block = test_flow[upload_start:]
        self.assertNotIn("matrix.android.version != 17", upload_block)
        self.assertIn("actions/upload-artifact@v7.0.1", upload_block)
        self.assertIn("Upload shared FUSE snapshots", test_flow)
        self.assertIn("test-flow-shared-fuse-before.txt", test_flow)
        self.assertIn("test-flow-shared-fuse-after.txt", test_flow)
        # 门禁：统一矩阵被校验，不再单列 android17。
        required = section(source, "  test-flow-required:", "  publish-release:") if workflow.endswith("release.yml") else source[source.index("  test-flow-required:") :]
        self.assertIn("- test-flow", required)
        self.assertIn("needs.test-flow.result", required)
        self.assertNotIn("test-flow-android17", required)
        self.assertNotIn("needs.test-flow-android17.result", required)

    def test_test_flow_matrix_includes_android17_with_unified_gate(self) -> None:
        # YAML 解析级校验：Android 17 在统一矩阵内，且统一门禁覆盖（含 17）。
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            jobs = load_workflow(workflow)
            entry = _assert_android17_unified(jobs, workflow)
            self.assertEqual("swiftshader_indirect", entry["gpu_mode"])

    def test_matrix_gate_rejects_dropped_android17(self) -> None:
        # 反向验证：若 17 被错误地移出统一矩阵（回到旧的跨 job 缺口），
        # YAML 校验必须失败。用内存副本修改，绝不触碰工作区文件或 git stash。
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            jobs = load_workflow(workflow)
            matrix = jobs["test-flow"]["strategy"]["matrix"]["android"]
            jobs["test-flow"]["strategy"]["matrix"]["android"] = [
                e for e in matrix if e.get("version") != 17
            ]
            with self.assertRaises(AssertionError):
                _assert_android17_unified(jobs, workflow)

    def test_matrix_gate_rejects_stray_android17_job(self) -> None:
        # 反向验证：若仍保留独立 android17 job 却未并入矩阵，校验必须失败。
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            jobs = load_workflow(workflow)
            jobs["test-flow-android17"] = {"needs": ["quality"]}
            with self.assertRaises(AssertionError):
                _assert_android17_unified(jobs, workflow)

    def test_gradle_cache_can_be_written_by_public_builds(self) -> None:
        ci = read(".github/workflows/ci.yml")
        release = read(".github/workflows/release.yml")
        self.assertEqual(3, ci.count("cache-encryption-key: ${{ secrets.GRADLE_ENCRYPTION_KEY }}"))
        self.assertEqual(3, release.count("cache-encryption-key: ${{ secrets.GRADLE_ENCRYPTION_KEY }}"))
        self.assertEqual(3, ci.count("cache-read-only: ${{ github.event_name == 'pull_request' }}"))
        self.assertEqual(3, release.count("cache-read-only: false"))

    def test_test_flow_reports_are_not_in_runtime_artifacts(self) -> None:
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            source = read(workflow)
            upload_start = source.index("Upload test-flow runtime") if "Upload test-flow runtime" in source else source.index("Upload release test-flow runtime")
            reports_start = source.index("unit test reports", upload_start)
            runtime_upload = source[upload_start:reports_start]
            self.assertNotIn("build/reports/", runtime_upload)
            self.assertIn("build/test-flow/assets/*.zip", runtime_upload)
            self.assertIn("build/outputs/apk/**/*.apk", runtime_upload)

    def test_shared_fuse_snapshot_is_lightweight_and_uploaded(self) -> None:
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        self.assertIn("capture_shared_fuse_snapshot_once before", script)
        self.assertIn("capture_shared_fuse_snapshot_once after", script)
        self.assertIn("SHARED_FUSE_BEFORE_CAPTURED", script)
        self.assertIn("SHARED_FUSE_AFTER_CAPTURED", script)
        self.assertIn("srx_fuse_host", script)
        self.assertIn("fuse_host.snapshot", script)
        self.assertIn("policy registered", script)
        self.assertIn("capture_shared_fuse_snapshot_once after || true", script)
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            source = read(workflow)
            self.assertIn("Upload shared FUSE snapshots", source)
            self.assertIn("test-flow-shared-fuse-before.txt", source)
            self.assertIn("test-flow-shared-fuse-after.txt", source)
            self.assertIn("hashFiles('temp/test-flow/**/test-flow-shared-fuse-before.txt', 'temp/test-flow/**/test-flow-shared-fuse-after.txt')", source)

    def test_workflows_share_runtime_build_and_failure_artifacts(self) -> None:
        expected_artifacts = {
            "scenario-*-result.txt",
            "test-flow-app-mountinfo.txt",
            "test-flow-logcat.txt",
            "test-flow-module-state.txt",
            "test-flow-backend-diagnostic.txt",
            "test-flow-shared-fuse-before.txt",
            "test-flow-shared-fuse-after.txt",
            "media-health.txt",
            "storage-bad-state-*.txt",
        }
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            source = read(workflow)
            test_flow_build = section(source, "  test-flow-build:", "  test-flow:")
            rust_toolchain = section(
                test_flow_build,
                "      - name: Install pinned Rust toolchain",
                "      - name: Configure Cargo for Android NDK",
            )
            build = section(source, "      - name: Build x86_64 module zip and test app", "      - name: Upload")
            test_flow = section(source, "  test-flow:", "  test-flow-required:")
            artifact = test_flow[test_flow.index("          path: |") :]
            upload = section(test_flow, "      - name: Upload test-flow artifacts", "      - name: Upload shared FUSE snapshots")
            self.assertIn("'temp/test-flow/**/storage-bad-state-*.txt'", upload)
            self.assertIn("'temp/test-flow/**/scenario-*-placement.txt'", upload)
            self.assertIn("            temp/test-flow/**/scenario-*-placement.txt\n", upload)

            self.assertIn("components: clippy", rust_toolchain)
            self.assertIn(
                "cargo clippy --target x86_64-linux-android --release --all-targets --locked",
                test_flow_build,
            )
            self.assertIn("bash .github/scripts/build_test_flow_runtime.sh", build)
            self.assertIn("build/test-flow/native/*", source)
            self.assertIn("SRT_FAIL_FAST: ${{ inputs.device_audit && '0' || '1' }}" if "init-ci-release:" in source else "SRT_FAIL_FAST: 1", test_flow)
            self.assertIn("SRT_SKIP_FINAL_CLEANUP: 0", test_flow)
            self.assertIn("SRT_SCENARIO_TIMEOUT_SECONDS: 300", test_flow)
            for path in expected_artifacts:
                self.assertIn(path, artifact)

        script = read(".github/scripts/build_test_flow_runtime.sh")
        self.assertIn('bash .github/scripts/build_native_tests.sh "$TARGET_TRIPLE" build/test-flow/native', script)
        self.assertIn('cargo build --target "$TARGET_TRIPLE" --release', script)
        self.assertIn('cargo metadata --format-version 1 --no-deps --locked', script)
        self.assertIn('${CARGO_TARGET_DIR_RESOLVED}/${TARGET_TRIPLE}/release/libsrx_core.so', script)
        self.assertIn(":storageRedirectTestApp:assembleDebug", script)
        native_build = read(".github/scripts/build_native_tests.sh")
        self.assertIn('cargo test -p srx_core --target "$target" --no-run --message-format=json', native_build)
        self.assertIn('item.get("executable")', native_build)
        self.assertIn('bash .github/tests/run-native-tests.sh build/test-flow/native "$MODULE_ABI"', read(".github/tests/run-android-test-flow.sh"))
        self.assertIn("run-zn-stage.py", read("scripts/verify-test-flow.ps1"))
        self.assertIn("run-zn-runtime-fixture.sh", read(".github/tests/run-zn-stage.py"))
        self.assertIn('bash .github/tests/run-native-tests.sh "$BUILD_DIR/native" "$MODULE_ABI"', read("scripts/verify-test-flow.sh"))

    def test_every_job_is_bounded_and_build_jobs_wait_for_quality(self) -> None:
        # 缺少 timeout-minutes 的 job 会用 GitHub 的 6 小时默认值，一次挂起就吃满额度
        # 并占住 draft release 阻塞清理；构建 job 不等 quality 则会在格式或快速检查
        # 失败时白跑约 11 分钟机器时间。
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            parsed = yaml.safe_load(read(workflow))
            for name, job in parsed["jobs"].items():
                self.assertIsNotNone(job.get("timeout-minutes"), f"{workflow}:{name}")
            for name in ("module", "app", "test-flow-build"):
                job = parsed["jobs"][name]
                needs = job["needs"]
                needs = [needs] if isinstance(needs, str) else needs
                self.assertIn("quality", needs, f"{workflow}:{name}")

    def test_ndk_version_has_single_source(self) -> None:
        # 本地与 CI 使用不同 NDK 会构建出不同的 hook 实现，因此版本号不得散落在多处：
        # workflow 通过 SRX_NDK_VERSION 引用，本地脚本读 gradle.properties 的同一属性。
        properties = read("gradle.properties")
        match = re.search(r"(?m)^srx\.ndkVersion=(.+)$", properties)
        self.assertIsNotNone(match)
        version = match.group(1).strip()
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            source = read(workflow)
            self.assertEqual(1, source.count(version), workflow)
            self.assertIn('SRX_NDK_VERSION: "%s"' % version, source)
            self.assertIn("./.github/actions/setup-native-cache", source)
        self.assertIn('"ndk;$SRX_NDK_VERSION"', read(".github/actions/setup-native-cache/action.yml"))
        script = read("scripts/build-local-module.ps1")
        self.assertIn('Get-GradleProperty -Name "srx.ndkVersion"', script)

    def test_windows_build_helpers_keep_native_builds_in_wsl(self) -> None:
        module = read("scripts/build-local-module.ps1")
        app = read("scripts/build-local-app.ps1")
        self.assertIn("function Invoke-WslCargoBuild", module)
        # 链接器环境变量已按 ABI 抽成 $LinkerEnv（arm64 / x86_64 两条链路共用同一套 WSL 构建），
        # 断言两个 ABI 的变量名都在，而不是断言某个写死的 "NAME=" 字面量。
        self.assertIn("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", module)
        self.assertIn("CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER", module)
        self.assertIn('"cargo", "build"', module)
        self.assertIn('"build", "--locked"', module)
        self.assertNotIn('Invoke-Checked -FilePath "cargo"', module)
        self.assertIn("function Invoke-WslGradle", app)
        self.assertIn('exec ./gradlew "$@"', app)
        self.assertNotIn("gradlew.bat", app)

    def test_cargo_cache_key_excludes_sources(self) -> None:
        # key 含 src/** 会让每次源码改动都生成新缓存条目，只能靠 restore-keys 只读
        # 回退，随后仍写入一份新缓存，导致缓存无界增长并触发仓库级驱逐。
        for workflow in (".github/workflows/ci.yml", ".github/workflows/release.yml"):
            source = read(workflow)
            for line in re.findall(r"(?m)^\s*key: .*cargo.*$", source):
                self.assertNotIn("src/**", line, f"{workflow}: {line.strip()}")

    def test_scenario_roots_are_exported_to_subshells(self) -> None:
        # 场景函数由 `bash -c` 子 shell 执行，顶层赋值必须显式 export，
        # 否则场景内读到空串，断言路径会退化并失去校验意义。
        assigned = set(re.findall(r"(?m)^([A-Z][A-Z0-9_]*)=", self.bash))
        exported = set()
        for line in re.findall(r"(?m)^export (?!-f)(.*)$", self.bash):
            exported.update(line.split())
        self.assertEqual(set(), assigned - exported)

    def test_adb_su_propagates_remote_exit_status(self) -> None:
        # adb_su 用管道剥离 CR，退出码会取自末尾的 tr 而恒为 0；
        # 子 shell 中 SHELLOPTS 不继承，必须在函数内局部启用 pipefail，
        # 否则 check_file_exists 之类的断言会无条件通过。
        adb_su = section(self.bash, "adb_su()", "adb_write_file()")
        self.assertIn("local -", adb_su)
        self.assertIn("set -o pipefail", adb_su)
        self.assertLess(adb_su.index("set -o pipefail"), adb_su.index("adb_root"))

    def test_initial_storage_recovery_reboots_only_after_timeout(self) -> None:
        recovery = section(
            self.bash,
            "ensure_initial_storage_ready()",
            "media_provider_query_ready()",
        )
        self.assertIn('if wait_storage_ready "initial" 60', recovery)
        self.assertIn("adb reboot", recovery)
        self.assertIn('wait_storage_ready "initial-reboot" 120', recovery)
        self.assertLess(recovery.index("wait_storage_ready"), recovery.index("adb reboot"))
        startup = self.bash[self.bash.index("wait_boot_completed\nacquire_device_run_lock\n") :]
        self.assertIn("ensure_initial_storage_ready", startup)
        self.assertLess(startup.index("read_config_backup"), startup.index("ensure_initial_storage_ready"))

    def test_windows_test_flow_keeps_python_command_as_object(self) -> None:
        script = read("scripts/verify-test-flow.ps1")
        resolver = section(script, "function Get-PythonCommand", "function Get-ResolvedVersionData")
        version = section(script, "function Get-ResolvedVersionData", "function Get-TestAppApk")
        self.assertIn("[pscustomobject]", resolver)
        self.assertIn("$candidate.FilePath", resolver)
        self.assertIn("@($candidate.Arguments)", resolver)
        self.assertNotIn("$candidate[0]", resolver)
        self.assertIn("$python.FilePath", version)
        self.assertIn("@($python.Arguments)", version)

    def test_windows_test_flow_builds_in_wsl_and_runs_device_steps_on_windows(self) -> None:
        script = read("scripts/verify-test-flow.ps1")
        self.assertIn('"--exec", "bash", "-lc"', script)
        self.assertIn("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=aarch64-linux-android29-clang", script)
        self.assertIn('"RUN_DEVICE_SCENARIOS=0"', script)
        self.assertIn('"bash", "scripts/verify-test-flow.sh"', script)
        self.assertIn('Invoke-Checked -FilePath "adb"', script)
        self.assertIn('".github/tests/run-storage-redirect-scenarios.ps1"', script)
        self.assertNotIn('Invoke-Checked -FilePath "cargo"', script)
        self.assertNotIn("gradlew.bat", script)

    def test_test_flow_selects_su_syntax_before_running_remote_commands(self) -> None:
        script = read("scripts/verify-test-flow.ps1")
        resolve = section(script, "function Resolve-AdbSuMode", "function Invoke-AdbSu")
        invoke = section(script, "function Invoke-AdbSu", "function Wait-DeviceBootCompleted")
        self.assertIn("su 0 sh -c 'id -u'", resolve)
        self.assertIn("su -c 'id -u'", resolve)
        self.assertIn("$script:AdbSuMode = $mode", resolve)
        self.assertEqual(1, invoke.count("& adb shell"))
        self.assertNotIn("if ($LASTEXITCODE -eq 0)", invoke)

        shell = read("scripts/verify-test-flow.sh")
        resolve_shell = section(shell, "resolve_adb_su_mode()", "adb_su()")
        invoke_shell = section(shell, "adb_su()", "verify_module_runtime_state()")
        self.assertIn("su 0 sh -c 'id -u'", resolve_shell)
        self.assertIn("su -c 'id -u'", resolve_shell)
        self.assertIn("ADB_SU_MODE", resolve_shell)
        self.assertNotRegex(invoke_shell, r"adb shell .*\|\|\s*adb shell")

    def test_local_test_flow_uses_the_same_bounded_boot_check(self) -> None:
        script = read("scripts/verify-test-flow.ps1")
        shell = read("scripts/verify-test-flow.sh")
        self.assertIn("Wait-DeviceBootCompleted $beforeBoot", script)
        self.assertIn('boot --previous "$before_boot"', shell)
        for entry in (script, shell):
            self.assertIn("device-preflight.py", entry)
            self.assertNotIn("wait-for-device", entry)
        self.assertNotIn("kill-server", script)

    def test_basic_all_leaves_media_cleanup_to_the_device_runner(self) -> None:
        runner = read(
            "tests/storage-redirect-test/app/src/main/java/"
            "me/fakerqu/test/storageredirect/test/StorageRedirectTestRunner.kt"
        )
        all_case = section(runner, "private fun runAllExceptDelete", "private fun runLogged")
        self.assertNotIn("contentResolver.delete", all_case)
        self.assertNotIn("createdMedia", all_case)
        self.assertIn("cleanupBootstrapDirs(bootstrapDirs)", all_case)
        self.assertIn("Remove-CreatedMediaStoreRows", self.powershell)
        self.assertIn("remove_created_mediastore_rows", self.bash)

    def test_device_flow_prevents_and_restores_background_freezing(self) -> None:
        for source in (self.powershell, self.bash):
            self.assertIn("stay_on_while_plugged_in", source)
            self.assertIn("WAKEUP", source)
            self.assertIn("dismiss-keyguard", source)
            self.assertIn("get-inactive", source)
            self.assertIn("set-inactive", source)
            self.assertIn("deviceidle", source)
        self.assertIn("OriginalAppInactive", self.powershell)
        self.assertIn('",${APP_ID},"', self.bash)
        self.assertIn("original_app_inactive", self.bash)

        ps_start = self.powershell.split("\nEnter-DeviceRunLock\n", 1)[1]
        self.assertLess(
            ps_start.index("Backup-DeviceExecutionState"),
            ps_start.index("Prepare-DeviceExecutionState"),
        )
        ps_cleanup = section(
            self.powershell,
            "function Invoke-TestArtifactCleanup",
            "function Restart-App",
        )
        self.assertLess(
            ps_cleanup.index("Restart-MediaProvider"),
            ps_cleanup.index("Restore-DeviceExecutionState"),
        )

        bash_start = self.bash[self.bash.index("wait_boot_completed\nacquire_device_run_lock\n") :]
        self.assertLess(
            bash_start.index("backup_device_execution_state"),
            bash_start.index("prepare_device_execution_state"),
        )
        bash_cleanup = section(self.bash, "cleanup_test_artifacts()", "latest_result()")
        self.assertLess(
            bash_cleanup.index("restart_media_provider"),
            bash_cleanup.index("restore_device_execution_state"),
        )

    def test_no_config_scenario_disables_automatic_app_enablement(self) -> None:
        for source in (self.powershell, self.bash):
            self.assertIn('"auto_enable_redirect_for_new_apps":false', source)
            self.assertIn('"app_config_auto_save":false', source)

    def test_scoped_fuse_start_check_ignores_clean_session_end(self) -> None:
        bash_check = section(
            self.bash,
            "check_scoped_fuse_daemon_started()",
            "run_fuse_daemon_allow_wildcard_scenario()",
        )
        ps_check = section(
            self.powershell,
            "function Test-ScopedFuseDaemonStarted",
            "function Invoke-RuleSandboxScenario",
        )

        for source in (bash_check, ps_check):
            self.assertIn("fuse redirect mount start", source)
            self.assertIn("fuse redirect mount failed", source)
            self.assertIn("daemon hybrid fuse scoped service failed", source)
            self.assertNotIn("fuse redirect session ended", source)
            self.assertLess(
                source.index("fuse redirect mount start"),
                source.index("fuse redirect mount failed"),
            )

    def test_external_abort_file_heartbeat_survives_eventfd_failure(self) -> None:
        host = read("src/fuse_host.rs")
        monitor = section(host, "fn external_abort_monitor_main(", "/// 判定一次心跳")
        self.assertIn("let install_wake_fd = crate::platform::host_beat::ensure_wake_fd();", monitor)
        self.assertNotIn("wait_ms = -1;", monitor)
        # 不论共享页是否可用都读取心跳，文件降级需由陈旧/冷却截止点驱动。
        self.assertIn("let now = paths::monotonic_ms();", monitor)
        self.assertIn("read_beat_preferring_shared()", monitor)
        self.assertIn("read_beat_preferring_shared()", monitor)
        wait = section(host, "fn wait_for_host_beat_signal(", "/// 读取并解析宿主心跳文件")
        self.assertIn("if fd < 0", wait)
        self.assertIn("timeout_ms.clamp(1_000, 60_000)", wait)

    def test_media_monitor_waits_for_restarted_provider_hook(self) -> None:
        bash_wait = section(
            self.bash,
            "wait_media_provider_hook_ready()",
            "print_storage_state()",
        )
        ps_wait = section(
            self.powershell,
            "function Wait-MediaProviderHookReady",
            "function Clear-Targets",
        )
        bash_scenario = section(
            self.bash,
            "run_file_monitor_mediastore_scenario()",
            "app_pid()",
        )
        ps_scenario = section(
            self.powershell,
            "function Invoke-MediaStoreMonitorScenario",
            "function Get-AppPid",
        )

        for source in (bash_wait, ps_wait):
            self.assertIn("java hook open ok", source)
            self.assertIn("stage=init_ok", source)
            self.assertIn("boot_id", source)
            self.assertIn("media_provider_hook_retry", source)
            self.assertIn("storage.redirect.x/zygisk|libsrx_core", source)
        self.assertNotIn("skip_media_provider_restart", bash_wait)
        self.assertIn("stage=init_ok pid=${pid} boot_id=${boot_id}", bash_wait)
        self.assertIn("start_ticks=${current_start_ticks}", bash_wait)
        self.assertNotIn("skip_media_provider_restart", ps_wait)
        self.assertIn("stage=init_ok pid=$mediaPid boot_id=$bootId", ps_wait)
        self.assertIn("start_ticks=$currentStartTicks", ps_wait)
        self.assertIn("for attempt in 1 2", bash_wait)
        self.assertIn("$attempt -le 2", ps_wait)
        self.assertIn('wait_storage_ready "${label}-storage-attempt-${attempt}" 45', bash_wait)
        self.assertIn('Wait-Storage "$Label-storage-attempt-$attempt" 45', ps_wait)
        self.assertIn("restart_media_provider_with_hook_ready", bash_scenario)
        self.assertIn("Restart-MediaProviderWithHookReady", ps_scenario)
        self.assertLess(
            bash_scenario.index("restart_media_provider_with_hook_ready"),
            bash_scenario.index("run_file_monitor_mediastore_success_case"),
        )
        self.assertLess(
            ps_scenario.index("Restart-MediaProviderWithHookReady"),
            ps_scenario.index("Invoke-FileMonitorMediaStoreSuccessCase"),
        )

    def test_initial_and_scenario_two_recover_missing_media_provider_hook(self) -> None:
        bash_standard = section(self.bash, "run_standard_scenario()", "run_scenario()")
        ps_standard = section(
            self.powershell,
            "function Invoke-StandardScenario",
            "function Set-ReadOnlySeed",
        )
        self.assertIn('ensure_media_provider_hook_ready "initial"', self.bash)
        self.assertIn('ensure_media_provider_hook_ready "scenario-${scenario}-before-mediastore"', bash_standard)
        self.assertIn('Confirm-MediaProviderHookReady "initial"', self.powershell)
        self.assertIn('Confirm-MediaProviderHookReady "scenario-$Scenario-before-mediastore"', ps_standard)
        self.assertIn('Wait-MediaProviderReady "$Label-provider" 60', self.powershell)
        self.assertIn('wait_media_provider_ready "${label}-provider" 60', self.bash)
        self.assertNotIn("MediaProvider hook readiness deferred until first app access", self.powershell)
        self.assertNotIn("MediaProvider hook readiness deferred until first app access", self.bash)
        self.assertLess(
            bash_standard.index("ensure_media_provider_hook_ready"),
            bash_standard.index('run_mediastore_create_case "$scenario" "mediastore-sandbox-only"'),
        )
        self.assertLess(
            ps_standard.index("Confirm-MediaProviderHookReady"),
            ps_standard.index("Invoke-MediaStoreCreateCase $Scenario"),
        )

    def test_mediastore_create_case_retries_volume_attach_race(self) -> None:
        """MediaStore 创建重试次数有界，并输出可检索的重试与最终失败标记。"""
        for name, text, case_fn in (
            ("bash", self.bash, "run_mediastore_create_case() {"),
            ("ps", self.powershell, "function Invoke-MediaStoreCreateCase {"),
        ):
            self.assertIn(case_fn, text, name)
            wrapper = text[text.index(case_fn) :]
            wrapper = wrapper[: wrapper.index("\n}")]
            self.assertIn("mediastore_create_retry", wrapper, name)
            self.assertIn("SRT_MEDIASTORE_CREATE_ATTEMPTS", wrapper, name)
            self.assertIn("create_media_failed", wrapper, name)
        # Bash 包装在重试耗尽后输出最终失败标记。
        self.assertIn("mediastore_create_failed", self.bash)

    def test_backend_endpoint_recovery_keeps_app_pid(self) -> None:
        bash_scenario = section(
            self.bash,
            "run_backend_endpoint_recovery_scenario()",
            "run_standard_scenario()",
        )
        ps_scenario = section(
            self.powershell,
            "function Invoke-BackendEndpointRecoveryScenario",
            "function Invoke-TestArtifactCleanup",
        )
        self.assertIn('am force-stop "$APP_ID"', bash_scenario)
        self.assertIn("app-restart", bash_scenario)
        self.assertIn("backend_recovery", bash_scenario)
        self.assertIn("pid", bash_scenario)
        self.assertIn("Restart-App", ps_scenario)
        self.assertIn("app-restart", ps_scenario)
        self.assertIn("MediaProvider", ps_scenario)
        self.assertIn("backend recovery", ps_scenario)
        self.assertIn("pid", ps_scenario)

    def test_quick_media_provider_hot_reload_preserves_processes(self) -> None:
        bash_scenario = section(
            self.bash,
            "run_quick_media_provider_restart_recovery_scenario()",
            "check_health()",
        )
        ps_scenario = section(
            self.powershell,
            "function Invoke-QuickMediaProviderRestartRecoveryScenario",
            "function Invoke-TestArtifactCleanup",
        )
        for source in (bash_scenario, ps_scenario):
            self.assertIn("srxctl remount-running", source)
            self.assertIn("running app remount completed request=", source)
            self.assertIn("quick-before", source)
            self.assertIn("quick-after", source)
        self.assertIn("media_provider", bash_scenario)
        self.assertIn("MediaProvider", ps_scenario)
        self.assertIn("quick_restart_media_provider_pid_changed", bash_scenario)
        self.assertIn("quick restart MediaProvider pid changed", ps_scenario)
        self.assertIn("quick_restart_app_preserved", bash_scenario)
        self.assertIn("quick restart unexpectedly changed running app pid", ps_scenario)
        self.assertIn("quick_restart_app_unexpectedly_changed", bash_scenario)
        self.assertIn("quick restart app pid changed", ps_scenario)
        self.assertIn("wait_media_provider_hook_ready", bash_scenario)
        self.assertIn("Wait-MediaProviderHookReady", ps_scenario)
        self.assertIn("start_app_and_confirm_mount", bash_scenario)
        self.assertIn("Restart-App", ps_scenario)

    def test_quick_media_provider_hot_reload_keeps_processes_running(self) -> None:
        source = read("assets/zygisk_module/bin/srxctl")
        restart = section(source, "restart_media_provider() {", "start_collectors_if_needed() {")
        self.assertIn("write_media_provider_hot_reload_request", restart)
        self.assertIn("signal_media_provider_hot_reload", restart)
        self.assertIn("kill -USR2", source)
        self.assertIn("wait_for_media_provider_hot_reload", restart)
        self.assertNotIn("am force-stop", restart)
        self.assertNotIn("kill -9", restart)
        self.assertNotIn("kill_package_processes", restart)
        self.assertNotIn("srx_restart_running_app", source)
        self.assertIn('request_running_app_remount "$require_running_remount"', restart)
        self.assertIn('[ "$required" = "1" ] && return 1', source)

    def test_quick_media_provider_restart_records_app_after_before_case(self) -> None:
        bash_scenario = section(
            self.bash,
            "run_quick_media_provider_restart_recovery_scenario()",
            "check_health()",
        )
        ps_scenario = section(
            self.powershell,
            "function Invoke-QuickMediaProviderRestartRecoveryScenario",
            "function Invoke-TestArtifactCleanup",
        )
        for source in (bash_scenario, ps_scenario):
            before_case = source.index("quick-before")
            app_pid = source.index("initial_pid", before_case) if "initial_pid" in source else source.index("initialPid", before_case)
            self.assertGreater(app_pid, before_case)

    def test_auto_fuse_parent_mount_covers_nested_mapping(self) -> None:
        mount_paths = section(
            self.bash,
            "expected_mount_paths_for_label()",
            "app_mountinfo_has_expected_paths()",
        )
        scenario_four = re.search(r"(?ms)^    4\)\n(.*?)(?=^\s*esac)", mount_paths)
        self.assertIsNotNone(scenario_four)
        self.assertIn('"${REAL_ROOT}/Download"', scenario_four.group(1))
        self.assertNotIn('"${REAL_ROOT}/Download/SrtProbe"', scenario_four.group(1))

    def test_app_restart_waits_for_previous_process_to_exit(self) -> None:
        bash_start = section(self.bash, "start_app_and_confirm_mount()", "wait_storage_ready()")
        bash_wait = section(self.bash, "wait_app_process_stopped()", "resume_hot_reload_app()")
        ps_stop = section(self.powershell, "function Stop-AppAndWaitFuseCleanup", "function Invoke-ConfigHotReloadScenario")
        ps_wait = section(self.powershell, "function Wait-AppProcessStopped", "function Test-AppHasNoStaleFuseMount")
        self.assertIn("wait_app_process_stopped 10", bash_start)
        self.assertIn('previous_pid="$(app_pid)"', bash_start)
        self.assertIn('quick-initial-app', bash_start)
        self.assertIn("app_pid", bash_wait)
        self.assertIn("Wait-AppProcessStopped", ps_stop)
        self.assertNotIn('RequireStateCleanup', ps_stop)
        self.assertNotIn('test ! -e', ps_stop)

        quick_bash = section(self.bash, "run_quick_media_provider_restart_recovery_scenario()", "check_health()")
        quick_ps = section(self.powershell, "function Invoke-QuickMediaProviderRestartRecoveryScenario", "function Get-TargetPath")
        self.assertIn("ensure_current_app_mount_confirmed", quick_bash)
        self.assertIn("Get-AppPid", quick_ps)
        self.assertIn("Wait-AppMountConfirmed", quick_ps)
        self.assertIn("Get-AppPid", ps_wait)

    def test_media_provider_hot_reload_protocol_is_present(self) -> None:
        source = read("src/java_hook/hot_reload.rs")
        java_hook = read("src/java_hook.rs")
        specialize_post = read("src/lifecycle/specialize_post.rs")
        module_paths = read("src/platform/module_paths.rs")
        log_daemon = read("src/log_daemon.rs")
        srxctl = read("assets/zygisk_module/bin/srxctl")
        self.assertIn("MEDIA_PROVIDER_HOT_RELOAD_REQUEST_FILE", source)
        # 回执文件由 daemon 代写：MP 域对模块目录无写权限，MP 侧只发 HotReload 标签。
        self.assertIn("MEDIA_PROVIDER_HOT_RELOAD_ACK_FILE", module_paths)
        self.assertIn("MEDIA_PROVIDER_HOT_RELOAD_ACK_FILE", log_daemon)
        self.assertIn("stage=hot_reload_ok", log_daemon)
        self.assertIn("SIGUSR2", source)
        # 唤醒走自管道：信号处理器只 write 一个字节，监视线程 poll 等待。
        self.assertIn("SIGNAL_PIPE_WRITE_FD", source)
        self.assertIn("drain_signal_pipe", source)
        self.assertIn("hot_reload_completed_count", srxctl)
        self.assertIn('boot_id=$boot_id"', srxctl)
        self.assertIn("stage=hot_reload_ok", srxctl)
        self.assertEqual(2, srxctl.count('hot_reload_completed_count "$request_id" "$provider_pid"'))
        self.assertIn("start_hot_reload_after_specialize", java_hook)
        init_section = section(java_hook, "fn init(", "pub fn start_hot_reload_after_specialize")
        self.assertNotIn("hot_reload::start();", init_section)
        self.assertIn("java_hook::start_hot_reload_after_specialize();", specialize_post)

    def test_hot_reload_has_no_manual_app_restart_notice(self) -> None:
        srxctl = read("assets/zygisk_module/bin/srxctl")
        controller = read("app/src/main/java/org/srx/manager/data/RootModuleController.kt")
        dashboard = read("app/src/main/java/org/srx/manager/ui/screen/DashboardScreen.kt")
        for source in (srxctl, controller, dashboard):
            self.assertNotIn("srx_restart_running_app", source)
            self.assertNotIn("MediaProviderRestartNotice", source)
        self.assertIn("重新挂载运行中应用", dashboard)

    def test_remount_ui_reports_completion_and_serializes_requests(self) -> None:
        view_model = read("app/src/main/java/org/srx/manager/ui/SrxViewModel.kt")
        self.assertIn("private val remountMutex = Mutex()", view_model)
        self.assertIn("正在重新挂载运行中应用（等待完成）", view_model)
        self.assertIn("finally {", section(view_model, "fun restartMediaProvider()", "fun refreshLogs()"))

    def test_running_app_remount_is_requested_after_provider_hot_reload(self) -> None:
        srxctl = read("assets/zygisk_module/bin/srxctl")
        daemon = read("src/daemon.rs")
        log_daemon = read("src/log_daemon.rs")
        self.assertIn("request_running_app_remount", srxctl)
        self.assertIn('control_request="reconcile-running:$request_id"', srxctl)
        self.assertIn('"$daemon_bin" control "$control_request"', srxctl)
        self.assertIn("running_app_remount_completed_count", srxctl)
        self.assertIn("running app remount timed out request=", srxctl)
        self.assertIn("reconcile-app)", srxctl)
        self.assertIn("running app remount rejected request=", srxctl)
        self.assertIn('if ! request_running_app_remount "$require_running_remount"; then', srxctl)
        self.assertIn("take_reconcile_request", daemon)
        self.assertIn("control_reconcile", daemon)
        self.assertIn("running app remount completed request=", daemon)
        self.assertIn('const CONTROL_RECONCILE_RUNNING: &str = "reconcile-running"', log_daemon)
        self.assertIn("RECONCILE_REQUEST", log_daemon)

    def test_single_app_hot_reload_uses_targeted_reconcile_and_first_write(self) -> None:
        bash = read(".github/tests/run-storage-redirect-scenarios.sh")
        powershell = read(".github/tests/run-storage-redirect-scenarios.ps1")
        bash_case = section(bash, "run_config_hot_reload_scenario() {", "run_backend_endpoint_recovery_scenario() {")
        ps_case = section(powershell, "function Invoke-ConfigHotReloadScenario", "function Invoke-BackendEndpointRecoveryScenario")
        for source in (bash_case, ps_case):
            self.assertIn("reconcile-app", source)
            self.assertIn("hot-update-mapped-first", source)
            self.assertNotIn("remount-running", source)
            self.assertNotRegex(source, r"attempt\s*-le\s*20|seq 1 20")
        self.assertIn("remount-running", section(
            read(".github/tests/run-storage-redirect-scenarios.sh"),
            "run_quick_media_provider_restart_recovery_scenario()",
            "check_health()",
        ))

    def test_editor_reconcile_reloads_disk_config_before_targeted_remount(self) -> None:
        daemon = read("src/daemon.rs")
        repository = read("app/src/main/java/org/srx/manager/data/SrxRepository.kt")
        view_model = read("app/src/main/java/org/srx/manager/ui/SrxViewModel.kt")
        srxctl = read("assets/zygisk_module/bin/srxctl")
        self.assertIn('control_request="reconcile-app:$request_id:$target_packages"', srxctl)
        self.assertIn('"$daemon_bin" control "$control_request"', srxctl)
        self.assertIn('config.reload_force()', daemon)
        self.assertRegex(daemon, r'control_reconcile\s*\.as_ref\(\)\s*\.map_or\(changed_packages\.as_deref\(\),\s*\|request\|\s*\{?\s*request\.packages\.as_deref\(\)')
        self.assertIn('reconcileRunningApps(setOf(app.packageName))', view_model)
        self.assertIn('reconcileRunningApps(targets)', view_model)
        self.assertIn('reconcileRunningApps(setOf(packageName))', view_model)
        self.assertNotIn('reconcileRunningApps(setOf(pkg))', repository)

    def test_module_boot_recovers_missing_media_provider_hook_once(self) -> None:
        install = read(".github/tests/install-storage-redirect-module.sh")
        wait = section(
            install,
            "wait_media_provider_hook_ready()",
            "verify_media_provider_hook_with_reboot_retry()",
        )
        recovery = section(
            install,
            "verify_media_provider_hook_with_reboot_retry()",
            "install_test_app_before_module_boot",
        )

        self.assertIn("stage=init_ok pid=${pid} boot_id=${boot_id}", wait)
        self.assertNotIn("media_provider_hook_check_skipped", wait)
        self.assertIn("stage=init_ok pid=${pid} boot_id=${boot_id}", wait)
        self.assertIn("start_ticks=${current_start_ticks}", wait)
        self.assertIn('wait_media_provider_hook_ready "module-boot" 60', recovery)
        self.assertIn('wait_media_provider_hook_ready "module-restart" 60', recovery)
        self.assertIn("wait_for_reboot 420", recovery)
        self.assertIn('wait_media_provider_hook_ready "module-clean-boot" 120', recovery)
        self.assertEqual(1, recovery.count("wait_for_reboot 420"))
        self.assertLess(
            recovery.index('wait_media_provider_hook_ready "module-boot"'),
            recovery.index("wait_for_reboot 420"),
        )
        self.assertLess(
            recovery.index("wait_for_reboot 420"),
            recovery.index('wait_media_provider_hook_ready "module-clean-boot"'),
        )
        # 进程级自愈必须先于整机重启：先重启 MediaProvider 进程重新走 specialize，
        # 只有自愈仍不生效才付出整机重启代价。
        self.assertIn("restart_media_provider_process", recovery)
        self.assertLess(
            recovery.index('wait_media_provider_hook_ready "module-boot"'),
            recovery.index("restart_media_provider_process"),
        )
        self.assertLess(
            recovery.index("restart_media_provider_process"),
            recovery.index('wait_media_provider_hook_ready "module-restart"'),
        )
        self.assertLess(
            recovery.index('wait_media_provider_hook_ready "module-restart"'),
            recovery.index("wait_for_reboot 420"),
        )
        self.assertLess(
            install.index("restart_media_provider_process() {"),
            install.index("verify_media_provider_hook_with_reboot_retry()"),
        )
        # 失败现场必须能区分"Zygisk 整体没注入"与"只漏了 MediaProvider"。
        self.assertIn("module_zygisk_files", wait)
        self.assertIn("module_mapped_processes", wait)
        self.assertIn("module_running_log_tail", wait)
        self.assertIn("defer_media_provider_hook_check_for_lazy_provider", install)
        self.assertIn("MediaProvider 采用惰性启动", install)

    def test_android17_skips_provider_restart_that_detaches_fuse_storage(self) -> None:
        source = read(".github/tests/run-storage-redirect-scenarios.sh")
        restart = section(source, "restart_media_provider() {", "ensure_monitor_collector()")
        self.assertIn('[ "$sdk" -ge 37 ]', restart)
        self.assertIn("can detach emulated storage", restart)

        boot = read("assets/zygisk_module/service.d/boot.sh")
        deferred = section(boot, "restart_media_provider_for_deferred_hooks() {", "  media_pkgs=")
        self.assertIn('getprop ro.build.version.sdk', deferred)
        self.assertIn('skip MediaProvider restart for lazy Android', deferred)

    def test_package_event_wait_never_blocks_on_fifo_open(self) -> None:
        # FIFO 的 open(O_RDONLY) 在对端缺失时会无限期阻塞，而 `read -t` 的超时只约束
        # 读取、管不到 open：收集器一旦卡在这里就再也不会消费 package_events.log，
        # 新装应用自动开启、卸载清理与基线更新会全部静默失效（真机实测收集器
        # wchan=wait_for_partner、offset 恒为 0，而事件已堆积在日志里）。
        # 因此等待必须自持读写两端（fd 3）+ 监听进程存活检查，不得回到裸输入重定向。
        events = read("assets/zygisk_module/service.d/config_events.sh")
        collector = section(
            events,
            "start_package_event_collector() {",
            "\nstart_config_event_collector() {",
        )
        # 自持读写两端：裸输入重定向（`< "$notification_fifo"`）会在对端缺失时阻塞在
        # wait_for_partner，收集器从此不再消费事件日志。
        self.assertIn('exec 3<>"$notification_fifo"', collector)
        self.assertIn('read -t "$event_wait_seconds" -r event_line <&3', collector)
        self.assertNotIn('< "$notification_fifo"', collector)
        # 监听进程存活检查：它退出时要能跳出内层循环重新拉起，而不是继续空等到下个
        # 自愈周期。
        self.assertIn('kill -0 "$watcher_pid"', collector)
        # 监听进程整个生命周期只建一次：每轮自愈都重建一次 inotifyd + FIFO，等于把
        # 「事件驱动」退化成每 5 秒一轮的 fork/exec 风暴（空闲期最大的常驻开销）。
        self.assertIn("watcher_ready", collector)
        self.assertIn("mkfifo", collector)
        self.assertEqual(collector.count('mkfifo "$notification_fifo"'), 1)
        # 没有 mkfifo 的极旧系统必须仍有降级路径，功能不降级。
        self.assertIn("legacy polling path", collector)

    def test_package_event_deadline_ignores_unrelated_log_events(self) -> None:
        events = read("assets/zygisk_module/service.d/config_events.sh")
        collector = section(
            events,
            "start_package_event_collector() {",
            "\nstart_config_event_collector() {",
        )
        self.assertIn('inotifyd - "$LOGS_DIR":wcmdn', collector)
        self.assertIn("event_wait_deadline=$((deadline_now + event_wait_budget))", events)
        self.assertIn("event_wait_seconds=$((event_wait_deadline - deadline_now))", collector)
        self.assertIn('*)', collector)
        self.assertIn('package_event_slow_path', collector)
        self.assertIn('while [ "$debounce_rounds" -lt 16 ]', collector)
        self.assertIn("compute_package_event_wait_budget", collector)
        self.assertNotIn('event_wait_seconds="${PACKAGE_EVENT_IDLE_WAIT_SECONDS:-1800}"', collector)
        self.assertNotIn('event_wait_seconds="${PACKAGE_EVENT_FALLBACK_WAIT_SECONDS:-10}"', collector)

    def test_test_app_install_waits_for_package_service(self) -> None:
        install = read(".github/tests/install-storage-redirect-module.sh")
        section_text = section(install, "install_test_app_before_module_boot()", "ensure_test_app_available()")
        self.assertIn("cmd package list packages", section_text)
        self.assertIn("APP_INSTALL_ATTEMPTS", section_text)
        self.assertIn("adb reconnect", section_text)

    def test_test_flow_waits_for_services_after_module_reboot(self) -> None:
        flow = read(".github/tests/run-android-test-flow.sh")
        post_install = section(
            flow, 'bash .github/tests/install-storage-redirect-module.sh', 'run_setup_phase "验证活动模块摘要"'
        )
        self.assertIn("wait_for_adb_ready", post_install)
        self.assertIn("package_service_deadline", post_install)
        self.assertIn("cmd package list packages", post_install)

    def test_android17_disables_graphics_readback_before_and_after_module_reboot(self) -> None:
        flow = read(".github/tests/run-android-test-flow.sh")
        workaround = section(
            flow,
            "android17_disable_graphics_readback()",
            "prepare_device_health\n",
        )
        post_install = section(
            flow, 'bash .github/tests/install-storage-redirect-module.sh', 'run_setup_phase "验证活动模块摘要"'
        )

        self.assertIn("service call window 137 i32 0", workaround)
        self.assertIn("service call window 135", workaround)
        self.assertIn(r"Parcel\([[:space:]]*00000000", workaround)
        self.assertIn("test-flow-graphics-state.txt", workaround)
        self.assertIn('[ "$sdk" -ne 37 ]', workaround)
        self.assertIn("cmd package list packages -d --user 0", workaround)
        self.assertIn("pidof com.android.systemui", workaround)
        self.assertIn("pidof system_server", workaround)
        self.assertIn("stable_system_server_pid", workaround)
        self.assertIn("stable_isTaskSnapshotSupported", workaround)
        self.assertIn("SystemUI 是 persistent 系统进程", workaround)
        self.assertNotIn("killall com.android.systemui", workaround)
        self.assertIn("sleep 8", workaround)
        self.assertIn('android17_disable_graphics_readback "初次启动后"', flow)
        self.assertIn('android17_disable_graphics_readback "模块重启后"', post_install)
        self.assertEqual(3, flow.count("android17_disable_graphics_readback"))
        self.assertLess(
            post_install.index('android17_disable_graphics_readback "模块重启后"'),
            post_install.index("=== shell_packages ==="),
        )

    def test_scenario_runner_recovers_transient_adb_boot_errors(self) -> None:
        flow = read(".github/tests/run-storage-redirect-scenarios.sh")
        boot = section(flow, "wait_boot_completed()", "backup_device_execution_state()")
        self.assertIn("adb get-state", boot)
        self.assertIn('adb -s "$ANDROID_SERIAL" reconnect', boot)
        self.assertNotIn("adb reconnect offline", boot)
        self.assertIn("timeout 10s adb shell getprop sys.boot_completed", boot)

    def test_fixture_preflight_waits_for_a_readable_volume(self) -> None:
        shell = read(".github/tests/run-storage-redirect-scenarios.sh")
        powershell = read(".github/tests/run-storage-redirect-scenarios.ps1")
        wait = section(shell, "wait_storage_ready() {", "wait_scenario_app_view() {")
        self.assertIn('wait_storage_ready "fixture-preflight" 90\ninitialize_public_fixture_paths', shell)
        ps_start = powershell[powershell.index("$script:ExitCode = 0"):]
        self.assertLess(ps_start.index('Wait-Storage "fixture-preflight"'), ps_start.index("Initialize-PublicFixturePaths"))
        with tempfile.TemporaryDirectory() as directory:
            driver = '''REAL_ROOT=/storage/emulated/0
sleep() { :; }
timeout() {
    [[ "$*" == *"ls -A '$REAL_ROOT'"* ]] || return 2
    if [ ! -e mounted ]; then touch mounted; return 1; fi
    echo ready > received
}
print_storage_state() { :; }
'''
            run = subprocess.run([BASH, "-c", driver + wait + "\nwait_storage_ready preflight 1"],
                                 cwd=directory, capture_output=True, text=True, timeout=5)
            self.assertEqual(0, run.returncode, run.stderr)
            self.assertTrue((Path(directory) / "received").exists())

    def test_bash_root_timeout_wraps_the_adb_executable_not_shell_function(self) -> None:
        flow = read(".github/tests/run-storage-redirect-scenarios.sh")
        root = section(flow, "adb_root()", "adb_write_file()")
        start = section(flow, "start_app_and_confirm_mount()", "wait_storage_ready()")

        self.assertIn('timeout_command=(timeout --foreground "${ADB_ROOT_TIMEOUT_SECONDS}s")', root)
        self.assertIn("adb_su_timeout()", root)
        self.assertIn('adb_su_timeout 30 ": > \'$LOG_PATH\' 2>/dev/null || true"', start)
        self.assertNotRegex(flow, r"timeout(?: --foreground)? [0-9]+s? adb_su(?:\s|$)")
        self.assertIn('--seconds', section(flow, "wait_app_mount_confirmed()", "scenario_from_label()"))
        self.assertIn('adb_su_timeout "$host_timeout_seconds"', section(flow, "wait_service_result()", "scenario_from_label()"))
        self.assertIn('adb_su_timeout "$host_timeout_seconds"', section(flow, "wait_config_applied()", "service_case_timeout_seconds()"))

    def test_service_result_remains_authoritative_after_nonzero_adb_start(self) -> None:
        flow = read(".github/tests/run-storage-redirect-scenarios.sh")
        service = section(flow, "run_service_case()", "run_write_case()")
        start = service.index('start_output="$(timeout 90 adb shell am start-foreground-service')
        nonzero = service.index('if [ "$start_status" -ne 0 ]; then', start)
        nonzero_end = service.index('\n    fi\n    if [ "$start_status" -eq 0 ]', nonzero)
        result = service.index(
            'if wait_service_result "$timeout_seconds" "$freshness_marker" "$test_case" >"$output_file"; then',
            nonzero_end,
        )

        self.assertLess(start, nonzero)
        self.assertLess(nonzero, result)
        self.assertIn("service_start_status_nonzero", service[nonzero:nonzero_end])
        self.assertNotIn("return", service[nonzero:nonzero_end])

    def test_powershell_service_start_is_bounded_and_result_remains_authoritative(self) -> None:
        flow = read(".github/tests/run-storage-redirect-scenarios.ps1")
        service = section(flow, "function Invoke-ServiceCase {", "function Test-FreshAppEnabled")
        helper = section(flow, "function Invoke-AdbWithTimeout {", "function Invoke-Su {")
        start = service.index('Invoke-AdbWithTimeout -Arguments $args -TimeoutSeconds 90')
        nonzero = service.index('if ($startResult.ExitCode -ne 0)', start)
        result = service.index('$result = Wait-ServiceResult $timeoutSeconds $freshnessMarker $TestCase', nonzero)

        self.assertIn("WaitForExit($TimeoutSeconds * 1000)", helper)
        self.assertIn("$process.Kill($true)", helper)
        self.assertIn("service_start_status_nonzero", service[nonzero:result])
        self.assertNotIn("return", service[nonzero:result])
        self.assertLess(start, nonzero)
        self.assertLess(nonzero, result)

    def test_download_owner_wait_is_bounded_and_cleans_host_resources(self) -> None:
        bash = read(".github/tests/run-storage-redirect-scenarios.sh")
        bash_scenario = section(
            bash,
            "run_download_owner_attribution_scenario() {",
            "\nrun_system_uid_attribution_scenario()",
        )
        flow = read(".github/tests/run-storage-redirect-scenarios.ps1")
        scenario = section(
            flow,
            "function Invoke-DownloadOwnerAttributionScenario {",
            "function Invoke-SystemUidAttributionScenario",
        )
        code = "\n".join(
            line for line in scenario.splitlines() if not line.strip().startswith("#")
        )
        cleanup = code.index("rm -rf '$BackendRoot/$DlOwnerRequestRel'")
        restart = code.index('Restart-App "scenario-$Scenario/dlowner-apprestart"')
        service = code.index("Invoke-ServiceCase", restart)
        finally_block = code.index("} finally {", service)

        self.assertLess(cleanup, restart)
        self.assertLess(restart, service)
        self.assertIn("AddSeconds(30)", code)
        self.assertIn("Invoke-AdbWithTimeout", code[restart:service])
        self.assertIn("Set-DownloadTestNetwork prepare", code)
        self.assertIn("Set-DownloadTestNetwork restore", code[finally_block:])
        self.assertIn("$isEmulator", code)
        self.assertIn("$dlServer.Kill()", code[finally_block:])
        self.assertIn("$dlServer.WaitForExit(5000)", code[finally_block:])
        self.assertIn('"reverse", "--remove", "tcp:$dlPort"', code[finally_block:])
        self.assertIn('Remove-Item -LiteralPath $dlDir -Recurse -Force', code[finally_block:])
        self.assertIn("$serverStart.ArgumentList.Add([string]$argument)", code)
        self.assertIn('adb_su_timeout 10 "test -d', bash_scenario)
        self.assertIn('echo "error: 映射目标 30s 内未出现', bash_scenario)
        self.assertIn("SRT_DL_REVERSE_PORT=\"$dl_reverse_port\"", bash_scenario)
        self.assertIn("timeout 15 adb reverse --remove", bash_scenario)
        self.assertIn('SRT_DL_TMP_DIR="$dl_dir"', bash_scenario)
        self.assertIn("set_download_test_network prepare || return 1", bash_scenario)
        self.assertIn("set_download_test_network restore", bash_scenario)

    def test_sandbox_rebuild_prepares_parent_group_before_module_start(self) -> None:
        bash_case = section(
            self.bash, "    41)\n      # 沙盒根", "      ;;"
        )
        ps_case = section(
            self.powershell, "    if ($Scenario -eq 41) {", "    # 未自行预置夹具"
        )
        for fixture in (bash_case, ps_case):
            self.assertIn("parent_gid=", fixture)
            self.assertIn("stat -c %g", fixture)
            self.assertLess(fixture.index("chgrp"), fixture.index("rm -rf"))
            self.assertNotIn("chown -R", fixture)
        bash_check = section(
            self.bash, "run_sandbox_root_metadata_scenario() {", "run_scenario() {"
        )
        ps_check = section(
            self.powershell, "function Invoke-SandboxRootMetadataScenario {",
            "function Invoke-Scenario {",
        )
        for checks in (bash_check, ps_check):
            self.assertNotIn("chgrp", checks)
        self.assertIn('check_private_tree_native_metadata "${label}-rebuild"', bash_check)
        self.assertIn('check_private_tree_native_metadata "${label}-post-write"', bash_check)
        self.assertIn('Test-PrivateTreeMetadata $Scenario "private-tree-rebuild"', ps_check)
        self.assertIn('Test-PrivateTreeMetadata $Scenario "private-tree-post-write"', ps_check)

    def test_android17_diagnostics_do_not_report_expected_missing_files(self) -> None:
        flow = read(".github/tests/run-storage-redirect-scenarios.sh")
        storage = section(flow, "print_storage_state()", "run_service_case()")

        self.assertIn("optional_storage_alias_absent path=", storage)

    def test_media_provider_readiness_rejects_query_errors_and_uses_registered_provider(self) -> None:
        flow = read(".github/tests/run-storage-redirect-scenarios.sh")
        query = section(flow, "media_provider_query_ready()", "wait_media_provider_ready()")
        self.assertIn('timeout 15s adb shell content query', query)
        self.assertIn("No result found.", query)
        readiness = section(flow, "wait_media_provider_ready()", "media_provider_pid()")
        self.assertIn("local uris=(\"content://media/external_primary/file\")", readiness)
        hook = section(flow, "ensure_media_provider_hook_ready()", "restart_media_provider_with_hook_ready()")
        self.assertIn('wait_media_provider_ready "${label}-provider" 60', hook)
        self.assertNotIn("if media_provider_is_lazy; then", hook)
        # 这两个兜底调用必须带超时（防止模拟器半死后无限挂起），且用整组终止而不是
        # --foreground：后者只杀直接子进程，adb 孙进程会占住 stdout 让 job 静默挂住。
        self.assertIn("timeout --kill-after=30s 120s bash -c 'check_health'", flow)
        self.assertIn(
            "timeout --kill-after=30s 180s bash -c 'capture_test_flow_artifacts'", flow
        )
        pid = section(flow, "media_provider_pid()", "wait_media_provider_hook_ready()")
        self.assertIn('adb shell sh < "$SRT_MEDIA_PROVIDER_PID_SCRIPT"', pid)
        self.assertIn('media-provider-pid.sh', flow)
        self.assertIn('media-provider-pid.sh', self.powershell)
        self.assertIn('media-provider-pid.sh', read(".github/tests/install-storage-redirect-module.sh"))

    def test_bash_prepares_mapping_source_on_real_backend(self) -> None:
        prepare = section(
            self.bash,
            "prepare_backend_core_targets()",
            "clean_targets()",
        )
        clean = section(self.bash, "clean_targets()", "clean_results()")

        self.assertIn("'${BACKEND_ROOT}/Download/Test'", prepare)
        self.assertIn("'${BACKEND_ROOT}/Download/SrtPriority'", prepare)
        self.assertIn("'${BACKEND_ROOT}/Download/SrtPriorityMapped'", prepare)
        self.assertIn("test -d '${BACKEND_ROOT}/Download/Test'", prepare)
        self.assertIn("test -d '${BACKEND_ROOT}/Download/SrtPriority'", prepare)
        self.assertNotIn("'${REAL_ROOT}/Download/Test'", prepare)
        self.assertIn("prepare_backend_core_targets", clean)
        self.assertIn("export -f", self.bash)
        self.assertRegex(self.bash, r"export -f [^\n]*prepare_backend_core_targets")
        self.assertLess(
            clean.index("prepare_backend_core_targets"),
            clean.index("fix_private_backend_permissions"),
        )

    def test_mediastore_insert_patches_public_data_not_sandbox_relative(self) -> None:
        """insert 必须补公共形态的 _data，且不得把沙箱前缀写进 relative_path。

        MediaProvider 的 assertPrivatePathNotInValues 会把 _data 与 relative_path 两个字段都送进
        FileUtils.isDataOrObbRelativePath()：只要其一出现 Android/data|obb 形态且调用方无权访问，
        该次 insert 立即抛 IllegalArgumentException("Inserting private file: ... is not allowed")，
        场景 2 的 mediastore_create_file 随之返回 null。ensureFileColumns 又以 _data 是否为空分流，
        只有 _data 非空时才按该路径建父目录并跳过 relative_path 落点校验。因此守卫锁定：
        1. insert 且原本没有 _data 时必须补 _data；
        2. 补进去的 _data 与 relative_path 都必须是公共显示路径，不能带 Android/data 沙箱前缀；
        3. 不得再引入向 relative_path 写沙箱相对段的 helper；
        4. 补 _data 必须以「物理落点在沙箱内」为前置条件。
        """
        java = read("java_src/org/srx/hook/Hooker.java")
        patch = section(java, "private static ContentValuesPatch patchContentValues(", "\n  /**")
        self.assertIn('if (insertLike && dataKey == null) {', patch)
        self.assertIn('patched.put("_data", publicPath);', patch)
        self.assertIn("buildMediaStoreProbePath(relativePath, insertDisplayName, callerUid)", patch)
        # 沙箱前缀一旦进入 relative_path 就会被 MediaProvider 拒绝，helper 不得回归。
        self.assertNotIn("resolveMediaStoreSandboxRelativePath", java)
        # _data 用的必须是显示路径构造器，而不是物理路径构造器，否则同样命中私有路径校验。
        data_section = section(patch, 'if (insertLike && dataKey == null) {', "    if (!insertLike")
        self.assertNotIn("resolveMediaStoreDirectPathForValues", data_section)
        # 补 _data 会让 patchedAny 变真，下游据此把该 URI 登记成重定向目标。被 allowed_real_paths
        # 放行的路径本不该重定向，登记后随后的 open 会以 mapped_resolve_miss 失败，表现就是
        # Android 13 场景 16 的 createMedia returned null。因此必须先判定写入确实进沙箱。
        self.assertIn("&& mediaStoreValueLandsInSandbox(publicPath, callerUid)) {", data_section)
        helper = section(
            java,
            "private static boolean mediaStoreValueLandsInSandbox(",
            "\n  /**",
        )
        self.assertIn("resolveMediaStoreDirectPathForValues(path, callerUid)", helper)
        self.assertIn("isSrxSandboxFallbackPath(directPath, callerUid)", helper)

    def test_mediastore_pending_update_replays_public_target(self) -> None:
        """发布 pending 文件的 update 必须回填公共目标，不能在 ensureFileColumns 里露出沙箱路径。

        insert 成功后 MediaProvider 会在发布 pending 的 update 中再次执行 ensureFileColumns；
        若此时 values 露出 Android/data 私有目录，会以“禁止插入私有文件”结束。守卫锁定
        providerMediaFileColumnCallback 的 pending 回填分支写入的是公共 _data 与公共 relative_path。
        """
        java = read("java_src/org/srx/hook/Hooker.java")
        callback = section(
            java,
            "public Object providerMediaFileColumnCallback(",
            "private static boolean isInsertLikeMutation(",
        )
        self.assertIn('values.put(MediaStore.MediaColumns.DATA, pendingContext.publicPath);', callback)
        self.assertIn("mediaStoreRelativePath(pendingContext.publicPath)", callback)

    def test_mount_status_markers_are_not_written(self) -> None:
        """不得再往应用数据目录写 `.srx_mount_status_<pid>` 标记文件。

        旧实现按 PID 命名标记，应用每次重启都是新 PID 而清理只删「当前 PID」那一个，于是
        历史文件在 /data/user/0/<包名>/ 下无限累积。守卫锁定：生产源码里只有遗留清理模块可以
        提到该前缀，且它只做删除；一旦有人重新引入写路径，这里必须失败。
        """
        sources = sorted((ROOT / "src").rglob("*.rs"))
        offenders = []
        for path in sources:
            rel = path.relative_to(ROOT).as_posix()
            text = path.read_text(encoding="utf-8")
            if ".srx_mount_status_" not in text:
                continue
            if rel != "src/legacy_mount_marker.rs":
                offenders.append(rel)
        self.assertEqual([], offenders, "只有遗留清理模块可以引用该前缀")

        legacy = read("src/legacy_mount_marker.rs")
        self.assertIn('const LEGACY_MARKER_PREFIX: &str = ".srx_mount_status_";', legacy)
        # 清理模块只能删，不能建：出现 open/create/write 即说明写路径复活了。
        for forbidden in ("O_CREAT", "fs::write", "File::create", "OpenOptions"):
            self.assertNotIn(forbidden, legacy)

    def test_mount_readiness_is_observed_not_awaited(self) -> None:
        """应用侧的就位判定必须是**一次观测**：不等回执、不轮询、不睡眠、不把 fd 带过域边界。

        历史教训三条，方向各不相同，必须同时守住：

        1. 早期靠 daemon 写状态文件，文件写失败或进程被杀就让应用永远等不到确认；
        2. 之后改成应用自己读 mountinfo 认领挂载，但判据挂在模块标识（`srx_fuse_*` 源、
           `tmp/real_storage` 锚点）上，标识一旦被隐藏/原生化，判据就**静默失效**；
        3. 再之后改成「应用发请求时保留连接、执行方回 4 字节回执」。这条通道在本项目里
           **不可能成立**：socket 由 zygote 域创建，应用 specialize 之后属于 untrusted_app
           域，`read` 被 SELinux 直接拒绝（真机 AVC：`denied { read } ... dev="sockfs"
           tcontext=u:r:zygote:s0 tclass=unix_stream_socket`）。应用侧拿到 `-EACCES`，而
           执行方在同一毫秒写成功——每次启动白等 50~60ms，还留下一条可观测的审计行。

        现在的判据只依赖「挂载表里能不能看见自己的视图」（沙箱根 / 本会话的 fuse 视图根），
        与模块标识无关，且判定不做任何等待。
        """
        post = read("src/lifecycle/specialize_post.rs")
        wait = section(post, "fn conclude_mount_readiness(", "\nfn log_post_perf(")
        self.assertIn("app_redirect_mounts_in(0, package_name)", wait)
        # 判定不得引入任何形式的等待/轮询。
        for forbidden in ("poll(", "usleep", "thread::sleep", "await_mount_ack", "budget_ms"):
            self.assertNotIn(forbidden, wait)
        # 结论只有「观测到」与「没结论」两级：应用侧没有执行方回执，"失败"无从判定，
        # 执行方的结论由它自己记（`perf companion mount ... ok=`）。
        self.assertIn('"app mount confirmed pid={}', post)
        self.assertIn('"app mount unconcluded pid={}', post)
        self.assertNotIn('"app mount failed pid={}', post)
        for prefix in ('"app mount confirmed pid={}', '"app mount unconcluded pid={}'):
            start = post.index(prefix)
            end = post.index(');', start)
            self.assertIn('pkg={}', post[start:end])
        # 旧的混淆措辞不得回归。
        self.assertNotIn("mount unknown/failed", post)

        # 回执通道整套机制必须保持删除状态：留一个 fd 跨域边界既是泄漏面，也是可观测痕迹。
        self.assertFalse(
            (ROOT / "src/lifecycle/companion_ack.rs").exists(),
            "回执通道在 SELinux 域迁移下不可能成立，不得复活",
        )
        flow = read("src/lifecycle.rs")
        self.assertNotIn("mount_reply_fd", flow)
        pre = read("src/lifecycle/specialize_pre.rs")
        self.assertIn("send_mount_request(", pre)
        for removed in (
            "send_mount_request_retaining",
            "retain_mount_reply",
            "take_mount_reply_fd",
            "release_mount_reply",
            "take_latest_reply",
            "discard_mount_reply",
        ):
            self.assertNotIn(removed, pre)
            self.assertNotIn(removed, post)
        # 发完即关；证据写进代码注释，避免后来者把这条通道"修好"。
        request = read("src/lifecycle/mount_request.rs")
        self.assertIn("libc::close(fd)", request)
        self.assertIn("unix_stream_socket", request)
        self.assertNotIn("SYS_read", request)
        # 视图根判据必须**比对设备号**：只判「这一层是 fuse」会把 vold 自己的媒体 FUSE
        # 误判成我们的会话（真机实证：回落 namespace_bind 的应用也被判 `confirmed`）。
        view_rule = section(
            read("src/module_mount_source.rs"),
            "pub fn storage_view_root_is_module_session(",
            "\n/// 判断挂载源是否指向模块自己的临时锚点目录。",
        )
        self.assertIn("view != system", view_rule)
        self.assertIn("/mnt/user/", view_rule)
        # 执行方仍按协议在 'M' 请求上写 4 字节结论（'F' fchown 通道有真实消费者）。
        self.assertIn("write_status(", read("src/lifecycle/companion.rs"))
        for path in ("src/lifecycle/companion_mount.rs", "src/daemon_mount.rs"):
            self.assertIn("send_mount_result(", read(path))

        source = read("src/module_mount_source.rs")
        self.assertIn("pub fn is_module_anchor_mount_source(", source)
        self.assertIn("REAL_STORAGE_TMP_PREFIX", source)
        self.assertIn("is_module_anchor_mount_source(&source)", source)
        # 命名空间后端的 bind 记录里，沙箱路径在 `root` 而不是 `source`（source 是块设备），
        # 且必须用文件系统类型把系统自己的媒体 FUSE 排除掉，否则会把「系统挂载存在」误当成
        # 「我们的重定向已生效」。
        self.assertIn("pub fn is_namespace_redirect_mount(", source)
        self.assertRegex(source, r"\bis_namespace_redirect_mount\(&?entry, package_name\)")
        namespace_redirect = section(
            source,
            "pub fn is_namespace_redirect_mount(",
            "\npub fn app_redirect_mounts_in(",
        )
        self.assertIn("entry.fs_type.starts_with(\"fuse\")", namespace_redirect)
        self.assertIn("unescape_field(entry.root)", namespace_redirect)
        # 按 source 匹配沙箱路径是错的（bind 的 source 永远是块设备），不得回归。
        self.assertNotIn("is_app_sandbox_mount_source", source)
        # 这个函数只负责「挂载源带固定前缀」这一条证据，不得把沙箱路径塞进来：
        # 挂载源与沙箱路径是两个独立维度，混在一起会让调用方无法分辨用的是哪一条。
        # 组合判据在 is_module_redirect_mount 里，由 test_mount_ownership_uses_sandbox_root_not_source_prefix 锁定。
        ownership = section(
            source,
            "pub fn is_module_mount_source(",
            "\n/// 判断挂载源是否指向模块自己的临时锚点目录。",
        )
        self.assertNotIn("Android/data/", ownership)
        self.assertNotIn("REAL_STORAGE_TMP_PREFIX", ownership)

        companion = read("src/lifecycle/companion_mount.rs")
        self.assertNotIn("write_mount_status_marker", companion)
        daemon_mount = read_daemon_mount_module()
        self.assertNotIn("write_mount_status_marker", daemon_mount)

        confirm = section(self.bash, "wait_app_mount_confirmed() {", "\nscenario_from_label() {")
        self.assertIn("confirm-app-mount.py", confirm)
        self.assertNotIn(".srx_mount_status_", confirm)

    def test_namespace_redirect_mount_rule_matches_real_mountinfo(self) -> None:
        """用真机抓到的 mountinfo 样本校验命名空间后端的识别规则。

        这条规则错过两次：先是只按 `source` 前缀匹配（bind 挂载的 source 是块设备，永远匹配
        不上），后是按 `source` 里含 `Android/data/<包名>` 匹配（同样永远匹配不上）。真实形态是
        沙箱路径在 `root` 字段，而系统自己的媒体 FUSE 挂载 `root` 里也有 `Android/data/<包名>`，
        必须靠文件系统类型排除。

        样本取自真机（Android 16 / KernelSU）上 `me.fakerqu.test.storageredirect` 的 mountinfo，
        规则在这里重写一遍是为了对真实数据做行为校验；Rust 侧的关键判据由
        `test_mount_readiness_is_decided_from_mountinfo` 做静态锁定。
        """
        package_name = "me.fakerqu.test.storageredirect"

        def is_namespace_redirect(line: str) -> bool:
            fields = line.split(" - ", 1)
            before = fields[0].split()
            root = before[3]
            fs_type = fields[1].split()[0]
            if fs_type.startswith("fuse"):
                return False
            return any(
                f"{prefix}{package_name}" in root
                for prefix in ("Android/data/", "Android/media/", "Android/obb/")
            )

        # 模块建立的命名空间绑定：root 是沙箱 sdcard 子树，类型保留底层 f2fs。
        ours = [
            "5419 5404 254:60 /media/0/Android/data/me.fakerqu.test.storageredirect/sdcard"
            " /storage/emulated/0 rw,noatime - f2fs /dev/block/dm-60 rw,lazytime",
            "5420 5084 254:60 /media/0/Android/data/me.fakerqu.test.storageredirect/sdcard"
            " /mnt/user/0/emulated/0 rw,nosuid,nodev,noatime - f2fs /dev/block/dm-60 rw",
        ]
        for line in ours:
            self.assertTrue(is_namespace_redirect(line), f"未识别为模块重定向: {line}")

        # 系统自己的挂载必须排除：媒体 FUSE 的 root 里同样有 Android/data/<包名>。
        system_mounts = [
            "5424 5419 0:131 /0/Android/data/me.fakerqu.test.storageredirect"
            " /storage/emulated/0/Android/data/me.fakerqu.test.storageredirect rw,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
            "5408 5407 254:60 /user_de/0/me.fakerqu.test.storageredirect"
            " /data/user_de/0/me.fakerqu.test.storageredirect rw,nosuid,nodev,noatime"
            " - f2fs /dev/block/dm-60 rw,lazytime",
            "5409 5405 254:60 /data/me.fakerqu.test.storageredirect"
            " /data/data/me.fakerqu.test.storageredirect rw,nosuid,nodev,noatime"
            " - f2fs /dev/block/dm-60 rw,lazytime",
        ]
        for line in system_mounts:
            self.assertFalse(
                is_namespace_redirect(line), f"系统挂载被误判为模块重定向: {line}"
            )

    def test_mount_ownership_uses_sandbox_root_not_source_prefix(self) -> None:
        """摘除归属判据必须能认出「bind 继承掉挂载源」的层，否则重挂只会不断叠加。

        真机上本模块每一层的 `source` 都是继承来的 MediaProvider FUSE 的 `/dev/fuse`
        （进程内 `srx_fuse_` 前缀匹配数为 0），而旧判据只认固定前缀，于是：

        - `clear_mount_target_stack_verified` 把最顶层判成外部挂载、直接放弃摘除；
        - `capture_mount_identity` 恒返回 None，账本 `mounts=0`，监督永远产不出 `Owned`。

        后果是同一个挂载点上累积 4 层、应用读到被压在最上面的沙箱层（场景 29 的
        `srt_hot_after.txt` 落进沙箱而非真实 `Download/Test`）。

        判据必须落在 `root` 的沙箱标记 `<包名>/sdcard` 上：系统自己的媒体 FUSE 挂载
        `root` 只到 `Android/data/<包名>`，不含 `sdcard`，因此不会被误伤。
        """
        source = read("src/module_mount_source.rs")
        self.assertIn("pub fn is_module_sandbox_root(", source)
        self.assertIn("pub fn is_module_redirect_mount(", source)
        sandbox_root = section(
            source, "pub fn is_module_sandbox_root(", "\n/// 去掉 `/media` 前缀后的 `root`"
        )
        # 沙箱标记必须是 `<包名>/sdcard` 而不是裸 `<包名>`——后者与系统挂载同形，会误摘。
        self.assertIn("/sdcard", sandbox_root)
        self.assertIn("{prefix}{package_name}/sdcard", sandbox_root)
        # 判据不得限制文件系统类型：同一轮挂载会同时产出 f2fs（从 /data/media 绑）与
        # fuse（从 /storage/emulated 绑）两种形态，只认一种就会漏判一半的层。
        self.assertNotIn("fs_type", sandbox_root)

        # 路径映射的层从「映射目标」bind，`root` 里没有包名，必须靠
        # 「落在 emulated 存储视图内、且不是系统自己挂的应用专属目录」兜住；
        # 否则仅映射模式的应用永远等不到挂载确认（场景 6/7）。
        self.assertIn("fn root_is_app_private_directory(", source)
        self.assertIn("fn root_is_emulated_storage_view(", source)
        private_dir = section(
            source, "fn root_is_app_private_directory(", "\n/// 判断 `root` 是否落在 emulated 存储视图内"
        )
        # 系统形态必须是「恰好止于包名」：多一段（如 `/sdcard`）就是模块的层。
        self.assertIn("!name.contains('/')", private_dir)
        # 锚点绑定的 source 被 bind 继承成 /dev/fuse、root 是 `/0`，两者都不带模块特征，
        # 只能按**挂载点**识别（锚点目录是模块私有路径，系统不会往那里挂）。
        self.assertIn("pub fn is_module_anchor_mount_target(", source)
        predicate = section(
            source, "pub fn is_module_redirect_mount(", "\npub fn app_redirect_mounts_in("
        )
        self.assertIn("is_module_anchor_mount_target(target)", predicate)
        self.assertIn("target: &str", predicate)
        # 系统形态必须先排除，否则同形的模块层会被一起否掉。
        self.assertIn("root_is_app_private_directory(root)", predicate)
        self.assertIn("root_is_emulated_storage_view(root)", predicate)
        # 顺序：排除项必须排在两条包含项之前，否则同形的模块层会被一起否掉。
        self.assertLess(
            predicate.index("root_is_app_private_directory(root)"),
            predicate.index("is_module_sandbox_root(root, package_name)"),
            "系统形态的排除必须排在包含判据之前",
        )
        # 应用侧「重定向是否生效」也必须走同一份判据。
        app_mounts = section(
            source, "pub fn app_redirect_mounts_in(", "\n}\n")
        self.assertIn("is_module_redirect_mount(", app_mounts)
        # 清理不能仅凭相同 source/root 认领系统或第三方层：必须使用精确账本或会话 dev。
        clear = section(read_daemon_mount_module(), "fn clear_mount_target_stack_verified(", "\nfn is_mount_stack_cleared(")
        self.assertIn("mount.mount_id == layer.mount_id", clear)
        self.assertIn("mount.dev == layer.dev", clear)
        self.assertIn("known_devs.contains(&live.dev)", clear)
        self.assertNotIn("is_module_redirect_mount(", clear)
        self.assertNotIn("live.mount_id >", clear)

        ledger = read("src/mount_ledger.rs")
        capture = section(
            ledger, "pub fn capture_explicit_mount_identity(", "\npub fn record_mount_identity("
        )
        # 登记必须走显式目标的 topmost 事实，不得经归属谓词：private-dir alias bind
        # 的 root 形态与系统挂载完全同形，谓词会把它漏出账本，cleanup 判 foreign
        # 永不完整、重挂循环不停（真机实测 wetype 等应用每次 reload 都触发）。
        self.assertNotIn("is_module_redirect_mount(", capture)
        # 系统视图识别需要同时校验树内根，不能只比较挂载源。
        self.assertIn("pub root: String", ledger)

        # 判据里的 `/sdcard` 标记与 `default_redirect_target` 是同一条约定的两处表达，
        # 沙箱目录名一旦改动必须同步，否则判据会静默失配、重挂重新开始叠加。
        paths_source = read_paths_module()
        default_target = section(
            paths_source,
            "pub fn default_redirect_target(",
            "\npub fn is_default_redirect_backend_path(",
        )
        self.assertIn('"{}/Android/data/{}/sdcard"', default_target)

    def test_sandbox_root_rule_separates_module_layers_from_system_mounts(self) -> None:
        """用真机抓到的 mountinfo 样本校验新的归属判据。

        样本取自真机（Android 16 / KernelSU）上 `me.fakerqu.test.storageredirect` 的 mountinfo。
        模块层与系统层的区别有两处：沙箱层 `root` 带 `<包名>/sdcard`；映射层 `root` 指向
        映射目标（不带包名，形如 `/0/Download/SrtMapOnlyMapped`）。系统层 `root` 恰好止于
        `Android/{data,media,obb}/<包名>`。
        """
        package_name = "me.fakerqu.test.storageredirect"

        def storage_tail(root: str):
            rest = root[len("/media"):] if root.startswith("/media") else root
            if not rest.startswith("/"):
                return None
            rest = rest[1:]
            user, _, tail = rest.partition("/")
            if not user or not user.isdigit():
                return None
            return tail

        def is_app_private_directory(root: str) -> bool:
            tail = storage_tail(root)
            if tail is None:
                return False
            for prefix in ("Android/data/", "Android/media/", "Android/obb/"):
                if tail.startswith(prefix):
                    name = tail[len(prefix):]
                    return bool(name) and "/" not in name
            return False

        def is_module_layer(line: str) -> bool:
            before, after = line.split(" - ", 1)
            root = before.split()[3]
            source = after.split()[1]
            if source.startswith("srx_fuse_redirect") or source.startswith("srx_fuse_host"):
                return True
            if is_app_private_directory(root):
                return False
            if f"/sdcard" in root and package_name in root:
                return True
            tail = storage_tail(root)
            return tail is not None and tail != ""

        ours = [
            # 存储根：从沙箱子树 bind，源被继承成 MediaProvider FUSE 的 /dev/fuse。
            "13661 13623 0:324 /0/Android/data/me.fakerqu.test.storageredirect/sdcard"
            " /storage/emulated/0 rw,nosuid,nodev,noexec,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
            # 同一轮里从 /data/media 绑的那一份，类型是 f2fs。
            "13638 13637 254:60 /media/0/Android/data/me.fakerqu.test.storageredirect/sdcard"
            " /storage/emulated/0 rw,noatime - f2fs /dev/block/dm-60 rw,lazytime",
            # 路径映射：源是沙箱里的 Download/Test。
            "13724 13683 0:324 /0/Android/data/me.fakerqu.test.storageredirect/sdcard/Download/Test"
            " /storage/emulated/0/Download/SrtProbe rw,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
            # 恢复自有私有目录时沙箱前缀被叠了两层，仍必须认出来才能摘净。
            "13706 13666 0:324 /0/Android/data/me.fakerqu.test.storageredirect/sdcard/Android/data"
            "/me.fakerqu.test.storageredirect"
            " /storage/emulated/0/Android/data/me.fakerqu.test.storageredirect rw,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
            # 仅映射模式：从「映射目标」bind，root 里没有包名。
            "12638 12635 0:324 /0/Download/SrtMapOnlyMapped"
            " /storage/emulated/0/Download/SrtProbe rw,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
            # 路径映射指向真实公共目录时的形态。
            "13681 13661 0:324 /0/Download/Test"
            " /storage/emulated/0/Download/SrtProbe rw,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
        ]
        for line in ours:
            self.assertTrue(is_module_layer(line), f"未识别为本模块的层: {line}")

        system_mounts = [
            # 系统 MediaProvider 在应用专属目录上的媒体 FUSE：root 恰好止于包名。
            "13643 13638 0:324 /0/Android/data/me.fakerqu.test.storageredirect"
            " /storage/emulated/0/Android/data/me.fakerqu.test.storageredirect rw,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
            "13649 13638 0:324 /0/Android/media/me.fakerqu.test.storageredirect"
            " /storage/emulated/0/Android/media/me.fakerqu.test.storageredirect rw,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
            "13655 13638 0:324 /0/Android/obb/me.fakerqu.test.storageredirect"
            " /storage/emulated/0/Android/obb/me.fakerqu.test.storageredirect rw,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
            # 存储根自身的系统 FUSE 视图。
            "13623 13479 0:324 / /storage/emulated rw,nosuid,nodev,noexec,noatime"
            " - fuse /dev/fuse rw,lazytime,user_id=0,group_id=0,allow_other",
            # 非 emulated 存储树的 bind（/data、/user_de）不能算作模块的层。
            "13627 13626 254:60 /user_de/0/me.fakerqu.test.storageredirect"
            " /data/user_de/0/me.fakerqu.test.storageredirect rw,nosuid,nodev,noatime"
            " - f2fs /dev/block/dm-60 rw,lazytime",
            "13628 13626 254:60 /data/me.fakerqu.test.storageredirect"
            " /data/data/me.fakerqu.test.storageredirect rw,nosuid,nodev,noatime"
            " - f2fs /dev/block/dm-60 rw,lazytime",
        ]
        for line in system_mounts:
            self.assertFalse(is_module_layer(line), f"系统挂载被误判为本模块的层: {line}")

    def test_no_mount_wait_on_app_main_thread(self) -> None:
        """应用主线程上不得有任何挂载等待：不等待就不可能拖过 AMS 的启动超时。

        历史上有两版等待，都被真机打回过：

        1. 220 × 50ms = 11 秒的轮询，单独就越过 AMS 约 10 秒的进程启动超时（真机上微信与
           测试应用出现 `failed to attach` + `start timeout`）；
        2. 600ms 阻塞读回执。SELinux 域迁移下那条连接永远读不到（见
           `test_mount_readiness_is_observed_not_awaited`），白等 50~60ms，还在 dmesg 里
           留下一条 `avc: denied { read } ... unix_stream_socket` 审计行。

        守卫锁定：预算常量不得复活，判定函数里不得出现任何阻塞原语。
        """
        timing = read("src/lifecycle/mount_timing.rs")
        self.assertNotIn("POST_MOUNT_ACK_WAIT_MS", timing)
        self.assertNotIn("post_mount_ack_wait_budget_ms", timing)
        wait = section(
            read("src/lifecycle/specialize_post.rs"),
            "fn conclude_mount_readiness(",
            "\nfn log_post_perf(",
        )
        for forbidden in ("poll(", "usleep", "thread::sleep", "nanosleep"):
            self.assertNotIn(forbidden, wait)

    def test_fixture_residue_is_rejected_before_each_scenario(self) -> None:
        """清理后夹具根必须为空，否则跨场景残留会在离现场很远的断言上爆掉。

        场景 20 的 file_unexpected 就是这么来的：前序场景的探针没被清掉，却在场景 20 的
        「不应存在」断言上失败。守卫锁定三件事：清理后有空目录前置断言；容忍式清理失败必须留下
        统一可检索标记而不是自由文本；自行预置夹具的场景必须显式豁免，否则断言会误报。
        """
        helper = section(self.bash, "assert_fixture_roots_empty() {", "\nclean_results() {")
        # find 的失败必须传播（`|| exit 1`），并且输出字段供残留对照；不得用 -maxdepth 收窄。
        check = read(".github/tests/check-public-fixtures.sh")
        self.assertIn("-type f -printf", check)
        self.assertIn("|| exit 1", check)
        self.assertNotIn("-maxdepth 2", check)
        self.assertIn(
            "set -- scan $VISIBLE_DOWNLOAD_FIXTURE_PATHS $BACKEND_DOWNLOAD_FIXTURE_PATHS; "
            "$PUBLIC_FIXTURE_CHECK",
            helper,
        )
        self.assertIn("fixture_scan_failed", helper)
        self.assertIn("fixture_residue label=", helper)
        runner = section(self.bash, "run_scenario() {", "\n# 与 PowerShell 共用设备端锁")
        self.assertIn('assert_fixture_roots_empty "scenario-${scenario}" || return 1', runner)
        # 场景 38 自行清理并预置探测目录（下载提供器沙盒夹具），场景 43/44 自行预置根级
        # 对照目录，与 9/20/21/22/28/31 同为豁免场景。
        self.assertRegex(runner, r"9\|20\|21\|22\|28\|31\|38\|43\|44\) ;;")
        # 容忍式清理必须留下统一前缀，便于在日志里统计与定位，不能只写一句自由文本。
        self.assertIn("cleanup_tolerated reason=probe_fuse_edom", self.bash)
        self.assertIn("cleanup_tolerated reason=own_dir_fuse", self.bash)

        ps = section(self.powershell, "function Assert-FixtureRootsEmpty", "function Clear-Targets")
        self.assertIn("fixture_residue label=", ps)
        # 与 SH 同口径：带输出字段的 find，且失败必须传播。
        self.assertIn(
            "set -- scan $($script:DownloadFixturePaths[$RealRoot]) "
            "$($script:DownloadFixturePaths[$BackendRoot]); $script:PublicFixtureCheck",
            ps,
        )
        self.assertIn("fixture_scan_failed", ps)
        ps_runner = section(self.powershell, "function Invoke-Scenario {", "\n    $scenarioOk = switch")
        self.assertIn('Assert-FixtureRootsEmpty "scenario-$Scenario"', ps_runner)
        self.assertIn("-notin @(9, 10, 20, 21, 22, 28, 31, 38)", ps_runner)

    def test_public_fixture_manifest_covers_the_numbered_runners(self) -> None:
        fixtures = set(read(".github/tests/public-fixture-directories.txt").splitlines())
        for path in fixtures:
            self.assertRegex(path, r"^(?:(?:Download|Documents|Pictures|DCIM)/)?[.]?[a-zA-Z][a-zA-Z0-9_-]+$")
        for source in (self.bash, self.powershell):
            literal_roots = set(re.findall(r"(?:Download|DCIM|Pictures|Documents)/(?:Srt[a-zA-Z0-9]+)(?=[/'\",} ])", source))
            literal_roots.discard("Download/SrtMutation")
            self.assertFalse(literal_roots - fixtures, literal_roots - fixtures)
        self.assertTrue({"Download/SrtMutation" + name for name in ("Sandbox", "Allowed", "Request", "RequestSibling", "Mapped")} <= fixtures)
        self.assertTrue({"Download/Test", "Pictures/Nnngram", ".xlDownload", ".xldownload", ".SrtRootDotVisible"} <= fixtures)
        for runner, guard, backup in ((self.bash, "initialize_public_fixture_paths", "config_backups_ready=1"),
                                      (self.powershell, "Initialize-PublicFixturePaths", "$script:ConfigBackupsReady = $true")):
            self.assertLess(runner.rindex(guard), runner.rindex(backup))

    def test_scenario_scripts_do_not_match_volatile_diagnostic_log_fields(self) -> None:
        """测试脚本只允许依赖稳定的对外日志串，不得匹配诊断字段。

        CI（`ci.yml` → `run-android-test-flow.sh` → `run-storage-redirect-scenarios.sh`）与
        本地真机跑的是**同一个** `run-storage-redirect-scenarios.sh`，`.ps1` 是同一脚本的
        PowerShell 并行实现（`scripts/verify-test-flow.ps1` 与 `run-fuse-mount-stress.ps1` 用它）。
        因此模块内部日志一旦被脚本匹配，改动它就要同时改两处脚本——而模块的归属/摘除诊断字段
        恰恰是最常调整的部分（例如 `daemon unmount skipped foreign` 加 `root=`、
        `skipped superseded` 把布尔换成 `recorded=<mount_id>`）。

        这条守卫把「脚本只认稳定串」固定下来：`app mount confirmed pid=`、
        `daemon mount ... op=Reload ok=true`、`perf companion mount pkg=... ok=true`、
        `backend_effective pkg=` 是挂载确认与后端结论的
        对外接口，改动必须同步脚本；而 `unmount skipped|cleanup incomplete|anchor polluted|
        mount identity saved|real storage anchored` 属诊断细节，**不得**被脚本匹配。
        """
        stable = [
            "app mount confirmed",
            "op=Reload ok=true",
            "perf companion mount pkg=",
            "backend_effective pkg=",
        ]
        volatile = [
            "unmount skipped",
            "cleanup incomplete",
            "anchor polluted",
            "anchor unavailable",
            "mount identity saved",
            "real storage anchored",
            "detach_attempts",
        ]
        for name, script in (("bash", self.bash), ("powershell", self.powershell)):
            for token in stable:
                matcher = read(".github/tests/confirm-app-mount.py")
                self.assertTrue(token in script or token.split(" pkg=")[0] in matcher or
                                token == "op=Reload ok=true" and all(t in matcher for t in token.split()), token)
            for token in volatile:
                self.assertNotIn(
                    token,
                    script,
                    f"{name} 脚本不得匹配诊断字段 `{token}`：改它就要动脚本，"
                    "诊断字段属实现细节，应改为匹配稳定串或断言物理状态",
                )

        matcher = read(".github/tests/confirm-app-mount.py")
        self.assertIn('confirmed(line, args.package, pid)', matcher)
        for script in (self.bash, self.powershell):
            self.assertIn("confirm-app-mount.py", script)

    def test_powershell_runner_matches_bash_mountinfo_recheck(self) -> None:
        """`.ps1` 必须与 `.sh` 一样，在挂载确认后独立复核挂载点。

        `.sh` 的 `wait_app_mount_confirmed` 确认到 PID 之后会调用
        `app_mountinfo_has_expected_paths` 再查一遍 `/proc/<pid>/mountinfo`——日志只是触发器，
        真正要证明的是「挂载点确实存在」。`.ps1` 长期缺这一层，日志命中即视为通过，
        于是「日志出现过但挂载已被摘除」在 `.ps1` 路径下测不出来。
        """
        ps = self.powershell
        self.assertIn("function Get-ExpectedMountPathsForLabel", ps)
        self.assertIn("function Assert-AppMountinfoHasExpectedPaths", ps)
        self.assertIn("function Ensure-CurrentAppMountConfirmed", ps)

        # 期望路径表必须与 .sh 同口径（同样只覆盖场景 3 与 4），否则两脚本复核范围不一致。
        bash_expected = section(
            self.bash, "expected_mount_paths_for_label() {", "\napp_mountinfo_has_expected_paths() {"
        )
        ps_expected = section(
            ps, "function Get-ExpectedMountPathsForLabel {", "\nfunction Assert-AppMountinfoHasExpectedPaths"
        )
        for name, body in (("bash", bash_expected), ("powershell", ps_expected)):
            code = "\n".join(
                line for line in body.splitlines() if not line.strip().startswith("#")
            )
            self.assertIn("SrtProbe", code, f"{name} 的期望路径表缺少场景 3 的 SrtProbe")
            self.assertIn("$RealRoot/Download" if name == "powershell" else "${REAL_ROOT}/Download", code,
                          f"{name} 的期望路径表缺少场景 4 的 Download")

        # 复核必须按**显式输出标记**判定，不能只看退出码：`$LASTEXITCODE` 是全局变量，
        # 任何中间的原生命令都会覆盖它，依赖它在后续改动里容易静默失效。
        #
        # 断言前先剔除注释行——注释里会提到 `$LASTEXITCODE` 说明为什么不用它，
        # 只断言裸串会被注释满足（这个坑在本文件里踩过第二次了）。
        recheck = section(
            ps, "function Assert-AppMountinfoHasExpectedPaths {", "\nfunction Ensure-CurrentAppMountConfirmed"
        )
        recheck_code = "\n".join(
            line for line in recheck.splitlines() if not line.strip().startswith("#")
        )
        self.assertIn("all_present", recheck_code, "复核缺少成功标记，无法按输出判定")
        self.assertIn("missing=", recheck_code, "复核缺少失败标记")
        self.assertNotIn(
            "$LASTEXITCODE",
            recheck_code,
            "复核不得依赖 $LASTEXITCODE（全局变量，会被中间的原生命令覆盖）",
        )

        # PowerShell 变量名大小写不敏感，`$Pid` 与只读内置 `$PID` 冲突（实测报
        # 「无法覆盖变量 Pid，因为它是只读变量或常量」，且在赋值处才炸）。
        ps_code = "\n".join(
            line for line in ps.splitlines() if not line.strip().startswith("#")
        )
        self.assertNotRegex(
            ps_code,
            r"\$Pid\b",
            "`.ps1` 不得使用 `$Pid` 作变量/参数名（与只读内置变量 `$PID` 冲突）",
        )

    def test_scenario4_mount_recheck_accepts_shared_host_layout(self) -> None:
        """场景 4 的挂载复核必须同时接受旧 scoped 布局与共享宿主接入布局。

        共享宿主接入（默认开启）下，整个存储视图根被 `srx_fuse_host[pid]` 接管，
        放行与映射路径都是会话内的策略层逻辑路径，mountinfo 里不会再出现
        `/Download` 挂载点；`.sh` 与 `.ps1` 的复核都必须把这种布局视为合法，
        否则宿主接入形态在真机上会被结构性误判为「挂载未建立」。
        """
        bash_recheck = section(
            self.bash,
            "app_mountinfo_has_expected_paths() {",
            "\nensure_current_app_mount_confirmed() {",
        )
        self.assertIn("form=shared-host", bash_recheck, "`.sh` 场景 4 复核缺少共享宿主布局分支")
        self.assertIn("form=bind-layout", bash_recheck, "`.sh` 场景 4 复核缺少 bind 布局分支")
        ps_recheck = section(
            self.powershell,
            "function Assert-AppMountinfoHasExpectedPaths {",
            "\nfunction Ensure-CurrentAppMountConfirmed",
        )
        self.assertIn("layout_shared_host", ps_recheck, "`.ps1` 场景 4 复核缺少共享宿主布局分支")
        self.assertIn("layout_bind", ps_recheck, "`.ps1` 场景 4 复核缺少 bind 布局分支")

    def test_fuse_mount_checks_accept_shared_host_prefix(self) -> None:
        """FUSE 接管与 scoped 启动判定必须识别共享宿主前缀 srx_fuse_host。

        共享宿主接入（B2-c）默认开启后，应用 mountinfo 出现的是 `srx_fuse_host[pid]`
        视图根挂载，不再有独立 scoped 会话的启动日志；只认 `srx_fuse_redirect` 的
        判定会把成功的宿主接入误判成「静默回退 mount namespace」或 scoped 缺失。
        """
        bash_active = section(self.bash, "check_fuse_mount_active() {", "\ncheck_scoped_fuse_daemon_started() {")
        self.assertRegex(
            bash_active,
            r"srx_fuse_\(redirect\|host\)|srx_fuse_host",
            "`.sh` 的 FUSE 接管判定缺少共享宿主前缀",
        )
        ps_active = section(self.powershell, "function Test-FuseMountActive {", "\nfunction Test-ScopedFuseDaemonStarted")
        self.assertIn("srx_fuse_host", ps_active, "`.ps1` 的 FUSE 接管判定缺少共享宿主前缀")
        ps_scoped = section(self.powershell, "function Test-ScopedFuseDaemonStarted {", "\nfunction ")
        self.assertIn("srx_fuse_host", ps_scoped, "`.ps1` 的 scoped 启动判定缺少共享宿主分支")
        bash_scoped = section(self.bash, "check_scoped_fuse_daemon_started() {", "\nrun_fuse_daemon_allow_wildcard_scenario() {")
        self.assertIn(
            "srx_fuse_host",
            bash_scoped,
            "`.sh` 的 scoped 启动判定缺少共享宿主布局分支（只读根在策略层执行时不再有独立挂载点）",
        )

    def test_scenario_scope_override_and_commit_message_parsing(self) -> None:
        """场景取景必须真能收窄范围，且不带取景时不改变全量（仍为 all）。

        解析已上移到 ``prepare`` 的 outputs，由 ``parse_scenario_scope.py`` 统一执行；
        下游 ``test-flow`` 直接引用 ``needs.prepare.outputs.scenarios``，不再在 runner
        内就地二次解析。因此这里执行真实解析器，而不是只断言字符串存在。
        """
        workflow = read(".github/workflows/ci.yml")
        # 单一来源：test-flow 引用 prepare 的 outputs，runner 内不再把提交信息/
        # 手动输入透传给取景解析片段（避免与 prepare 双源头）。
        self.assertIn(
            "SRT_SCENARIOS: ${{ needs.prepare.outputs.scenarios }}",
            workflow,
        )
        self.assertNotIn(
            "SRT_SCENARIOS_OVERRIDE:",
            workflow,
            "runner 内不应再就地解析取景，范围由 prepare 统一决定",
        )
        self.assertNotIn(
            "SRT_COMMIT_MESSAGE:",
            workflow,
            "runner 内不应再就地解析提交标记，范围由 prepare 统一决定",
        )
        self.assertIn("workflow_dispatch:", workflow, "必须提供可复用的手动触发入口")
        self.assertIn("parse_scenario_scope.py", workflow, "prepare 必须调用真实解析器")
        self.assertIn(
            "scenarios: ${{ steps.scope.outputs.scenarios }}",
            workflow,
        )
        # runner 仍需保留本地取景回退（不依赖 prepare），识别「单场景」标记。
        runner = read(".github/tests/run-android-test-flow.sh")
        self.assertIn("单场景", runner, "runner 仍需保留本地取景回退以识别「单场景」标记")
        self.assertIn(
            "srx-scenario-scope:begin", runner, "runner 取景回退片段不得被误删"
        )

        parser = ROOT / ".github" / "scripts" / "parse_scenario_scope.py"
        python_bin = "python" if shutil.which("python") else "python3"
        # (手动输入, 提交信息, 期望 scenarios；空串表示无取景=全量 all)
        cases = (
            ("", "", "all"),
            ("", "修复：热重载保留重定向根", "all"),
            ("", "修复：热重载保留重定向根 单场景 29", "29"),
            ("", "修复 单场景29", "29"),
            ("", "修复 单场景: 29", "29"),
            ("", "修复 单场景：29,34", "29,34"),
            ("", "修复 单场景 29，34", "29,34"),
            ("", "修复 单场景 29 与 34", "29"),
            # 手动输入优先于提交信息，且同样接受中文逗号。
            ("29", "修复 单场景 34", "29"),
            ("29，34", "修复：说明", "29,34"),
        )
        for override, message, expected in cases:
            proc = subprocess.run(
                [
                    python_bin,
                    str(parser),
                    "--override", override,
                    "--message", message,
                    "--format", "github",
                ],
                capture_output=True,
            )
            self.assertEqual(
                proc.returncode, 0,
                f"解析失败 override={override!r} message={message!r}: "
                + proc.stderr.decode("utf-8", "replace"),
            )
            scenarios = ""
            for line in proc.stdout.decode("utf-8", "replace").splitlines():
                if line.startswith("scenarios="):
                    scenarios = line[len("scenarios=") :]
            self.assertEqual(
                scenarios, expected,
                f"override={override!r} message={message!r} 应选择 {expected!r}，"
                f"实际 {scenarios!r}",
            )

        # 非法范围必须显式失败，不得静默回退全量（派发输入路径）。
        for bad in ("99", "0", "abc", "29,29"):
            bad_proc = subprocess.run(
                [python_bin, str(parser), "--override", bad, "--format", "github"],
                capture_output=True,
            )
            self.assertNotEqual(
                bad_proc.returncode, 0,
                f"非法范围 {bad!r} 必须报错，不得静默跑全量",
            )

        # 提交信息标记存在但写法非法：不得偷截、不得静默回退全量。
        for bad_message in (
            "单场景 abc",
            "单场景 无编号",
            "单场景 29,abc",
            "单场景 29,,34",
            "单场景 29,",
        ):
            bad_proc = subprocess.run(
                [
                    python_bin,
                    str(parser),
                    "--message", bad_message,
                    "--format", "github",
                ],
                capture_output=True,
            )
            self.assertNotEqual(
                bad_proc.returncode, 0,
                f"非法标记 {bad_message!r} 必须报错，不得静默回退全量",
            )

    def test_download_probe_server_replaces_subshell_and_drops_stdin(self) -> None:
        """取数服务必须用 exec 顶替子 shell 并断开 stdin。

        `( ... python3 -m http.server ... ) &` 的 `$!` 是子 shell 的 PID，脚本
        末尾的 `kill "$dl_server_pid"` 只杀中间层，python 变孤儿继续监听并持有
        step 的管道。GitHub Actions 在 step 的 shell 退出后仍会等这根管道关闭，
        表现为脚本早已失败、action 收尾日志也打完，job 却静默挂到步骤超时
        （run 40286639350：07:45:48 之后 11 分 44 秒零输出，直到 17 分钟看门狗）。
        """
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        line = next(
            (item for item in script.splitlines() if '"$server_script")' in item and 'exec ' in item),
            None,
        )
        self.assertIsNotNone(line, "下载取数服务的启动行已被移除，请同步本守卫")
        self.assertIn('exec "$SRT_HOST_PYTHON" "$server_script"', line)
        self.assertIn("</dev/null", line)

    def test_download_owner_waits_until_provider_query_succeeds(self) -> None:
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        powershell = read(".github/tests/run-storage-redirect-scenarios.ps1")
        shell_wait = section(script, "wait_download_provider_ready() {", "run_download_owner_attribution_scenario() {")
        ps_wait = section(powershell, "function Wait-DownloadProviderReady {", "# 两种运行器共用设备端原子目录锁")
        self.assertIn('adb_su_timeout 12 "content query --uri content://downloads/my_downloads', shell_wait)
        for line in (shell_wait + ps_wait).splitlines():
            if not line.lstrip().startswith("#"):
                self.assertNotIn("--where _id=-1", line)
        self.assertIn('"$attempt" -le 6', shell_wait)
        self.assertIn('Invoke-AdbWithTimeout', ps_wait)
        self.assertIn('content query --uri content://downloads/my_downloads', ps_wait)
        self.assertIn('$attempt -le 6', ps_wait)
        download_shell = section(script, "run_download_owner_attribution_scenario() {", "run_system_uid_attribution_scenario() {")
        download_ps = section(powershell, "function Invoke-DownloadOwnerAttributionScenario {", "function Invoke-SystemUidAttributionScenario")
        self.assertIn("wait_download_provider_ready || return 1", download_shell)
        self.assertIn("export -f wait_download_provider_ready", script)
        self.assertIn("if (-not (Wait-DownloadProviderReady)) { return $false }", download_ps)
        self.assertNotIn("pidof '${PROVIDER_PACKAGE}'", download_shell)
        self.assertNotIn("pidof '$ProviderPackage'", download_ps)

    def test_download_provider_requires_a_valid_cursor_reply(self) -> None:
        script = read(".github/tests/run-storage-redirect-scenarios.sh")
        helper = section(script, "wait_download_provider_ready() {", "run_download_owner_attribution_scenario() {")
        driver = '''sleep() { :; }
adb_su_timeout() {
    if [ "$1" != 12 ] || [[ "$2" != *"--projection _id"* ]]; then return 2; fi
    case "$MODE" in
        good) echo 'Row: 0 _id=1' ;;
        bad) echo 'Error while accessing provider:downloads' >&2 ;;
        recover) if [ -e "$MARKER" ]; then echo 'Row: 0 _id=1'; else touch "$MARKER"; return 124; fi ;;
    esac
}
'''
        with tempfile.TemporaryDirectory() as temp:
            for mode, success, attempts in [("good", True, 0), ("bad", False, 6), ("recover", True, 1)]:
                with self.subTest(mode=mode):
                    run = subprocess.run(
                        [BASH, "-c", driver + helper + "\nwait_download_provider_ready"],
                        cwd=temp, env=dict(os.environ, MODE=mode, MARKER="first-attempt"),
                        capture_output=True, text=True, timeout=10,
                    )
                    self.assertEqual(success, run.returncode == 0, run.stderr)
                    self.assertEqual(attempts, run.stderr.count("download_provider_not_ready"))

    def test_emulator_is_killed_only_on_watchdog_timeout(self) -> None:
        """正常失败路径不得提前杀模拟器。

        先杀模拟器会让 android-emulator-runner 收尾的 `adb emu kill` 拿到
        Connection refused（run 40286639350 实证），收尾不干净；只有看门狗
        超时（124）时设备侧状态才不可预期，需要主动清场。
        """
        script = read(".github/tests/run-android-test-flow.sh")
        kill_lines = [
            index
            for index, line in enumerate(script.splitlines())
            if "adb emu kill" in line
        ]
        self.assertTrue(kill_lines, "模拟器兜底 kill 被整体移除，请同步本守卫")
        lines = script.splitlines()
        for index in kill_lines:
            # 向上找最近的条件判断行，必须限定在 124 超时分支内
            window = "\n".join(lines[max(0, index - 6) : index + 1])
            self.assertIn(
                'scenario_exit" -eq 124', window,
                "adb emu kill 必须只出现在看门狗超时分支内",
            )
        # --kill-after 升级 SIGKILL 时 timeout 回 137（实测确认），仍属看门狗触发：
        # 只认 124 会让「忽略 TERM 的挂死」走正常失败路径，少做一次清场与快照。
        self.assertIn(
            '[ "$scenario_exit" -eq 124 ] || [ "$scenario_exit" -eq 137 ]', script
        )
        # 看门狗自身也必须有界，否则被 TERM 后不退的 adb 子进程会把它拖成无限等待。
        self.assertIn('timeout --kill-after=60s "${scenario_watchdog}s"', script)

    def test_owner_drift_form_detection_requires_private_bind_guard(self) -> None:
        # 属主漂移场景的读写期望取决于数据面形态，而「视图根 dev 与 init 不同」不足以下结论：
        # 热重载降级成 namespace bind 时，上一轮宿主层可能仍留在同一命名空间的
        # `/storage/emulated` 上（dev 依旧不同），但 `Android/data/<pkg>` 已被 bind 回系统
        # 视图，读写按系统侧 DAC 判定。run 42617148478（Android 14 腿）实证：期望被抬成
        # PASS，实际 EACCES，场景直接失败。因此判据必须叠加「私有树没有被单独 bind」。
        body = section(
            self.bash,
            "run_owner_drift_own_dir_scenario() {",
            "run_scenario() {",
        )
        self.assertIn("private_bind_present", body)
        self.assertIn("/proc/${drift_pid}/mountinfo", body)
        self.assertIn('[ "$private_bind_present" -eq 0 ]', body)
        ps = section(self.powershell, "function Invoke-OwnerDriftOwnDirScenario {", "function Set-ReadOnlySeed {")
        self.assertIn("$privateBind = Test-Su", ps)
        self.assertIn("-not $privateBind -and", ps)
        self.assertIn("/proc/$driftPid/mountinfo", ps)

    def test_host_view_coverage_uses_live_session_fact(self) -> None:
        # 「宿主是否盖住视图根」不能只看本轮接入是否成功：接入因预算/应答失败而回退时，
        # 既有宿主层可能仍在服务，此时再恢复 `Android/data|media|obb` 的系统视图 bind
        # 会叠出混合视图（同一次实证里应用读自己私有树得到 EACCES）。
        mount = read_daemon_mount_module()
        self.assertIn("fn host_session_serves_view_root(", mount)
        self.assertIn(
            "preattached_host.is_ok() || host_session_serves_view_root(request.uid);",
            mount,
        )

    def test_policy_ack_uses_remaining_budget(self) -> None:
        # 应答等待不能因为「剩余预算不足一整轮超时」就直接判失败：预接入的预算算法
        # 在剩余 4–6 秒时正好落进这个分支，让本该由宿主服务的视图降级成 bind。
        control = read_fuse_host_module()
        self.assertIn("deadline.saturating_duration_since(Instant::now())", control)
        self.assertIn("socket.set_read_timeout(Some(remaining))", control)


if __name__ == "__main__":
    unittest.main()
