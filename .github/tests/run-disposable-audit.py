"""在专属模拟器上串行验证次用户、映射预览和挂载恢复；各阶段独立记录结果。"""
import argparse
import base64
import hashlib
from contextlib import contextmanager
import importlib.util
import json
import os
from pathlib import Path
import re
import runpy
import shlex
import signal
import subprocess
import sys
import time
import uuid


HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("storage_view_recovery", HERE / "run-storage-view-recovery.py")
recovery = importlib.util.module_from_spec(spec)
spec.loader.exec_module(recovery)
permission_tools = runpy.run_path(str(HERE / "scenario-permission-state.py"))


class CleanupFailure(RuntimeError):
    pass


def clean_owned(items, remove):
    errors = []
    for item in items:
        try:
            remove(item)
        except Exception as error:
            errors.append(f"{item}: {error}")
    if errors:
        raise CleanupFailure("; ".join(errors))


@contextmanager
def configured(device, config, package=recovery.APP, global_overrides=None, template=None):
    token = uuid.uuid4().hex
    if package not in (recovery.APP, "me.fakerqu.mediafileapi.test"):
        raise ValueError("不是受管测试应用")
    path = f"{recovery.MODULE}/config/apps/{package}.json"
    device.su(f"mkdir {recovery.LOCK} && printf %s {token} > {recovery.LOCK}/owner")
    safe_to_release = True
    try:
        snapshots = {path:device.config_snapshot(path)}
        if global_overrides is not None:
            snapshots[recovery.GLOBAL] = device.config_snapshot(recovery.GLOBAL)
        templates = f"{recovery.MODULE}/config/templates.json"
        if template is not None:
            snapshots[templates] = device.config_snapshot(templates)
        (device.output/f"original-{token}.json").write_text(json.dumps(snapshots), encoding="utf8")
        try:
            if template is not None:
                saved = snapshots[templates]
                existing = json.loads(base64.b64decode(saved["base64"])) if saved["exists"] else {}
                device.write(templates, json.dumps(existing | {"templates":[*existing.get("templates", []), template]}))
            if global_overrides is not None:
                saved = snapshots[recovery.GLOBAL]
                old = json.loads(base64.b64decode(saved["base64"])) if saved["exists"] else {}
                device.write(recovery.GLOBAL, json.dumps(old | global_overrides))
            if config is None:
                device.su("rm -f " + shlex.quote(path))
            else:
                device.write(path, json.dumps(config))
            device.adb("shell", f"am force-stop --user 0 {package}")
            yield
        except CleanupFailure:
            safe_to_release = False
            raise
        finally:
            errors = []
            if getattr(device, "permission_saves", []):
                try: device.restore_permissions()
                except Exception as error: errors.append(str(error))
            for target, original in snapshots.items():
                try:
                    device.restore_config(target, original)
                except Exception as error:
                    errors.append(str(error))
            if errors:
                safe_to_release = False
                raise CleanupFailure("配置恢复未完成：" + "; ".join(errors))
    finally:
        if safe_to_release:
            device.su(f'test "$(cat {recovery.LOCK}/owner)" = {token} && rm {recovery.LOCK}/owner && rmdir {recovery.LOCK}')


def prepare_storage_directory(device, user, directory, name):
    raw = device.app_case(user, f"{name}-mkdir-{user}", "file_mkdir", file_dir=directory)
    recovery.validate_app_result(raw, "file_mkdir")


def verify_restored_editor_mounts(before, after, user):
    system = recovery.top(before["init_mountinfo"], f"/mnt/user/{user}/emulated")
    host = recovery.fields(before["host"])["dev"]
    if not system or system["dev"] == host or after["ledger"] != "__absent__":
        raise AssertionError("Missing Android system view or residual SRX ledger")
    for target in recovery.storage_parents(user):
        if not recovery.view_restored(before, target, host):
            raise AssertionError(f"Missing active shared host at {target}")
        restored = recovery.mounts(after["mountinfo"], target)
        if len(restored) != 1 or any(restored[0][key] != system[key] for key in ("dev", "root", "source", "fs")):
            raise AssertionError(f"Wrong restored system mount at {target}")
        identifier = restored[0]["id"]
        saved_target = f"{recovery.MODULE}/tmp/original_views/{user}-{target.strip('/').replace('/', '_')}"
        original = [line.split() for line in before["mountinfo"].splitlines() if line.split()[4] == saved_target]
        current = [line.split() for line in after["mountinfo"].splitlines() if line.split()[0] == str(identifier)]
        if (len(original) != 1 or len(current) != 1 or original[0][0] != str(identifier)
                or original[0][2:4] != current[0][2:4] or recovery.mounts(after["mountinfo"], saved_target)):
            raise AssertionError(f"Original Android mount identity changed at {target}")
        # propagate_from 取决于进程根可见的主传播组，移动原挂载后可能变化。
        # 其余传播组、挂载标志与超级块选项均须保持。
        def mount_options(fields):
            return [field for field in fields[5:] if not field.startswith("propagate_from:")]
        if mount_options(original[0]) != mount_options(current[0]):
            raise AssertionError(f"Original mount identity, flags or propagation changed at {target}")


