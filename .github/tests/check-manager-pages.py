"""Cold-start the exact manager APK on a disposable 16 KiB emulator."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from check_page_layout import check_archive


def cold_start(artifact, package, output):
    serial = os.environ["ANDROID_SERIAL"]
    if not serial or os.getenv("SRT_DISPOSABLE_DEVICE") != "1":
        raise ValueError("An explicit disposable emulator is required")

    def adb(*args, seconds=35):
        return subprocess.check_output(["adb", "-s", serial, *map(str, args)], timeout=seconds,
                                       encoding="utf-8", errors="replace").strip()

    def shell(command, seconds=35):
        return adb("shell", command, seconds=seconds)

    check_archive(artifact)
    if shell("getprop ro.kernel.qemu; getconf PAGE_SIZE").splitlines() != ["1", "16384"]:
        raise ValueError("Expected an emulator with 16384-byte pages")
    stamp = shell("date '+%m-%d %H:%M:%S.000'")
    if not re.fullmatch(r"\d\d-\d\d \d\d:\d\d:\d\d\.000", stamp):
        raise ValueError("Invalid device clock")
    if adb("install", "--no-incremental", "--user", "0", "-r", "-t", artifact, seconds=180).splitlines()[-1:] != ["Success"]:
        raise RuntimeError("APK installation failed")
    digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
    try:
        path = shell("pm path --user 0 " + package)
    except subprocess.CalledProcessError:
        path = ""
    if not re.fullmatch(r"package:/data/app/[^\s]+/base\.apk", path) or shell("sha256sum " + shlex.quote(path[8:])).split()[0] != digest:
        result = adb("install", "--no-incremental", "--user", "0", "-r", "-t", artifact, seconds=180)
        if result.splitlines()[-1:] != ["Success"]:
            raise RuntimeError(f"Manager APK install failed: {result}")
        path = shell("pm path --user 0 " + package)
        if not re.fullmatch(r"package:/data/app/[^\s]+/base\.apk", path) or shell("sha256sum " + shlex.quote(path[8:])).split()[0] != digest:
            raise ValueError("Installed APK digest mismatch")
    shell("am force-stop --user 0 " + package)
    launched = shell(f"am start --user 0 -W -n {package}/org.srx.manager.MainActivity", seconds=120)
    limit = time.monotonic() + 25
    focused = False
    while time.monotonic() < limit:
        focus = shell("dumpsys window | grep mCurrentFocus || true")
        if re.search(r"\bu0 " + re.escape(package) + r"/(?:org\.srx\.manager)?\.MainActivity\b", focus):
            focused = True
            break
        time.sleep(0.5)
    compat = re.findall(r"^\s*pageSizeCompat=(\S+)\s*$", shell("dumpsys package " + package), re.M)
    events = adb("logcat", "-d", "-T", stamp, "-s", "AppWarnings", "NativeLibraryHelper", "ActivityManager")
    output.parent.mkdir(parents=True, exist_ok=True)
    output.with_suffix(".log").write_text(f"{launched}\n{focus}\npageSizeCompat={compat}\n{events}\n", encoding="utf-8")
    bad = re.search(r"(?:Showing PageSizeMismatchDialog for package |ANR in )" + re.escape(package) + r"(?:\s|$)", events)
    if (not focused or not {"Status: ok", "LaunchState: COLD"} <= set(launched.splitlines())
            or compat != ["0"] or bad):
        raise ValueError(f"{package}: native page-size cold-start failed; see {output.with_suffix('.log')}")
    return dict(package=package, sha256=digest, page_size=16384, page_size_compat=0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact", type=Path)
    parser.add_argument("package", choices=("org.srx.manager", "org.srx.manager.debug"))
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    if args.output.exists():
        parser.error("Refusing to reuse a successful receipt")
    record = cold_start(args.artifact, args.package, args.output)
    args.output.write_text(json.dumps(record) + "\n", encoding="utf-8")
