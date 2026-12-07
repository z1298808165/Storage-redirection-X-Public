"""在同一设备和启动轮次上准备、执行并核验原生测试阶段。"""
import argparse
import json
import os
from pathlib import Path
import re
import runpy
import shlex
import subprocess
import sys
import uuid

HERE = Path(__file__).resolve().parent
LOCK = "/data/local/tmp/srx-test-flow.lock"
BOOT = "/proc/sys/kernel/random/boot_id"


def publish(path, text):
    temp = path.with_name(path.name + "." + uuid.uuid4().hex)
    try:
        temp.write_text(text, encoding="utf8")
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def run(artifacts, abi, output):
    output.mkdir(parents=True, exist_ok=True)
    receipt = output / "native-cleanup.txt"
    receipt.unlink(missing_ok=True)
    preflight = runpy.run_path(str(HERE / "device-preflight.py"))
    serial = os.environ.get("ANDROID_SERIAL")
    if not serial:
        raise ValueError("需要显式选择 ANDROID_SERIAL")
    adb = ["adb", "-s", serial]
    preflight["require_test_device"]()
    root = preflight["root"]
    boot = root("cat " + BOOT)
    owner = uuid.uuid4().hex
    stage = os.environ.get("SRT_STAGE_ID", f"{serial}/{boot}/{owner}")
    if stage.split("/")[:2] != [serial, boot] or not re.fullmatch(r"[^/\s]+/[^/\s]+/[^/\s]+", stage) or not boot:
        raise ValueError("原生测试阶段与设备或启动轮次不符")
    saved = output / f"permissions-{owner}.json"
    permission = [sys.executable, str(HERE / "scenario-permission-state.py")]
    disposable = os.environ.get("SRT_DISPOSABLE_DEVICE") == "1"
    remote = None
    remote_known = True
    lock_attempted = False
    snapshot_valid = False
    dispatched = False
    primary = 1
    primary_error = None
    errors = []
    try:
        remote_known = False
        path = preflight["adb"](["shell", "mktemp", "-d", "/data/local/tmp/srx-native-tests.XXXXXX"])
        if not re.fullmatch(r"/data/local/tmp/srx-native-tests\.[A-Za-z0-9]+", path):
            raise ValueError("无效的原生测试临时目录")
        remote, remote_known = path, True
        subprocess.run([*adb, "push", str(artifacts) + "/.", remote + "/"], check=True)
        subprocess.run([*adb, "push", str(HERE/"run-zn-runtime-fixture.sh"),
                        str(HERE/"grant-storage-test-permissions.sh"), remote + "/"], check=True)
        lock_attempted = True
        root(f'test "$(cat {BOOT})" = {shlex.quote(boot)} && mkdir {LOCK} && '
             f'printf %s {owner} > {LOCK}/owner && test "$(cat {LOCK}/owner)" = {owner}')
        if disposable:
            pending = saved.with_suffix(".pending")
            try:
                subprocess.run([*permission, "save", str(pending), owner], check=True)
                os.replace(pending, saved)
            finally:
                pending.unlink(missing_ok=True)
            snapshot_valid = True
        args = ["env", f"SRT_ZN_OWNER={owner}", f"SRT_PERMISSION_MODE={'disposable' if disposable else 'check'}",
                "sh", remote+"/run-zn-runtime-fixture.sh", remote+"/zn-runtime-fixture",
                f"/data/adb/modules/storage.redirect.x/zygisk/{abi}.so", remote+"/grant-storage-test-permissions.sh",
                remote+"/srx_core-tests", remote+"/srx_daemon-tests"]
        guard = f'test "$(cat {BOOT})" = {shlex.quote(boot)} && test "$(cat {LOCK}/owner)" = {owner}'
        command = preflight["root_command"](guard + " && " + shlex.join(args), lambda probe: preflight["adb"](["shell", probe]))
        dispatched = True
        primary = subprocess.run([*adb, "shell", command]).returncode
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        primary = error.returncode if isinstance(error, subprocess.CalledProcessError) else 1
        primary_error = str(error)
        print(error, file=sys.stderr)
    finally:
        # 派发结果不明时也要求设备的恢复证明，不能凭本地退出码推断设备未变更。
        guard = f'test "$(cat {BOOT})" = {shlex.quote(boot)}'
        owned = guard + f' && test "$(cat {LOCK}/owner)" = {owner}'
        if lock_attempted:
            try:
                if dispatched and disposable:
                    if not snapshot_valid:
                        raise ValueError("缺少完整权限快照")
                    subprocess.run([*permission, "restore", str(saved), owner], check=True)
                restored = f' && test "$(cat {LOCK}/zn-restored)" = {owner}' if dispatched else ""
                files = f"{LOCK}/zn-restored {LOCK}/owner" if dispatched else f"{LOCK}/owner"
                root(owned + restored + f" && rm {files} && rmdir {LOCK}")
            except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
                errors.append(str(error))
        try:
            if not remote_known:
                raise ValueError("设备临时目录归属未确认")
            if remote:
                preflight["adb"](["shell", guard + f" && rm -rf {remote} && test ! -e {remote}"])
            root(guard + f" && test ! -e {LOCK}")
        except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
            errors.append(str(error))
        publish(output/"native-status.json", json.dumps(dict(stage=stage, owner=owner, dispatched=dispatched,
                test_exit=primary, error=primary_error, cleanup_errors=errors), ensure_ascii=False))
        if errors:
            print("FAIL [native_cleanup] " + "; ".join(errors), file=sys.stderr)
        else:
            publish(receipt, stage + "\n")
    return 1 if errors else primary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifacts", type=Path)
    parser.add_argument("abi", choices=("arm64-v8a", "x86_64"))
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    raise SystemExit(run(args.artifacts, args.abi, args.output))


if __name__ == "__main__":
    main()