def editor_placement(folder, label, users, legacy=False):
    placements = {}
    for path in folder.glob(f"{label}-*-io.json"):
        match = re.fullmatch(re.escape(label) + r"-(\d+)-io\.json", path.name)
        if not match:
            raise ValueError(f"编辑器回执文件名无效：{path.name}")
        user = int(match[1])
        record = json.loads(path.read_text(encoding="utf8"))
        if legacy:
            record = record | {key:None if record[key] == "__absent__" else record[key] for key in ("real", "private")}
        if user in placements or record["payload"] != f"profile-{user}":
            raise ValueError(f"编辑器回执身份不符：{path.name}")
        (recovery.validate_io if user == 0 else recovery.validate_unredirected_io)(record)
        placements[user] = {key:record[key] for key in ("private", "real")}
    if set(placements) != set(users):
        raise ValueError("缺少编辑器用户落点")
    return placements


def check_trial(trial, status, log):
    expected = {"first":0, "prepare":130, "execute":130, "cleanup":1, "second":0}[trial]
    if status != expected or re.search(r"^FAIL \[(?:cleanup|scenario|basic)\]", log, re.M):
        raise ValueError(f"{trial}: exit={status}, expected={expected}; inspect runner.log")
    if log.splitlines().count("== cleanup test artifacts ==") != 1:
        raise ValueError(f"{trial}: cleanup was not observed exactly once")
    if trial in ("first", "second", "cleanup") and log.splitlines().count("PASS [scenario] id=1") != 1:
        raise ValueError(f"{trial}: missing numbered scenario verdict")


def set_media_ops(device, mode):
    package = "me.fakerqu.mediafileapi.test"
    device.save_permissions(0, device.su(f"cat {recovery.LOCK}/owner").strip(), package)
    for op in ("MANAGE_MEDIA", "MANAGE_EXTERNAL_STORAGE"):
        for option in ("", "--uid"):
            device.su(f"cmd appops set --user 0 {option} {package} {op} {mode}")


def bash_trial(env, trial, checkpoint, log):
    with log.open("w", encoding="utf8") as stream:
        process = subprocess.Popen(["bash", str(HERE/"run-storage-redirect-scenarios.sh")], stdout=stream, stderr=subprocess.STDOUT, env=env, start_new_session=True)
        try:
            if checkpoint:
                deadline = time.monotonic() + 900
                while checkpoint not in log.read_text(encoding="utf8", errors="replace"):
                    if process.poll() is not None or time.monotonic() >= deadline:
                        raise RuntimeError(f"没有到达中断检查点：{trial}")
                    time.sleep(0.1)
                process.terminate()
            status = process.wait(timeout=900)
        finally:
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGTERM)
                try:
                    process.wait(timeout=90)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait()
    check_trial(trial, status, log.read_text(encoding="utf8", errors="replace"))


