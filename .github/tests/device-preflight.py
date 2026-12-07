"""两个本地入口共用的限时启动、构件身份与运行状态检查。"""
import argparse
import hashlib
import os
from pathlib import Path
import re
import shlex
import subprocess
import time
import zipfile


def adb(args, timeout=15):
    serial = os.environ.get("ANDROID_SERIAL")
    if not serial:
        raise ValueError("需要显式选择 ANDROID_SERIAL")
    return subprocess.check_output(["adb", "-s", serial, *args], timeout=timeout, text=True).strip()


def boot(previous, seconds):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            value = adb(["shell", "getprop sys.boot_completed; cat /proc/sys/kernel/random/boot_id"],
                        min(10, max(0.01, end - time.monotonic()))).split()
            if len(value) == 2 and value[0] == "1" and re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", value[1]) and value[1] != previous:
                return value[1]
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass
        time.sleep(min(2, max(0, end - time.monotonic())))
    raise TimeoutError("设备未在期限内进入预期启动轮次")


def root_command(command, call):
    if call("id -u") == "0":
        return command
    for prefix in ("su 0 sh -c", "su -c"):
        try:
            if call(prefix + " 'id -u'") == "0":
                break
        except subprocess.CalledProcessError:
            continue
    else:
        raise RuntimeError("没有可用的 root shell")
    return prefix + " " + shlex.quote(command)


def root(command, timeout=45):
    end = time.monotonic() + timeout
    def call(command):
        remaining = end - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("设备探测超时")
        return adb(["shell", command], remaining)
    return call(root_command(command, call))


def provider_ready(seconds):
    end = time.monotonic() + seconds
    probe = Path(__file__).with_name("media-provider-pid.sh").read_text(encoding="utf8")
    check = '''set -eu
test -w /data/media/0
reply=$(content query --user 0 --uri content://media/external_primary/file --projection _id --where '_id=-1' 2>&1) && [ "$reply" = 'No result found.' ] || exit 1
pid=$(PROBE); case "$pid" in ''|*[!0-9]*) exit 1;; esac
boot=$(cat /proc/sys/kernel/random/boot_id); test -n "$boot"
ticks=$(sed 's/^.*) //' /proc/$pid/stat | awk '{print $20}'); test -n "$ticks"
grep -Fq "stage=init_ok pid=$pid boot_id=$boot start_ticks=$ticks " /data/adb/modules/storage.redirect.x/logs/.media_hook_install_state.$pid
'''.replace("PROBE", probe)
    while time.monotonic() < end:
        try:
            root(check, min(10, max(0.01, end - time.monotonic())))
            return
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired, TimeoutError):
            time.sleep(min(1, max(0, end - time.monotonic())))
    raise TimeoutError("共享存储或本次 MediaProvider hook 未就绪")


def require_test_device():
    if os.environ.get("SRT_DISPOSABLE_DEVICE") == "1":
        if adb(["shell", "getprop ro.kernel.qemu"]) != "1":
            raise ValueError("一次性模拟器标记与实际设备不符")
    elif os.environ.get("SRT_DEDICATED_DEVICE") != "1":
        raise ValueError("设备测试会修改运行状态；请先选择专用测试设备，不对共享设备执行")


def runtime(abi, archive, timeout=45):
    files = (f"zygisk/{abi}.so", "bin/srx_daemon")
    script = '''set -eu
cd /data/adb/modules/storage.redirect.x
test ! -e disable && test -d config/apps && test -d logs || exit 1
for f in module.prop post-fs-data.sh service.sh sepolicy.rule LICENSE COPYING; do test -s "$f" || exit 1; done
boot=$(cat /proc/sys/kernel/random/boot_id); test -n "$boot"
test "$(cat .boot_ok 2>/dev/null)" = "$boot" || test -f "logs/boot_$boot.marker" || exit 1
pid=$(cat logs/.srx_daemon.pid); case "$pid" in ''|*[!0-9]*) exit 1;; esac
test "$(cat /proc/$pid/comm)" = srx_daemon
test "$(stat -Lc '%d:%i' /proc/$pid/exe)" = "$(stat -Lc '%d:%i' bin/srx_daemon)"
'''
    actual = root(script + "sha256sum " + " ".join(files), timeout).splitlines()
    if len(actual) != len(files):
        raise ValueError("模块构件清单不完整")
    digests = []
    for line, name in zip(actual, files):
        digest, path = line.split()
        if path != name or not re.fullmatch('[a-f0-9]{64}', digest):
            raise ValueError("模块构件摘要无效")
        digests.append(digest)
    if archive:
        with zipfile.ZipFile(archive) as package:
            if digests != [hashlib.sha256(package.read(name)).hexdigest() for name in files]:
                raise ValueError("设备活动模块与测试包不符")
    return "\n".join(actual)


def wait_runtime(abi, archive, seconds):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            return runtime(abi, archive, min(45, max(0.01, end - time.monotonic())))
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            time.sleep(min(1, max(0, end - time.monotonic())))
    raise TimeoutError("模块未在期限内报告本次启动就绪")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("boot", "module", "apk", "target", "provider"))
    parser.add_argument("--previous", default="")
    parser.add_argument("--seconds", type=int, default=900)
    parser.add_argument("--abi", choices=("x86_64", "arm64-v8a"), default="arm64-v8a")
    parser.add_argument("--artifact", type=Path)
    args = parser.parse_args()
    if args.action == "target":
        require_test_device()
    elif args.action == "boot":
        print(boot(args.previous, args.seconds))
    elif args.action == "provider":
        provider_ready(args.seconds)
    elif args.action == "module":
        print(wait_runtime(args.abi, args.artifact, min(args.seconds, 120)))
    else:
        paths = adb(["shell", "pm path --user 0 me.fakerqu.test.storageredirect"]).splitlines()
        if len(paths) != 1 or not re.fullmatch(r"package:/data/app/[^\s]+/base\.apk", paths[0]):
            raise ValueError("没有找到唯一的测试 APK")
        digest = root("sha256sum " + shlex.quote(paths[0][8:])).split()[0]
        if not args.artifact or hashlib.sha256(args.artifact.read_bytes()).hexdigest() != digest:
            raise ValueError("测试 APK 摘要不符")
        print(digest)


if __name__ == "__main__":
    main()
