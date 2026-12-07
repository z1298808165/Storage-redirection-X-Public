import importlib.util
import os
import json
import re
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

import yaml

from test_scenario_scope import SCOPE
from test_resolve_release_scope import RESOLVE


ROOT = Path(__file__).resolve().parents[2]


def load(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class DeviceGates(unittest.TestCase):
    def test_failed_shard_keeps_results_and_requires_all_cleanup_receipts(self):
        import runpy
        terminal = runpy.run_path(str(ROOT/".github/scripts/scenario_receipt.py"))["terminal_record"]
        identity = "emulator-5554/boot-a/request-a"
        env = dict(SRT_STAGE_ID=identity, SRT_SCENARIOS="1,2,3", ANDROID_API_LEVEL="35",
                   SRT_DEVICE_AUDIT="true")
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            (folder/"scenarios.log").write_text("PASS [scenario] id=1\nFAIL [scenario] id=2\n")
            (folder/"native-cleanup.txt").write_text(identity)
            (folder/"numbered-cleanup.txt").write_text(identity)
            result = terminal(folder, 1, env)
            self.assertEqual([(1, "PASS"), (2, "FAIL")], result["cases"])
            self.assertEqual([3], result["missing"])
            self.assertEqual(1, result["exit"])
            self.assertFalse(result["cleanup_verified"])
            (folder/"extended").mkdir()
            cleanup = folder/"extended/cleanup.txt"
            cleanup.write_text("other-boot")
            self.assertFalse(terminal(folder, 1, env)["cleanup_verified"])
            cleanup.write_text(identity)
            self.assertTrue(terminal(folder, 1, env)["cleanup_verified"])

    def test_failed_terminal_never_uses_a_passing_proof(self):
        import runpy
        read = runpy.run_path(str(ROOT/".github/scripts/check_device_receipts.py"))["read_receipts"]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            stage = "emulator/boot-a/run-a"
            status = dict(platform="35-4k", commit="abc", run="1", attempt="1", identity=stage,
                          exit=1, basic=[], cases=[[29,"FAIL"]], missing=[], duplicates=[], unexpected=[],
                          stages={"numbered":"1"}, cleanup_verified=True, cleanup={"numbered":stage}, build_digest="abc123")
            (root/"terminal.json").write_text(json.dumps(status))
            (root/"scenarios.json").write_text(json.dumps(dict(platform="35-4k")))
            with self.assertRaisesRegex(ValueError, "失败或不一致"):
                read(root, ["35-4k"], "abc", "1", "1", "abc123")

    def test_proof_without_terminal_is_rejected(self):
        import runpy
        read = runpy.run_path(str(ROOT/".github/scripts/check_device_receipts.py"))["read_receipts"]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root/"35-4k").mkdir()
            (root/"35-4k/scenarios.json").write_text(json.dumps(dict(platform="35-4k")))
            with self.assertRaisesRegex(ValueError, "35-4k"):
                read(root, ["35-4k"], "abc", "1", "1", "abc123")

    def test_collects_all_pair_errors_and_keeps_same_run_retry_policy(self):
        import runpy
        read = runpy.run_path(str(ROOT/".github/scripts/check_device_receipts.py"))["read_receipts"]
        digest = runpy.run_path(str(ROOT/".github/scripts/scenario_receipt.py"))["digest"]
        platforms = ["35-4k", "36-4k", "37.0-4k", "37.2-16k"]
        hashes = {"module.zip": "a" * 64}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for platform in platforms:
                folder = root / platform
                folder.mkdir()
                common = dict(platform=platform, commit="abc", run="11", attempt="1",
                              identity="serial/boot/request", stages={}, cleanup={})
                status = dict(common, cases=[[1, "PASS"]], basic=[], planned=[1], missing=[],
                              exit=0, duplicates=[], unexpected=[], cleanup_verified=True,
                              build_digest=digest(hashes))
                row = dict(common, scenarios=[1], artifacts=hashes, basic=False)
                (folder/"terminal.json").write_text(json.dumps(status))
                (folder/"scenarios.json").write_text(json.dumps(row))
            args = (root, platforms, "abc", "11", "2", digest(hashes))
            self.assertCountEqual([row["platform"] for row in read(*args)], platforms)
            (root/"35-4k/scenarios.json").unlink()
            (root/"36-4k/terminal.json").write_text("[")
            proof = root/"37.0-4k/scenarios.json"
            row = json.loads(proof.read_text())
            row["artifacts"]["module.zip"] = "b" * 64
            proof.write_text(json.dumps(row))
            with self.assertRaises(ValueError) as caught:
                read(*args)
            message = str(caught.exception)
            for platform in platforms[:3]:
                self.assertIn(platform, message)
            self.assertNotIn("37.2-16k", message)

    def test_extended_requires_interrupted_attach_and_cleanup(self):
        steps = json.loads((ROOT/".github/tests/extended-steps.json").read_text())
        self.assertIn("interrupted-attach", steps)
        self.assertEqual(1, steps.count("cleanup"))
        self.assertEqual(len(set(steps)), len(steps))

    def test_extended_gate_requires_the_executed_interrupted_attach(self):
        import ast
        import runpy
        verify = runpy.run_path(str(ROOT/".github/scripts/check_device_receipts.py"))["check_execution"]
        contract = load("run-android-contracts")
        catalog = json.loads(contract.CATALOG.read_text())
        tree = ast.parse((ROOT/".github/tests/run-disposable-audit.py").read_text(encoding="utf8"))
        required = {n.args[0].value for n in ast.walk(tree) if isinstance(n, ast.Call)
                    and isinstance(n.func, ast.Name) and n.func.id == "step" and isinstance(n.args[0], ast.Constant)}
        self.assertIn("interrupted-attach", required)
        methods = {}
        for profile, name in (("inventory","INVENTORY"),("editor","EDITOR"),("rejection","REJECTION"),
                              ("wal-native","WAL"),("wal-redirect","WAL")):
            methods[f"extended/methods-{profile}.json"] = [getattr(contract, name)]
        for profile, prefix in (("picker",contract.PICKER),("mapped-preview",contract.PREVIEW)):
            methods[f"extended/methods-{profile}.json"] = sorted(prefix + m for m in catalog[prefix[:-1]])
        for enabled in (0,1):
            for profile, method in (("item-grant",contract.GRANT),("selected-photos",contract.PHOTOS)):
                phase = f"{profile}-{enabled}"
                required.add(phase)
                methods[f"extended/{phase}/methods-{profile}.json"] = [method]
            for state in ("deny","one","selected","removed"):
                for index in (0,1):
                    phase = f"permission-{enabled}-{state}-{index}"
                    required.add(phase)
                    if state != "one": methods[f"extended/{phase}/methods-permissions.json"] = [contract.PERMISSIONS]
        identity = "mock/00000000-0000-0000-0000-000000000001/00000000-0000-0000-0000-000000000002"
        row = dict(platform="35-4k",identity=identity,artifacts={},methods=methods,
                   cleanup={s:identity for s in ("native","numbered","extended")},
                   stages=dict(native="0",numbered="0",extended="0",standard="not_scheduled",page_size_gate="not_scheduled"),
                   zn="passthrough uncached_identity mapping shared_namespace unknown_package disconnected empty_mapping read_only isolation disabled_profile reload monitor_only monitor_shared_namespace monitor_record runtime_disabled".split())
        digest = runpy.run_path(str(ROOT/".github/scripts/scenario_receipt.py"))["digest"]({})
        steps = [{"step":name,"passed":True} for name in sorted(required-{"interrupted-attach"})]
        item = {"step":"interrupted-attach","passed":True}
        verify(row | {"extended":steps+[item]},False,False,False,True,digest)
        for extra in ([], [item,item], [item | {"passed":False}]):
            with self.assertRaises(ValueError):
                verify(row | {"extended":steps+extra},False,False,False,True,digest)

    def test_owner_peer_removed_only_if_installed_by_this_audit(self):
        audit = load("run-disposable-audit")
        peer = "me.fakerqu.mediafileapi.test"
        for initial, replaced in ((False, False), (True, False), (False, True)):
            with self.subTest(initial=initial, replaced=replaced), tempfile.TemporaryDirectory() as tmp:
                folder = Path(tmp)
                apk = folder/"peer.apk"
                apk.write_bytes(b"peer")
                output = folder/"audit"
                device = Mock(output=output)
                users = ["UserInfo{0:Owner:0}"]
                present = initial
                def adb(*args, **kwargs):
                    nonlocal present
                    command = args[-1]
                    if command.startswith("pm create-user "):
                        users.append("UserInfo{10:" + command.split()[-1] + ":0}")
                        return "Success: created user id 10"
                    if command == "pm remove-user 10":
                        users.pop()
                        return "Success"
                    if command == "pm list users": return "\n".join(users)
                    if command == "getprop ro.kernel.qemu": return "1"
                    if "boot_id" in command: return "boot"
                    if command == "pm list packages --user 0 " + peer:
                        return "package:" + peer if present else ""
                    if args[0] == "install":
                        present = True
                        return "Success"
                    if command == "pm path --user 0 " + peer:
                        return "package:/data/app/peer/base.apk"
                    if command == "pm uninstall --user 0 " + peer:
                        present = False
                        return "Success"
                    return ""
                device.adb.side_effect = adb
                digest = "0"*64 if replaced else audit.hashlib.sha256(b"peer").hexdigest()
                device.su.side_effect = lambda cmd, **kwargs: digest + "  /data/app/peer/base.apk" if cmd.startswith("sha256sum ") else "owner"
                device.config_snapshot.return_value = {"exists":False}
                argv = ["audit", "--disposable", "--step", "wal-native", "--serial", "mock",
                        "--fixture", "unused", "--output", str(output)]
                with patch.object(audit.recovery, "Device", return_value=device), patch.object(Path, "glob", return_value=iter([apk])), patch.object(audit.subprocess, "run"), patch.object(sys, "argv", argv), patch.dict(os.environ, SRT_STAGE_ID="stage"):
                    if replaced:
                        with self.assertRaises(SystemExit): audit.main()
                    else:
                        audit.main()
                self.assertEqual(initial or replaced, present)
                self.assertEqual(not replaced, (output/"cleanup.txt").exists())

    def test_media_cleanup_failure_blocks_reuse(self):
        audit = load("run-disposable-audit")
        device = Mock()
        users = ["UserInfo{0:Owner:0}"]
        def adb(*args, **kwargs):
            command = args[-1]
            if command.startswith("pm create-user "):
                users.append("UserInfo{10:" + command.split()[-1] + ":0}")
                return "Success: created user id 10"
            if command == "pm remove-user 10":
                users.pop()
                return "Success"
            if command == "pm list users": return "\n".join(users)
            if command == "getprop ro.kernel.qemu": return "1"
            if "boot_id" in command: return "test-boot"
            return "package:me.fakerqu.mediafileapi.test"
        device.adb.side_effect = adb
        device.su.return_value = ""
        device.app_case.side_effect = [
            "PASS [mediastore_create_image] created uri=content://media/external/images/media/1\n"
            "__SRT_RESULT_END__=1\n__SRT_RESULT_TOKEN__=" + "a"*32 + "\n", RuntimeError("delete failed")]
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)/"run"
            argv = ["audit", "--output", str(folder), "--serial", "mock", "--fixture", "unused",
                    "--disposable", "--step", "permissions", "--step", "editor"]
            with patch.object(audit.recovery, "Device", return_value=device), patch.object(sys, "argv", argv), patch.dict(os.environ, SRT_STAGE_ID="test-id"):
                with self.assertRaises(SystemExit) as result: audit.main()
            self.assertEqual(1, result.exception.code)
            steps = {row["step"]:row for row in json.loads((folder/"results.json").read_text(encoding="utf8"))}
            self.assertIn("delete failed", steps["permissions"]["error"])
            self.assertEqual("cleanup", steps["editor"]["blocked"])
            self.assertTrue(steps["cleanup"]["passed"])
            self.assertFalse((folder/"cleanup.txt").exists())

    def test_root_command_uses_available_shell(self):
        gate = load("device-preflight")
        for outputs, expected in ((["0"], "id -u"), (["2000", "0"], "su 0 sh -c 'id -u'"),
                                  (["2000", subprocess.CalledProcessError(1,"su"), "0"], "su -c 'id -u'")):
            self.assertEqual(expected, gate.root_command("id -u", Mock(side_effect=outputs)))

    def test_instrumentation_collects_all_method_failures(self):
        contracts = load("run-android-contracts")
        report = "".join("INSTRUMENTATION_STATUS: class=Suite\nINSTRUMENTATION_STATUS: test=" + name +
                         "\nINSTRUMENTATION_STATUS_CODE: -2\n" for name in ("first", "last"))
        with self.assertRaises(ValueError) as caught:
            contracts.verdict(report + "INSTRUMENTATION_CODE: -1", ["Suite#first", "Suite#last"])
        for name in ("first", "last"): self.assertIn(name, str(caught.exception))

    def test_appops_keep_package_and_uid_modes_distinct(self):
        helper = load("scenario-permission-state")
        raw = "Uid mode: MANAGE_MEDIA: ignore\nMANAGE_MEDIA: allow; time=+3m\n"
        actual, _ = helper.operation_modes(lambda cmd:raw, helper.APP, 0, ["MANAGE_MEDIA"])
        self.assertEqual(actual, {"Uid mode:/MANAGE_MEDIA":"ignore", "/MANAGE_MEDIA":"allow"})
        for bad in (raw + "MANAGE_MEDIA: ignore\n", "", "Unknown operation"):
            with self.assertRaises(ValueError):
                helper.operation_modes(lambda cmd:bad, helper.APP, 0, ["MANAGE_MEDIA"])

    def test_permission_snapshot_filters_user_and_preserves_both_op_levels(self):
        helper = load("scenario-permission-state")
        package = "User 0: installed=true\n android.permission.POST_NOTIFICATIONS: granted=true\nUser 10: installed=true\n android.permission.READ_MEDIA_IMAGES: granted=true\n"
        modes = "Uid mode: MANAGE_MEDIA: ignore\nMANAGE_MEDIA: allow; time=+3s\nCAMERA: allow\n"
        state = helper.capture(lambda cmd: package if cmd.startswith("dumpsys") else modes.split("CAMERA")[0] if cmd.endswith(" MANAGE_MEDIA") else modes)
        self.assertEqual(["POST_NOTIFICATIONS"], state["granted"])
        self.assertEqual({"Uid mode:/MANAGE_MEDIA":"ignore", "/MANAGE_MEDIA":"allow"}, state["modes"])
        self.assertEqual(modes, state["raw_ops"])
        with self.assertRaises(ValueError): helper.capture(lambda cmd: "")

    @unittest.skipUnless(os.name == "posix", "需要 Bash")
    def test_failed_independent_stage_does_not_stop_standard_or_publish(self):
        source = (ROOT/".github/tests/run-android-test-flow.sh").read_text()
        stages = source[source.index("extended_exit=not_scheduled"):]
        for native, numbered, extended in ((1,0,0), (0,1,0), (0,0,1), (0,0,0)):
            with tempfile.TemporaryDirectory() as tmp, self.subTest(native=native, numbered=numbered, extended=extended):
                root = Path(tmp)
                (root/"scenarios.log").write_text("FAIL [scenario] id=2" if numbered else "")
                stub = '''set -eu
adb_bounded() { if [[ "$*" = *getprop* ]]; then echo 1; elif [[ "$*" = *boot_id* ]]; then echo "$boot_id"; fi; }
python3() { echo "$1" >> "$SRT_ARTIFACT_DIR/calls"; if [[ "$1" = *run-disposable-audit.py ]]; then mkdir "$SRT_ARTIFACT_DIR/extended"; echo "$SRT_STAGE_ID" > "$SRT_ARTIFACT_DIR/extended/cleanup.txt"; return "$EXT"; fi; }
'''
                (root/"numbered-cleanup.txt").write_text("test/boot/token")
                env = os.environ | dict(SRT_STAGE_ID="test/boot/token", boot_id="boot", SRT_ARTIFACT_DIR=tmp, native_exit=str(native), scenario_exit=str(numbered), EXT=str(extended), SRT_DEVICE_AUDIT="true", ANDROID_SERIAL="test", VERSION="test", MODULE_ABI="test", GITHUB_SHA="test", ANDROID_API_LEVEL="35")
                rc = subprocess.run(["bash", "-c", stub + stages], env=env, capture_output=True).returncode
                calls = (root/"calls").read_text()
                self.assertIn("run-android-contracts.py", calls)
                self.assertEqual(not any((native, numbered, extended)), rc == 0)
                self.assertEqual(rc == 0, "scenario_receipt.py" in calls)

    def test_device_contract_catalog_matches_source_and_rejects_partial_results(self):
        contracts = load("run-android-contracts")
        catalog = json.loads(contracts.CATALOG.read_text())
        found = {}
        for project in ("app", "tests/storage-redirect-test/app", "tests/storage-redirect-test/media-file-api"):
            for file in (ROOT/project/"src/androidTest").rglob("*Test.kt"):
                if file.stem == "ExampleInstrumentedTest":
                    continue
                text = file.read_text(encoding="utf8")
                package = re.search(r"^package (\S+)", text, re.M)[1]
                found[package + "." + file.stem] = re.findall(r"@Test\s+fun (\w+)\(", text)
        self.assertEqual(found, catalog)
        name = "example.Suite#reads"
        status = "INSTRUMENTATION_STATUS: class=example.Suite\nINSTRUMENTATION_STATUS: test=reads\nINSTRUMENTATION_STATUS_CODE: 0\n"
        end = "INSTRUMENTATION_CODE: -1"
        contracts.verdict(status + end, [name])
        for invalid in (end, status, status + status + end, status.replace("CODE: 0", "CODE: -3") + end,
                        status.replace("test=reads", "test=other") + end):
            with self.assertRaises(ValueError):
                contracts.verdict(invalid, [name])

    def test_receipt_requires_exact_order_and_all_terminal_results(self):
        import runpy
        verify = runpy.run_path(str(ROOT/".github/scripts/scenario_receipt.py"))["verify"]
        sample = "PASS [basic]\nPASS [scenario] id=1\nPASS [scenario] id=2\n"
        self.assertEqual([1, 2], verify(sample, [1, 2], True))
        for invalid in (sample.replace("PASS [basic]\n", ""), sample + "PASS [scenario] id=1\n",
                        sample.replace("id=2", "id=1"), sample.replace("PASS [scenario] id=2", "FAIL [scenario] id=2")):
            with self.assertRaises(ValueError):
                verify(invalid, [1, 2], True)

    def test_aggregator_rejects_stale_missing_duplicate_and_mixed_builds(self):
        import runpy
        check = runpy.run_path(str(ROOT/".github/scripts/check_device_receipts.py"))["check"]
        hashes = {path:"a"*64 for path in (
            "build/test-flow/assets/module.zip", "app/build/outputs/apk/debug/manager.apk", "app/build/outputs/apk/androidTest/debug/test.apk",
            "tests/storage-redirect-test/app/build/outputs/apk/debug/client.apk", "tests/storage-redirect-test/app/build/outputs/apk/androidTest/debug/test.apk",
            "tests/storage-redirect-test/media-file-api/build/outputs/apk/androidTest/debug/test.apk",
            *("build/test-flow/native/"+name for name in ("srx_core-tests", "srx_daemon-tests", "zn-runtime-fixture", "storage-view-fixture")))}
        first = dict(platform="35-4k", page_bytes=4096, managers={}, scenarios=[1], basic=False, commit="abc", run="92", attempt="2", artifacts=hashes)
        second = first | {"platform":"36-4k"}
        args = (["35-4k", "36-4k"], [1], False, "abc", "92", "2")
        check([first, second], *args)
        debug = dict(package="org.srx.manager.debug", sha256="a"*64, page_size=16384, page_size_compat=0)
        release = debug | dict(package="org.srx.manager", sha256="c"*64)
        large = first | dict(platform="37.2-16k", scenarios=[1,2], page_bytes=16384, managers=dict(manager=debug, release=release))
        dedicated = (["35-4k", "37.2-16k"], *args[1:], "c"*64)
        check([first, large], *dedicated)
        for invalid in (None, large | dict(page_bytes=4096), large | dict(scenarios=[1]), large | dict(managers={}),
                        large | dict(managers=dict(manager=debug)), large | dict(managers=dict(manager=debug, release=release | dict(sha256="d"*64)))):
            with self.assertRaises(ValueError):
                check([first, invalid] if invalid else [first], *dedicated)
        check([first, second | {"attempt":"1"}], *args)
        for rows in ([first], [first, first], [first, second | {"attempt":"3"}], [first, second | {"run":"91"}],
                     [first, second | {"scenarios":[1, 2]}], [first, second | {"artifacts":hashes | {"build/test-flow/assets/module.zip":"b"*64}}],
                     [first | {"artifacts":{"module.zip":"b"*64}}, second | {"artifacts":{"module.zip":"b"*64}}]):
            with self.assertRaises(ValueError):
                check(rows, *args)

    def test_receipt_cli_accepts_release_page_size_receipt(self):
        hashes = {path:"a"*64 for path in (
            "build/test-flow/assets/module.zip", "app/build/outputs/apk/debug/manager.apk", "app/build/outputs/apk/androidTest/debug/test.apk",
            "tests/storage-redirect-test/app/build/outputs/apk/debug/client.apk", "tests/storage-redirect-test/app/build/outputs/apk/androidTest/debug/test.apk",
            "tests/storage-redirect-test/media-file-api/build/outputs/apk/androidTest/debug/test.apk",
            *("build/test-flow/native/"+name for name in ("srx_core-tests", "srx_daemon-tests", "zn-runtime-fixture", "storage-view-fixture")))}
        manager = dict(package="org.srx.manager.debug", sha256=hashes["app/build/outputs/apk/debug/manager.apk"], page_size=16384, page_size_compat=0)
        release = manager | dict(package="org.srx.manager", sha256="c"*64)
        receipts = [
            dict(platform="35-4k", page_bytes=4096, managers={}, scenarios=[1], basic=False, commit="abc", run="92", attempt="2", artifacts=hashes),
            dict(platform="37.2-16k", page_bytes=16384, managers=dict(manager=manager, release=release), scenarios=[1,2], basic=False, commit="abc", run="92", attempt="2", artifacts=hashes),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            import runpy
            terminal = runpy.run_path(str(ROOT/".github/scripts/scenario_receipt.py"))["terminal_record"]
            build_digest = runpy.run_path(str(ROOT/".github/scripts/scenario_receipt.py"))["digest"](hashes)
            env = os.environ | dict(SRT_BUILD_DIGEST=build_digest, SRT_SCENARIOS="1", SRT_DEVICE_SMOKE="true",
                                   SRT_EXPECT_RELEASE="true", SRT_RELEASE_SHA256="c"*64,
                                   GITHUB_SHA="abc", GITHUB_RUN_ID="92", GITHUB_RUN_ATTEMPT="2")
            for index, receipt in enumerate(receipts):
                identity = "test/00000000-0000-0000-0000-000000000001/00000000-0000-0000-0000-000000000002"
                methods = load("run-android-contracts").standard_cases() if index == 0 else [
                    "org.srx.hook.SafDocumentRowsTest#providerPublishesMatchingRows",
                    "org.srx.manager.data.ArchivePublicationTest#cancelledExportPreservesOriginal"]
                receipt.update(identity=identity, cleanup=dict(native=identity, numbered=identity),
                               stages=dict(native="0", numbered="0", extended="not_scheduled", standard="0", page_size_gate="0" if index else "not_scheduled"),
                               methods={"methods-standard.json":sorted(methods)}, extended=[],
                               zn="passthrough uncached_identity mapping shared_namespace unknown_package disconnected empty_mapping read_only isolation disabled_profile reload monitor_only monitor_shared_namespace monitor_record runtime_disabled".split())
                directory = root / str(index)
                directory.mkdir()
                (directory / "scenarios.json").write_text(json.dumps(receipt))
                page_size = "16k" if index else "4k"
                stages = dict(native="0", numbered="0", extended="not_scheduled", standard="0",
                              page_size_gate="0" if index else "not_scheduled")
                (directory/"device-stages.txt").write_text("".join(f"{k}={v}\n" for k, v in stages.items()))
                scenario_log = "PASS [scenario] id=1\n"
                if index:
                    scenario_log += "PASS [scenario] id=2\n"
                (directory/"scenarios.log").write_text(scenario_log)
                (directory/"native-cleanup.txt").write_text(identity)
                (directory/"numbered-cleanup.txt").write_text(identity)
                terminal_env = env | {"SRT_STAGE_ID":identity, "ANDROID_API_LEVEL":"37.2" if index else "35",
                                      "AVD_PAGE_SIZE":page_size}
                (directory/"terminal.json").write_text(json.dumps(terminal(directory, 0, terminal_env)))
            result = subprocess.run(["python3", str(ROOT/".github/scripts/check_device_receipts.py"), tmp], env=env, capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            final = receipts[-1]
            for change in ({"zn":final["zn"][1:]}, {"cleanup":{}}, {"methods":{}}, {"identity":"old"},
                           {"stages":final["stages"] | {"standard":"not_scheduled"}}):
                (directory/"scenarios.json").write_text(json.dumps(final | change))
                with self.subTest(change=list(change)):
                    result = subprocess.run(["python3", str(ROOT/".github/scripts/check_device_receipts.py"), tmp], env=env, capture_output=True)
                    self.assertNotEqual(0, result.returncode)

    def test_all_probe_markers_prevent_publication_even_with_all_override(self):
        for marker in ("延迟全量探针", "全量组合比较探针", "Fuse 探针跨重启 marker", "Fuse 探针单场景触发", "全量组合探针", "核心组探针", "扩展组探针"):
            with self.subTest(marker=marker):
                plan = SCOPE.resolve_scope(marker, "all")
                self.assertTrue(plan["probe"])
                self.assertFalse(plan["publish_ci"])
        self.assertFalse(SCOPE.resolve_scope("仅验证CI", "")["publish_ci"])
        self.assertTrue(SCOPE.resolve_scope("", "all")["publish_ci"])

    def test_runtime_inputs_require_flow_without_publication(self):
        for path in (".github/workflows/ci.yml", ".github/scripts/run_avdlite.sh", ".github/actions/setup-android-emulator/action.yml", "scripts/verify-test-flow.ps1"):
            self.assertEqual("none", RESOLVE.resolve_scope([path]))
            self.assertEqual("true", RESOLVE.validation_outputs([path], "none")["validate_flow"])
        self.assertEqual("true", RESOLVE.validation_outputs(["docs/config-fixtures/global-defaults.json"], "none")["validate_app"])

    @unittest.skipUnless(os.name == "posix", "需要 POSIX shell")
    def test_required_gate_rejects_missing_or_inconsistent_results(self):
        job = yaml.safe_load((ROOT/".github/workflows/ci.yml").read_text())["jobs"]["test-flow-required"]
        self.assertIn("app", job["needs"])
        for prep, validate_app, app, need, build, device, ok in [
            ("success", "true", "success", "true", "success", "success", True),
            ("success", "true", "failure", "true", "success", "success", False),
            ("success", "false", "skipped", "false", "skipped", "skipped", True),
            ("failure", "false", "skipped", "", "skipped", "skipped", False),
            ("cancelled", "false", "skipped", "false", "skipped", "skipped", False),
            ("success", "false", "skipped", "unknown", "success", "success", False),
            ("success", "false", "skipped", "true", "skipped", "success", False),
            ("success", "false", "skipped", "true", "success", "cancelled", False),
            ("success", "false", "skipped", "false", "failure", "skipped", False),
        ]:
            code = job["steps"][0]["run"]
            for key, value in {"prepare.result":prep, "quality.result":"success", "prepare.outputs.validate_app":validate_app,
                               "app.result":app, "prepare.outputs.validate_flow":need,
                               "test-flow-build.result":build, "test-flow.result":device}.items():
                code = code.replace("${{ needs." + key + " }}", value)
            self.assertNotIn("${{", code)
            with self.subTest(prep=prep, validate_app=validate_app, app=app, need=need, build=build, device=device):
                self.assertEqual(ok, subprocess.run(["sh", "-eu", "-c", code], capture_output=True).returncode == 0)

    @unittest.skipUnless(os.name == "posix", "需要 POSIX shell")
    def test_recovery_snapshot_roundtrip(self):
        module = load("run-storage-view-recovery")
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)/"config.json"
            device = module.Device("test", Path(directory))
            def run(cmd):
                return subprocess.check_output(["sh", "-eu", "-c", cmd], text=True)
            device.su = run
            for data in (None, b"", b"__absent__", b"\xff\r\nbytes\x00\n"):
                if data is not None:
                    path.write_bytes(data)
                    path.chmod(0o640)
                saved = device.config_snapshot(str(path))
                path.write_bytes(b"temporary")
                device.restore_config(str(path), saved)
                self.assertEqual(data, path.read_bytes() if path.exists() else None)

    def test_boot_requires_new_identity_and_complete_state(self):
        preflight = load("device-preflight")
        old = "11111111-1111-1111-1111-111111111111"
        new = "22222222-2222-2222-2222-222222222222"
        with patch.object(preflight, "adb", side_effect=["1\n"+old, "0\n"+new, "1\n"+new]), patch.object(preflight.time, "sleep"):
            self.assertEqual(new, preflight.boot(old, 10))

    def test_disposable_config_context_restores_after_errors(self):
        from unittest.mock import Mock
        runner = load("run-disposable-audit")
        with tempfile.TemporaryDirectory() as directory:
            device = Mock(output=Path(directory))
            device.config_snapshot.return_value = {"exists":False}
            with self.assertRaisesRegex(ValueError, "fixture"):
                with runner.configured(device, {}, global_overrides={}):
                    raise ValueError("fixture")
            self.assertEqual(2, device.restore_config.call_count)
            self.assertIn("rmdir", device.su.call_args.args[0])
            device.reset_mock()
            device.restore_config.side_effect = IOError("restore")
            with self.assertRaisesRegex(RuntimeError, "restore"):
                with runner.configured(device, {}):
                    pass
            self.assertFalse(any("rmdir" in call.args[0] for call in device.su.call_args_list))

    @unittest.skipUnless(os.name == "posix", "requires a POSIX filesystem")
    def test_upgrade_fault_driver_retains_active_and_backup_bytes(self):
        import zipfile
        runner = load("run-module-upgrade-test")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            module = root/"active"
            (module/"config/apps").mkdir(parents=True)
            paths = [str(module/"config/apps/test.json"), str(module/"config/absent.json")]
            Path(paths[0]).write_bytes(b"keep\r\n\x00")
            fault = root/"fault"
            fault.mkdir()
            device = load("run-storage-view-recovery").Device("host", root)
            def shell(command):
                result = subprocess.run(["sh", "-c", command], capture_output=True, text=True)
                if result.returncode: raise RuntimeError(result.stdout + result.stderr)
                return result.stdout
            device.su = shell
            archive = root/"module.zip"
            with zipfile.ZipFile(archive, "w") as package:
                package.write(ROOT/"assets/zygisk_module/customize.sh", "customize.sh")
            expected = {path:device.config_snapshot(path) for path in paths}
            runner.check_copy_failures(device, archive, str(module), str(fault), paths, expected)
            self.assertEqual(["backup-failure.txt", "restore-failure.txt"], sorted(file.name for file in root.glob("*-failure.txt")))

    def test_upgrade_rejects_wrong_package_or_digest(self):
        import hashlib
        import zipfile
        runner = load("run-module-upgrade-test")
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory)/"fixture.zip"
            for name, valid in (("foreign", False), ("storage.redirect.x", True)):
                with zipfile.ZipFile(archive, "w") as package:
                    for file in ("zygisk/x86_64.so", "bin/srx_daemon"):
                        package.writestr(file, b"fixture")
                    package.writestr("module.prop", "id=" + name)
                digest = hashlib.sha256(archive.read_bytes()).hexdigest()
                with self.assertRaises(ValueError):
                    runner.check_archive(archive, "0"*64)
                if valid:
                    runner.check_archive(archive, digest)
                else:
                    with self.assertRaises(ValueError):
                        runner.check_archive(archive, digest)

    def test_installer_fault_zips_change_only_the_named_copy(self):
        import hashlib
        import zipfile
        runner = load("run-module-upgrade-test")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            candidate = root/"candidate.zip"
            with zipfile.ZipFile(candidate, "x") as archive:
                archive.write(ROOT/"assets/zygisk_module/customize.sh", "customize.sh")
                archive.writestr("dummy-data", bytes(range(256)))
            original = candidate.read_bytes()
            for phase, source in (("backup", "$ACTIVE_MODULE_DIR/config/."), ("restore", "$BACKUP_CONFIG_DIR/.")):
                fault = root/(phase+".zip")
                digest = runner.installer_fault_zip(candidate, fault, phase, "EXPECTED_FAILURE")
                self.assertEqual(hashlib.sha256(fault.read_bytes()).hexdigest(), digest)
                with zipfile.ZipFile(candidate) as clean, zipfile.ZipFile(fault) as modified:
                    self.assertEqual(clean.namelist(), modified.namelist())
                    self.assertEqual(clean.read("dummy-data"), modified.read("dummy-data"))
                    changed = [line for line in modified.read("customize.sh").splitlines(True) if b"EXPECTED_FAILURE" in line]
                    self.assertEqual(len(changed), 1)
                    self.assertIn(source.encode(), changed[0])
                    self.assertEqual(clean.read("customize.sh"), modified.read("customize.sh").replace(changed[0], b""))
            self.assertEqual(original, candidate.read_bytes())

    def test_interrupt_rejects_ordinary_failure_or_partial_cleanup(self):
        verify = load("run-disposable-audit").check_trial
        cleanup = "== cleanup test artifacts ==\n"
        passed = "PASS [scenario] id=1\n" + cleanup
        for phase, code, log in (("first",0,passed),("prepare",130,cleanup),("execute",130,cleanup),("cleanup",1,passed),("second",0,passed)):
            verify(phase, code, log)
            for bad_code, bad_log in ((77,log),(code,log + "FAIL [cleanup] step=restore"),(code,log + cleanup),(code,"")):
                with self.assertRaises(ValueError): verify(phase, bad_code, bad_log)

    def test_wrong_installed_digest_is_not_a_build_pass(self):
        import zipfile
        preflight = load("device-preflight")
        with tempfile.TemporaryDirectory() as directory, patch.object(preflight, "root", return_value=("0"*64+"  zygisk/x86_64.so\n"+"1"*64+"  bin/srx_daemon")):
            archive = Path(directory)/"module.zip"
            with zipfile.ZipFile(archive, "w") as package:
                for name in ("zygisk/x86_64.so", "bin/srx_daemon"):
                    package.writestr(name, b"candidate")
            with self.assertRaises(ValueError):
                preflight.runtime("x86_64", archive)

    @unittest.skipUnless(os.name == "posix", "需要 POSIX shell")
    def test_preflight_checks_the_actual_boot_and_process(self):
        preflight = load("device-preflight")
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            for name in ("config/apps", "logs", "zygisk", "bin", "proc/sys/kernel/random", "proc/42"):
                (base/name).mkdir(parents=True)
            for name in ("module.prop", "post-fs-data.sh", "service.sh", "sepolicy.rule", "LICENSE", "COPYING", "zygisk/x86_64.so", "bin/srx_daemon"):
                (base/name).write_bytes(b"test")
            (base/"proc/sys/kernel/random/boot_id").write_text("current\n")
            (base/"logs/.srx_daemon.pid").write_text("42\n")
            (base/"proc/42/comm").write_text("srx_daemon\n")
            (base/".boot_ok").write_text("current\n")
            (base/"proc/42/exe").symlink_to(base/"bin/srx_daemon")
            def simulate(script, timeout):
                script = script.replace("/data/adb/modules/storage.redirect.x", str(base)).replace("/proc/", str(base/"proc") + "/")
                return subprocess.check_output(["sh", "-c", script], text=True, stderr=subprocess.PIPE).strip()
            with patch.object(preflight, "root", side_effect=simulate):
                preflight.runtime("x86_64", None)
                (base/".boot_ok").write_text("stale\n")
                with self.assertRaises(subprocess.CalledProcessError):
                    preflight.runtime("x86_64", None)
                (base/".boot_ok").write_text("current\n")
                (base/"proc/42/comm").write_text("srx_watchdog\n")
                with self.assertRaises(subprocess.CalledProcessError):
                    preflight.runtime("x86_64", None)
                (base/"proc/42/comm").write_text("srx_daemon\n")
                (base/"proc/42/exe").unlink()
                with self.assertRaises(subprocess.CalledProcessError):
                    preflight.runtime("x86_64", None)

    def test_adb_device_ownership_must_be_explicit(self):
        preflight = load("device-preflight")
        for env, qemu, allowed in (({}, "1", False), ({"SRT_DISPOSABLE_DEVICE":"1"}, "0", False),
                                   ({"SRT_DISPOSABLE_DEVICE":"1"}, "1", True), ({"SRT_DEDICATED_DEVICE":"1"}, "0", True)):
            with patch.dict(os.environ, env, clear=True), patch.object(preflight, "adb", return_value=qemu):
                if allowed:
                    preflight.require_test_device()
                else:
                    with self.assertRaises(ValueError):
                        preflight.require_test_device()
