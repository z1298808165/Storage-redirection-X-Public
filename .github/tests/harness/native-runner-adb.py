#!/usr/bin/env python3
"""独立目录模拟设备的锁、启动轮次和恢复证明；未识别命令必须失败。"""
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys

folder = Path(os.environ["MOCK_HOME"])
fault = os.environ["FAULT"]
args = sys.argv[1:]
assert args[:2] == ["-s", "mock"], args
args = args[2:]
remote = "/data/local/tmp/srx-native-tests.fixture"
lock = "/data/local/tmp/srx-test-flow.lock"
if args[0] == "push":
    second = len(args) > 3
    sys.exit(7 if fault == ("second-push" if second else "first-push") else 0)
assert args[0] == "shell"
if args[1] == "mktemp":
    (folder/"remote").mkdir()
    print(remote)
    sys.exit()
cmd = args[1]
if cmd == "getprop ro.kernel.qemu":
    print("1")
    sys.exit()
if cmd == "id -u":
    if fault == "root-before-dispatch" and (folder/"lock/owner").exists() and not (folder/"injected").exists():
        (folder/"injected").touch()
        sys.exit(1)
    print("0")
    sys.exit()
boot = "different" if fault == "wrong-boot" or (fault == "reboot" and (folder/"started").exists()) else "boot-test"
if cmd.startswith("pm list packages -U"):
    print("package:me.fakerqu.test.storageredirect uid:10123")
elif cmd.startswith("dumpsys package"):
    print("User 0: installed=true")
    if fault == "save-refused": print(" android.permission.READ_MEDIA_VISUAL_USER_SELECTED: granted=true")
elif cmd.startswith("cmd appops get"):
    print("No operations.")
elif " && env " in cmd:
    assert (folder/"lock/owner").read_text() == re.search(r"SRT_ZN_OWNER=(\w+)",cmd)[1]
    (folder/"started").touch()
    if fault not in ("double", "no-proof"):
        proof = b"previous" if fault == "stale-proof" else (folder/"lock/owner").read_bytes()
        (folder/"lock/zn-restored").write_bytes(proof)
    sys.exit(8 if fault in ("test", "double") else 0)
elif cmd.startswith(("cat ", "test ")):
    cmd = cmd.replace("cat /proc/sys/kernel/random/boot_id", "printf %s " + boot)
    cmd = cmd.replace(remote, shlex.quote(str(folder/"remote"))).replace(lock, shlex.quote(str(folder/"lock")))
    if fault == "owner-write" and " && mkdir " in cmd:
        cmd = cmd.split(" && printf",1)[0] + " && false"
    if fault == "cleanup" and "rm -rf" in cmd:
        sys.exit(9)
    sys.exit(subprocess.run(["sh","-ec",cmd]).returncode)
else:
    raise ValueError(args)
