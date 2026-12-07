"""从有界日志样本核对当前用户、进程实例与挂载完成记录。"""
import argparse
import math
import re
import shlex
import subprocess
import sys
import time
from pathlib import Path


def confirmed(line, package, pid):
    words = line.split()
    if f"pid={pid}" not in words or f"pkg={package}" not in words:
        return False
    padded = " " + " ".join(words) + " "
    return (" app mount confirmed " in padded or
            " daemon mount " in padded and "op=Reload" in words and "ok=true" in words or
            " perf companion mount " in padded and "ok=true" in words)


def probe(args):
    end = time.monotonic() + args.seconds
    selector = Path(__file__).with_name("test-app-pid.sh").read_text(encoding="utf8")
    identity = "package=" + shlex.quote(args.package) + "\npid=$(\n" + selector + "\n)\n" + """
if [ -n "$pid" ]; then
  state=$(cat "/proc/$pid/stat") && ns=$(readlink "/proc/$pid/ns/mnt") || exit 3
  set -- ${state##*) }
  printf '%s %s %s\n' "$pid" "${20}" "$ns"
fi
"""
    modes = {"su0":"su 0 sh -c", "su":"su -c", "magisk":"magisk su -c",
             "system_magisk":"/system/bin/magisk su -c", "debug_magisk":"/debug_ramdisk/magisk su -c"}
    def remote(command):
        return subprocess.check_output(
            ["adb", "-s", args.serial, "shell", modes[args.mode]+" "+shlex.quote(command)],
            timeout=max(.1, end-time.monotonic()), text=True, encoding="utf8", errors="replace")
    last = ""
    while time.monotonic() < end:
        last = remote(identity).strip()
        if last:
            match = re.fullmatch(r"([1-9]\d*) (\d+) mnt:\[\d+\]", last)
            if not match:
                raise ValueError(f"invalid process identity: {last!r}")
            pid = match[1]
            rows = remote("logcat -d -t 300 -s StorageRedirect:V SRX:V")
            if not any(confirmed(line, args.package, pid) for line in rows.splitlines()):
                rows = remote("tail -c 262144 "+shlex.quote(args.log))
            if any(confirmed(line, args.package, pid) for line in rows.splitlines()) and remote(identity).strip() == last:
                print("confirmed_pid="+pid)
                return 0
        time.sleep(min(.1, max(0, end-time.monotonic())))
    print("mount confirmation timed out: "+(last or "pid_not_found"), file=sys.stderr)
    return 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("serial", "package", "mode", "log"):
        parser.add_argument("--"+arg, required=True)
    parser.add_argument("--seconds", type=float, required=True)
    args = parser.parse_args()
    if not math.isfinite(args.seconds) or args.seconds <= 0:
        parser.error("invalid observation budget")
    try:
        sys.exit(probe(args))
    except (OSError, KeyError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(f"mount evidence collection failed: {error}")