def detached_trial(directory, env, phase):
    start = os.environ | env | {"SRX_LAUNCH":str(HERE/"start-detached-scenarios.ps1"), "SRX_OUT":str(directory.resolve()),
                                "SRT_AUDIT_PAUSE_AT":phase or ""}
    raw = subprocess.check_output(["pwsh", "-NoProfile", "-NonInteractive", "-Command",
        "[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false); & $env:SRX_LAUNCH -RunRoot $env:SRX_OUT -Serial $env:ANDROID_SERIAL | ConvertTo-Json -Compress"], env=start, encoding="utf8", timeout=60)
    receipt = json.loads(raw)
    marker = Path(receipt["ExitFile"])
    if marker.parent.parent.resolve() != directory.resolve() or marker.name != "exit.txt":
        raise ValueError("Detached runner returned a foreign receipt")
    checkpoint = marker.parent/f"checkpoint-{phase}"
    request = marker.parent/"cancel.request"
    deadline = time.monotonic() + 900
    while not marker.is_file():
        if phase and checkpoint.is_file() and not request.exists():
            if checkpoint.read_text() != env["ANDROID_SERIAL"]: raise ValueError("Wrong checkpoint device")
            request.touch(exist_ok=False)
        if time.monotonic() >= deadline:
            request.touch(exist_ok=True)
            raise TimeoutError(f"Detached runner did not finish; preserve {marker.parent}")
        time.sleep(.1)
    text = Path(receipt["Stdout"]).read_text(encoding="utf-8-sig")
    if phase and not request.is_file(): raise ValueError(f"Missing cancellation handshake: {phase}")
    if int(marker.read_text()) != (130 if phase else 0) or "FAIL [cleanup]" in text or "FAIL [scenario]" in text:
        raise ValueError(f"Detached business or cleanup failure: {marker}")
    if text.splitlines().count("== 清理测试产物 ==") != 1 or (("ALL_SCENARIOS_PASSED" in text.splitlines()) != (phase is None)):
        raise ValueError("Missing or contradictory detached verdict")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--control-serial", help="Read-only second emulator for isolation checks")
    parser.add_argument("--fixture", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--disposable", action="store_true", required=True)
    planned_steps = json.loads((HERE/"extended-steps.json").read_text(encoding="utf8"))
    parser.add_argument("--step", action="append", choices=[step for step in planned_steps if step != "cleanup"])
    parser.add_argument("--editor-shared-host", action="store_true", help="Require the secondary user's shared FUSE view before editing")
    args = parser.parse_args()
    if args.control_serial == args.serial:
        parser.error("Control and target must be different devices")
    args.output.mkdir(parents=True, exist_ok=False)
    device = recovery.Device(args.serial, args.output)
    if device.adb("shell", "getprop ro.kernel.qemu").strip() != "1":
        parser.error("只允许一次性模拟器")
    device.su(f"test ! -e {recovery.LOCK}")
    results = []
    initial_users = device.adb("shell", "pm list users").splitlines()
    boot = device.adb("shell", "cat /proc/sys/kernel/random/boot_id").strip()
    unsafe = False
    def step(name, fn):
        nonlocal unsafe
        if args.step and name not in args.step and name != "cleanup" and not name.startswith(("item-grant-", "selected-photos-", "permission-")):
            return
        if unsafe and name != "cleanup":
            results.append({"step":name, "passed":False, "blocked":"cleanup"})
            return
        try:
            fn()
            results.append({"step":name, "passed":True})
        except Exception as error:
            results.append({"step":name, "passed":False, "error":str(error)})
            if isinstance(error, CleanupFailure):
                unsafe = True
            if not name.startswith(("item-grant-", "selected-photos-", "permission-")):
                try:
                    device.su(f"test ! -e {recovery.LOCK}")
                    if name in ("repeat-cleanup", "package-lifecycle", "cleanup"):
                        unsafe = True
                except Exception:
                    unsafe = True
        (args.output/"results.json").write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf8")
    def contract(name, *options, output=None):
        subprocess.run([sys.executable, str(HERE/"run-android-contracts.py"), "--output", str(output or args.output),
                        "--profile", name, *options], env=os.environ | {"ANDROID_SERIAL":args.serial}, check=True, timeout=900)
    def matrix(name, *options):
        subprocess.run([sys.executable, str(HERE/"run-storage-view-recovery.py"), "--disposable", "--serial", args.serial,
                        "--fixture", str(args.fixture), "--output", str(args.output/name), *options], check=True)
    label = "SrxAudit-" + uuid.uuid4().hex
    reply = device.adb("shell", "pm create-user " + label, timeout=180)
    match = re.fullmatch(r"Success: created user id (\d+)", reply.strip())
    if not match or int(match[1]) < 1:
        raise RuntimeError(f"不能确认新建用户：{reply}")
    user = match[1]
    owner_peer = "me.fakerqu.mediafileapi.test"
    installed_peer_digest = None
    def owner_has_peer():
        return f"package:{owner_peer}" in device.adb("shell", f"pm list packages --user 0 {owner_peer}").splitlines()
    try:
        device.prepare_user(int(user))
        def inventory():
            lib = "me.fakerqu.mediafileapi.test"
            if f"package:{lib}" in device.adb("shell", "pm list packages --user 0 " + lib).splitlines():
                raise ValueError("次用户专用夹具已安装在主用户，不改动既有应用")
            folder = Path("tests/storage-redirect-test/media-file-api/build/outputs/apk/androidTest/debug")
            apk, = folder.glob("*.apk")
            device.adb("install", "--user", user, "-t", "-r", str(apk), timeout=120)
            contract("inventory", "--secondary-user", user, "--secondary-only", lib, "--owner-only", "org.srx.manager.debug")
        step("inventory", inventory)
        needs_peer = not args.step or bool(set(args.step) & {"permissions", "wal-native", "wal-redirect"})
        if not unsafe and needs_peer and not owner_has_peer():
            folder = Path("tests/storage-redirect-test/media-file-api/build/outputs/apk/androidTest/debug")
            apk, = folder.glob("*.apk")
            installed_peer_digest = hashlib.sha256(apk.read_bytes()).hexdigest()
            if device.adb("install", "--user", "0", "-t", "-r", str(apk), timeout=120).splitlines()[-1:] != ["Success"]:
                raise RuntimeError("主用户测试夹具安装失败")
        def permissions():
            lib = "me.fakerqu.mediafileapi.test"
            rows = []
            def placement(name):
                bases = ["/data/media/0", *(f"/data/media/0/Android/data/{pkg}/sdcard" for pkg in (recovery.APP, lib))]
                result = device.su("set -e; test -x /data/media/0; for f in " + shlex.join([f"{base}/Pictures/{name}/{name}.jpg" for base in bases]) +
                                   '; do if test ! -L "$f" && test -f "$f"; then sha256sum "$f"; else sh -c ' +
                                   shlex.quote((HERE/"check-public-fixtures.sh").read_text(encoding="utf8")) + ' sh unexpected_path "$f"; fi; done').splitlines()
                if len(result) != 1 or not re.fullmatch(r"[a-f0-9]{64}\s+/.+", result[0]):
                    raise AssertionError(f"Unexpected physical image: {result}")
                return result
            originals = []
            def verify(uri, digest, allowed, phase):
                subprocess.run([sys.executable, str(HERE/"run-android-contracts.py"), "--output", str(args.output/phase),
                                "--profile", "permissions", "--expected-read", str(allowed).lower(), "--foreign-uri", uri,
                                "--expected-digest", digest], env=os.environ | {"ANDROID_SERIAL":args.serial}, check=True, timeout=480)
            try:
                for key in (label, label+"-control"):
                    raw = device.app_case(0, key+"-create", "mediastore_create_image", file_name=key+".jpg", relative_path=f"Pictures/{key}/")
                    recovery.validate_app_result(raw, "mediastore_create_image")
                    match = re.search(r"\buri=(content://media/(?:external|external_primary)/images/media/[0-9]+)\b", raw)
                    if not match:
                        raise RuntimeError("创建方未返回图片 URI")
                    rows.append((match[1], None))
                    originals.append(placement(key))
                    rows[-1] = (match[1], originals[-1][0].split()[0])
                def select_named_photo(enabled):
                    uri = rows[0][0]
                    device.su(f"content update --user 0 --uri {shlex.quote(uri)} --bind is_favorite:i:1")
                    listed = device.su("content query --user 0 --uri content://media/external/images/media --projection _id --where 'is_favorite=1'").strip()
                    if not re.fullmatch(r"Row: 0 _id=" + re.escape(uri.rsplit("/", 1)[1]), listed):
                        raise ValueError("收藏夹不是本轮独占夹具，不操作其它照片：" + listed)
                    contract("selected-photos", "--fixture-name", label, output=args.output/f"selected-photos-{int(enabled)}")
                for enabled in (False, True):
                    with configured(device, {"users":{"0":{"enabled":enabled}}}, lib):
                        set_media_ops(device, "deny")
                        device.su(f"pm revoke --user 0 {lib} android.permission.READ_MEDIA_IMAGES")
                        device.su(f"pm revoke --user 0 {lib} android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                        selected_ok = False
                        for state, granted in (("deny",False), ("one",True), ("selected",True), ("removed",False)):
                            if state == "one":
                                step(f"item-grant-{int(enabled)}", lambda: contract("item-grant", "--foreign-uri", rows[0][0], "--sibling-uri", rows[1][0], "--fixture-name", label+".jpg", output=args.output/f"item-grant-{int(enabled)}"))
                            elif state == "selected":
                                step(f"selected-photos-{int(enabled)}", lambda: select_named_photo(enabled))
                                selected_ok = results[-1]["passed"]
                                if not selected_ok: continue
                            elif state == "removed":
                                device.su(f"pm revoke --user 0 {lib} android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                                if not selected_ok: continue
                            for index, (uri, digest) in enumerate(rows):
                                phase = f"permission-{int(enabled)}-{state}-{index}"
                                def check_item():
                                    if state != "one":
                                        verify(uri, digest, granted and index == 0, phase)
                                    raw = device.app_case(0, f"owner-{int(enabled)}-{state}-{index}", "mediastore_read_image", media_uri=uri)
                                    recovery.validate_app_result(raw, "mediastore_read_image")
                                    if placement(label if index == 0 else label+"-control") != originals[index]:
                                        raise AssertionError("Restricted operation changed the physical image")
                                step(phase, check_item)
            finally:
                def remove_image(item):
                    index, (uri, _) = item
                    raw = device.app_case(0, f"permissions-delete-{index}", "mediastore_delete_image", media_uri=uri)
                    recovery.validate_app_result(raw, "mediastore_delete_image")
                clean_owned(enumerate(rows), remove_image)
        def permission_stage():
            first = len(results)
            permissions()
            failed = [row['step'] for row in results[first:] if not row['passed']]
            if failed: raise AssertionError("未通过的媒体权限阶段：" + ", ".join(failed))
        step("permissions", permission_stage)
        if not unsafe:
            device.adb("shell", "cmd package install-existing --user " + user + " " + recovery.APP)
        def editor():
            template = {"id":label, "name":label, "config":{"users":{"0":{"enabled":True, "allowed_real_paths":["Pictures/"+label]}, user:{"enabled":False}}}}
            secondary = {"enabled":True}
            if args.editor_shared_host:
                secondary["allowed_real_paths"] = ["Pictures/" + label]
            with configured(device, {"users":{"0":{"enabled":False}, user:secondary}}, global_overrides={"app_config_auto_save":True}, template=template):
                paths = len(device.owned_files)
                try:
                    before = {}
                    for uid in (0, int(user)):
                        device.save_permissions(uid, device.su(f"cat {recovery.LOCK}/owner").strip())
                        grant = (HERE/"grant-storage-test-permissions.sh").read_text(encoding="utf8")
                        device.su(f"sh -c {shlex.quote(grant)} sh {recovery.APP} {uid} disposable", timeout=180)
                        pid = device.start(uid, system_only=uid == 0, any_redirect=uid != 0 and not args.editor_shared_host)
                        before[uid] = device.snapshot(pid, f"editor-{uid}-before")
                    contract("editor", "--secondary-user", user, "--fixture-name", label)
                    failures = []
                    for uid, enabled in ((0, True), (int(user), False)):
                        try:
                            prior = before[uid]
                            after = device.snapshot(prior["pid"], f"editor-{uid}-after")
                            if any(after[key] != prior[key] for key in ("pid", "uid", "start", "namespace")):
                                raise AssertionError("Editor changed process identity")
                            if not enabled and args.editor_shared_host:
                                verify_restored_editor_mounts(prior, after, uid)
                            prepare_storage_directory(device, uid, f"/storage/emulated/{uid}/Download", label)
                            record = device.app_write(uid, f"{label}-{uid}", f"profile-{uid}")
                            (recovery.validate_io if enabled else recovery.validate_unredirected_io)(record)
                        except Exception as error:
                            failures.append(f"用户 {uid}: {error}")
                    if failures:
                        raise AssertionError("; ".join(failures))
                    placements = editor_placement(args.output, label, (0, int(user)))
                    (args.output/"editor-placement.json").write_text(json.dumps(placements), encoding="utf8")
                finally:
                    clean_owned(device.owned_files[paths:], lambda path: device.su("rm -f " + shlex.quote(path)))
        step("editor", editor)
        def interrupted_attach():
            uid = int(user)
            pkg = recovery.APP
            disabled = {"users":{user:{"enabled":False}}}
            control = f"/system/bin/sh {recovery.MODULE}/bin/srxctl reconcile-app {pkg}"
            with configured(device, disabled, global_overrides={"file_monitor_enabled":False}):
                first_file = len(device.owned_files)
                try:
                    device.save_permissions(uid, device.su(f"cat {recovery.LOCK}/owner").strip())
                    grant = (HERE/"grant-storage-test-permissions.sh").read_text(encoding="utf8")
                    device.su(f"sh -c {shlex.quote(grant)} sh {pkg} {uid} disposable", timeout=180)
                    pid = device.start(uid, system_only=True)
                    device.write(recovery.CONFIG, json.dumps({"users":{user:{"enabled":True, "allowed_real_paths":["Pictures/"+label]}}}))
                    device.su(control)
                    before = device.snapshot(pid, "interrupted-before")
                    if not recovery.active_redirect_view(before, uid):
                        raise AssertionError("Missing active redirect before interrupting publication")
                    # 只修改策略，回执后的第一次写入就应落入公共下载目录；所有挂载必须原地保留。
                    file_name = label + "-hot"
                    prepare_storage_directory(device, uid, f"/storage/emulated/{uid}/Download", label+"-before-hot")
                    recovery.validate_io(device.app_write(uid, label+"-private-control", "private-control"))
                    device.write(recovery.CONFIG, json.dumps({"users":{user:{"enabled":True, "allowed_real_paths":["Download"]}}}))
                    hot_ack = device.su(control).strip()
                    if not re.fullmatch(r"running app remount completed request=[\w.-]+", hot_ack):
                        raise AssertionError(hot_ack)
                    hot_io = device.app_write(uid, file_name, "hot-public")
                    recovery.validate_unredirected_io(hot_io)
                    hot = device.snapshot(pid, "hot-after")
                    if any(before[k] != hot[k] for k in ("pid","uid","start","namespace","ledger")):
                        raise AssertionError("策略热更新重建了进程或挂载账本")
                    host_fields = recovery.fields(hot["host"])
                    policies = dict(pair.split(":") for pair in host_fields["policies"].split(",") if pair)
                    fp = int(policies[hot["uid"]])
                    marker = f"daemon shared host policy hot-updated pid={pid} pkg={pkg} dev={host_fields['dev']} fingerprint={fp:016x}"
                    device.su(f"grep -F -- {shlex.quote(marker)} {recovery.MODULE}/logs/running.log")
                    for target in recovery.storage_parents(uid):
                        old = recovery.mounts(before["mountinfo"], target)
                        if len(old) != 1 or old != recovery.mounts(hot["mountinfo"], target):
                            raise AssertionError(f"热更新改变了活动入口：{target}")
                    (args.output/"hot-ack.txt").write_text(hot_ack + "\n" + marker + "\n", encoding="utf8")
                    # 模拟挂载已变更、状态文件与身份账本尚未发布的中断窗口。
                    state = f"{recovery.MODULE}/tmp/mount_state"
                    records = [f"{state}/{pkg}_{pid}.state", f"{state}/identity/{pkg}_{pid}.identity"]
                    checks = [*(f"test -f {p}" for p in records), "rm " + shlex.join(records), *(f"test ! -e {p}" for p in records)]
                    device.su(" && ".join(checks))
                    device.write(recovery.CONFIG, json.dumps(disabled))
                    ack = device.su(control).strip()
                    if not re.fullmatch(r"running app remount completed request=[\w.-]+", ack):
                        raise AssertionError(ack)
                    record = device.app_write(uid, label+"-interrupted", "first-public-write")
                    (args.output/"interrupted-ack.txt").write_text(ack + "\n", encoding="utf8")
                    recovery.validate_unredirected_io(record)
                    after = device.snapshot(pid, "interrupted-after")
                    if any(before[k] != after[k] for k in ("pid", "uid", "start", "namespace")):
                        raise AssertionError("Interrupted attach changed process identity")
                    verify_restored_editor_mounts(before, after, uid)
                    device.write(recovery.CONFIG, json.dumps({"users":{user:{"enabled":True, "allowed_real_paths":["Download"]}}}))
                    device.su(control)
                    active = device.snapshot(pid, "child-cover-before")
                    device.adb("shell", "mkdir " + device.remote)
                    try:
                        device.adb("push", str(args.fixture), device.remote + "/fixture")
                        device.adb("shell", "chmod 755 " + device.remote + "/fixture")
                        child = f"/storage/emulated/{uid}"
                        command = device.fault_command(active, uid, child, "foreign", recovery.fields(active["host"])["dev"])
                        covered = device.snapshot(pid, "child-cover-fault", inject=(command,))
                        foreign = recovery.top(covered["mountinfo"], child)
                        if not foreign or foreign["source"] != "issue18-foreign":
                            raise AssertionError("未建立独立的用户根覆盖")
                        reply = device.su(control + "; echo status=$?")
                        final = device.snapshot(pid, "child-cover-after")
                        if ("remount_reason=mount-failed" not in reply or "status=1" not in reply
                                or recovery.top(final["mountinfo"], child) != foreign or final["ledger"] != covered["ledger"]):
                            raise AssertionError("未拒绝外部用户根覆盖，或移除了外部挂载：" + reply)
                    finally:
                        device.adb("shell", f"rm -f {device.remote}/fixture && rmdir {device.remote}")
                finally:
                    device.adb("shell", f"am force-stop --user {uid} {pkg}")
                    clean_owned(device.owned_files[first_file:], lambda path: device.su("rm -f " + shlex.quote(path)))
        step("interrupted-attach", interrupted_attach)
        def picker():
            with configured(device, {"users":{"0":{"enabled":True,"allowed_real_paths":["Documents"]}}}, global_overrides={"file_monitor_enabled":True}):
                contract("picker")
        step("picker", picker)
        def wal(redirect):
            with configured(device, {"users":{"0":{"enabled":redirect, "allowed_real_paths":["Pictures/SrxWalControl"]}}}):
                set_media_ops(device, "allow")
                contract("wal-redirect" if redirect else "wal-native")
        step("wal-native", lambda: wal(False))
        step("wal-redirect", lambda: wal(True))
        def preview():
            rules = {"enabled":True, "path_mappings":{"DCIM/SrxPreview":"DCIM/SrxPreviewMapped"}}
            with configured(device, {"users":{"0":rules}}):
                contract("mapped-preview")
        step("mapped-preview", preview)
        def rejection():
            filename = label + ".txt"
            directory = "Documents/" + label
            with configured(device, {"users":{"0":{"enabled":True, "read_only_paths":[directory + "/" + filename]}}}):
                contract("rejection", "--rejected-name", filename)
        step("rejection", rejection)
        step("shared-fuse", lambda: matrix("shared-fuse", "--isolation-user", user))
        step("namespace-bind", lambda: matrix("namespace-bind", "--namespace-bind"))
        def lifecycle():
            package = recovery.APP
            owned_start = len(device.owned_files)
            app_apk, = Path("tests/storage-redirect-test/app/build/outputs/apk/debug").glob("*.apk")
            template = {"id":label, "name":label, "config":{"users":{"0":{"enabled":True, "allowed_real_paths":["Pictures/" + label]}}}}
            def remove():
                if device.adb("uninstall", package, timeout=180).strip() != "Success":
                    raise RuntimeError("无法卸载本轮测试应用")
            def install():
                if device.adb("install", "--user", "0", "-r", str(app_apk), timeout=180).splitlines()[-1:] != ["Success"]:
                    raise RuntimeError("无法重装本轮测试应用")
            def profiles(predicate):
                end = time.monotonic() + 120
                while time.monotonic() < end:
                    value = device.read(recovery.CONFIG)
                    if value != "__absent__":
                        data = json.loads(value)
                        if predicate(data.get("users", {})):
                            return data
                    time.sleep(1)
                raise RuntimeError("包事件未产生预期的用户配置")
            with configured(device, None, global_overrides={"auto_enable_redirect_for_new_apps":True, "auto_enable_new_apps_template_id":label}, template=template):
                try:
                    remove()
                    install()
                    data = profiles(lambda rows: rows.get("0", {}).get("allowed_real_paths") == ["Pictures/"+label])
                    templates_path = recovery.MODULE + "/config/templates.json"
                    templates = json.loads(device.read(templates_path))
                    templates["templates"] = [entry for entry in templates["templates"] if entry["id"] != label]
                    device.write(templates_path, json.dumps(templates))
                    device.adb("shell", f"cmd package install-existing --user {user} {package}")
                    data = profiles(lambda rows: rows.get(user, {}).get("enabled") is True)
                    if any(data["users"][user].get(key) for key in ("allowed_real_paths", "path_mappings", "read_only_paths")):
                        raise AssertionError("Deleted template unexpectedly supplied secondary rules")
                    if device.adb("shell", f"pm uninstall --user {user} {package}").strip() != "Success":
                        raise RuntimeError("Secondary uninstall failed")
                    if device.adb("shell", f"pm list packages --user {user} {package}").strip():
                        raise AssertionError("Secondary package still installed")
                    if not device.adb("shell", f"pm path --user 0 {package}").startswith("package:"):
                        raise AssertionError("Partial uninstall removed the owner package")
                    device.adb("shell", f"cmd package install-existing --user {user} {package}")
                    data["users"][user] = {"enabled":False, "read_only_paths":["Documents/"+label]}
                    device.write(recovery.CONFIG, json.dumps(data))
                    install()
                    profiles(lambda rows: rows.get("0", {}).get("enabled") is True and rows.get(user, {}).get("enabled") is False)
                    remove()
                    profiles(lambda rows: rows.get("0", {}).get("_srx_uninstall_disabled_serial") is not None)
                    install()
                    profiles(lambda rows: rows.get("0", {}).get("enabled") is True and rows.get(user, {}).get("enabled") is False and rows.get(user, {}).get("read_only_paths") == ["Documents/"+label])
                    device.adb("shell", "cmd package install-existing --user " + user + " " + package)
                    for uid, enabled in ((0, True), (int(user), False)):
                        grant = (HERE/"grant-storage-test-permissions.sh").read_text(encoding="utf8")
                        device.save_permissions(uid, device.su(f"cat {recovery.LOCK}/owner").strip())
                        device.su(f"sh -c {shlex.quote(grant)} sh {package} {uid} disposable", timeout=180)
                        device.start(uid, system_only=not enabled, any_redirect=enabled)
                        record = device.app_write(uid, f"{label}-reinstalled-{uid}", label)
                        (recovery.validate_io if enabled else recovery.validate_unredirected_io)(record)
                finally:
                    for file in device.owned_files[owned_start:]:
                        device.su("rm -f " + shlex.quote(file))
                    if not device.adb("shell", f"pm list packages --user 0 {package}").strip():
                        install()
        step("package-lifecycle", lifecycle)
        def repeat_cleanup():
            sentinel = f"/data/media/0/Download/SrtKeep-{label}.txt"
            device.su(f"set -C; printf %s {label} > {sentinel}")
            try:
                repeat_trials(sentinel)
            finally:
                device.su(f'test "$(cat {sentinel})" = {label} && rm {sentinel}')
        def repeat_trials(sentinel):
            paths = (recovery.CONFIG, recovery.GLOBAL, recovery.MODULE+"/config/apps/com.android.settings.json",
                     recovery.MODULE+"/config/apps/com.android.providers.downloads.json")
            control = recovery.Device(args.control_serial, args.output) if args.control_serial else None
            def state(target, record):
                pkg = recovery.APP
                snapshot = permission_tools["capture"](target.su, pkg)
                record.write_text(json.dumps(snapshot, ensure_ascii=False), encoding="utf8")
                grants = [snapshot["granted"], snapshot["flags"]]
                ops = snapshot["modes"]
                return {"configs":{p:target.config_snapshot(p) for p in paths},
                        "boot":target.adb("shell", "cat /proc/sys/kernel/random/boot_id").strip(),
                        "stay":target.adb("shell", "settings get global stay_on_while_plugged_in"),
                        "idle":target.adb("shell", "am get-inactive " + pkg),
                        "whitelist":sorted(row for row in target.adb("shell", "cmd deviceidle whitelist").splitlines() if pkg in row.split(",")),
                        "users":target.adb("shell", "pm list users"), "grants":grants, "ops":ops,
                        "sentinel":target.config_snapshot(sentinel)}
            original = state(device, args.output/"baseline-appops.json")
            control_before = state(control, args.output/"control-baseline-appops.json") if control else None
            if control and original["boot"] == control_before["boot"]:
                raise ValueError("Control serial aliases the target boot")
            (args.output/"cleanup-baseline.json").write_text(json.dumps({"target":original,"control":control_before}), encoding="utf8")
            trials = (("first", None), ("prepare", "runner_checkpoint=prepared"), ("execute", "step 4/7:"), ("cleanup", "== cleanup test artifacts =="), ("second", None))
            for trial, checkpoint in trials:
                directory = args.output/f"repeat-{trial}"
                directory.mkdir()
                env = os.environ | {"ANDROID_SERIAL":args.serial, "SRT_ARTIFACT_DIR":str(directory.resolve()),
                                    "SRT_SCENARIOS":"1", "SRT_SKIP_FINAL_CLEANUP":"0", "SRT_DISPOSABLE_DEVICE":"1", "SRT_FAIL_FAST":"0"}
                log = directory/"runner.log"
                if os.name == "nt":
                    detached_trial(directory, env, trial if checkpoint else None)
                else:
                    bash_trial(env, trial, checkpoint, log)
                device.su(f"test ! -e {recovery.LOCK}")
                after = state(device, directory/"appops.json")
                control_after = state(control, directory/"control-appops.json") if control else None
                (directory/"state-after.json").write_text(json.dumps({"target":after,"control":control_after}), encoding="utf8")
                if after != original or control_after != control_before:
                    raise RuntimeError(f"State drift after {trial}; compare baseline and state-after")
        step("repeat-cleanup", repeat_cleanup)
    finally:
        def remove_owned_peer():
            if installed_peer_digest is None or not owner_has_peer():
                return
            installed = device.adb("shell", f"pm path --user 0 {owner_peer}").strip()
            if not re.fullmatch(r"package:/data/app/[^\s]+/base\.apk", installed):
                raise RuntimeError("不能确认主用户测试夹具路径")
            if device.su("sha256sum " + shlex.quote(installed[8:])).split()[0] != installed_peer_digest:
                raise RuntimeError("主用户测试夹具摘要已变化，保留现场")
            if device.adb("shell", f"pm uninstall --user 0 {owner_peer}").strip() != "Success" or owner_has_peer():
                raise RuntimeError("主用户测试夹具清理失败")
        def remove_owned_user():
            users = device.adb("shell", "pm list users")
            if not re.search(r"UserInfo\{" + user + ":" + label + ":", users):
                raise RuntimeError("用户归属已改变，不执行删除")
            reply = device.adb("shell", "pm remove-user " + user, timeout=180)
            if "Success" not in reply:
                raise RuntimeError(reply)
            deadline = time.monotonic() + 60
            while device.adb("shell", "pm list users").splitlines() != initial_users:
                if time.monotonic() >= deadline:
                    raise RuntimeError("清理后用户清单与原状态不符")
                time.sleep(1)
        def cleanup():
            if device.adb("shell", "cat /proc/sys/kernel/random/boot_id").strip() != boot:
                raise RuntimeError("启动身份已变化")
            clean_owned((remove_owned_peer, remove_owned_user), lambda action: action())
            device.su(f"test ! -e {recovery.LOCK}")
        step("cleanup", cleanup)
    if os.getenv("SRT_STAGE_ID") and results[-1] == {"step":"cleanup", "passed":True}:
        device.su(f"test ! -e {recovery.LOCK}")
        if not unsafe:
            (args.output/"cleanup.txt").write_text(os.environ["SRT_STAGE_ID"] + "\n", encoding="utf8")
    expected_steps = set(args.step or planned_steps) | {"cleanup"}
    fixed_steps = [row["step"] for row in results if row["step"] in planned_steps]
    if sorted(fixed_steps) != sorted(expected_steps):
        raise RuntimeError("实际执行的固定步骤与计划不一致")
    if any(not result["passed"] for result in results):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
