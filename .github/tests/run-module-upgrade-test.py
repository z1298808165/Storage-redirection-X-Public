"""在专属 AvdLite 中验证指定旧包升级、禁用和重新启用，拒绝隐式下载旧包。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import shlex
import uuid
import zipfile


HERE = Path(__file__).resolve().parent


def check_archive(path, expected):
    if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise ValueError(f"模块 ZIP 摘要不符：{path}")
    with zipfile.ZipFile(path) as archive:
        for name in ("module.prop", "zygisk/x86_64.so", "bin/srx_daemon"):
            if archive.namelist().count(name) != 1 or not archive.getinfo(name).file_size:
                raise ValueError(f"模块构件缺失或不唯一：{name}")
        if "id=storage.redirect.x" not in archive.read("module.prop").decode().splitlines():
            raise ValueError("不是目标模块")


def check_copy_failures(device, archive, module, root, paths, expected):
    with zipfile.ZipFile(archive) as package:
        installer = package.read("customize.sh").decode()
    start = installer.index("backup_existing_config() {")
    funcs = installer[start:installer.index("migrate_stats_to_persistent_dir() {", start)]
    for phase in ("backup", "restore"):
        staging = f"{root}/{phase}"
        device.su(f"mkdir {staging}")
        script = f'''set -eu
MODPATH={staging}; ACTIVE_MODULE_DIR={module}; BACKUP_CONFIG_DIR=$MODPATH/.backup_config
ui_print() {{ echo "$*"; }}
cp() {{ case "{phase}:$2" in backup:"$ACTIVE_MODULE_DIR/config/."|restore:"$BACKUP_CONFIG_DIR/.") echo INJECTED_COPY >&2; return 1;; esac; command cp "$@"; }}
{funcs}
backup_existing_config
restore_existing_config'''
        try:
            device.su("sh -c " + shlex.quote(script))
        except RuntimeError as error:
            if "INJECTED_COPY" not in str(error):
                raise
            (device.output / f"{phase}-failure.txt").write_text(str(error), encoding="utf8")
        else:
            raise AssertionError(f"{phase} failure was accepted")
        if expected != {path:device.config_snapshot(path) for path in paths}:
            raise AssertionError(f"{phase} failure changed active files")
        if phase == "restore":
            for path, snapshot in expected.items():
                if device.config_snapshot(path.replace(module+"/config/", staging+"/.backup_config/", 1)) != snapshot:
                    raise AssertionError(f"Missing recoverable backup: {path}")


def installer_fault_zip(candidate, target, phase, marker):
    source_dir = {"backup":"$ACTIVE_MODULE_DIR/config/.", "restore":"$BACKUP_CONFIG_DIR/."}[phase]
    anchor = b"\nSKIPUNZIP=1\n"
    hook = ('cp() { if [ "$1" = -a ] && [ "$2" = "' + source_dir + '" ]; then ui_print '
            + shlex.quote(marker) + '; return 73; fi; command cp "$@"; }\n').encode()
    with zipfile.ZipFile(candidate) as original, zipfile.ZipFile(target, "x") as fixture:
        if original.namelist().count("customize.sh") != 1:
            raise ValueError("Expected one installer")
        fixture.comment = original.comment
        for entry in original.infolist():
            data = original.read(entry)
            if entry.filename == "customize.sh":
                if data.count(anchor) != 1: raise ValueError("Unsupported installer entry point")
                data = data.replace(anchor, anchor + hook)
            fixture.writestr(entry, data)
    return hashlib.sha256(target.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--disposable", action="store_true", required=True)
    parser.add_argument("--discard-guest-after-uninstall", action="store_true", required=True,
                        help="Use only a throwaway clone: full uninstall removes module data and statistics")
    for name in ("serial", "previous-sha256", "candidate-sha256"):
        parser.add_argument("--"+name, required=True)
    for name in ("previous", "candidate", "output"):
        parser.add_argument("--"+name, type=Path, required=True)
    args = parser.parse_args()
    for archive, digest in ((args.previous, args.previous_sha256), (args.candidate, args.candidate_sha256)):
        check_archive(archive, digest.lower())
    if args.previous_sha256.lower() == args.candidate_sha256.lower():
        parser.error("旧版和候选版必须是不同的归档")
    os.environ["ANDROID_SERIAL"] = args.serial
    args.output.mkdir(parents=True, exist_ok=False)
    tools = runpy.run_path(str(HERE/"device-preflight.py"))
    recovery = runpy.run_path(str(HERE/"run-storage-view-recovery.py"))
    device = recovery["Device"](args.serial, args.output)
    module = recovery["MODULE"]
    if device.adb("shell", "getprop ro.kernel.qemu").strip() != "1":
        parser.error("只允许一次性模拟器")
    token = uuid.uuid4().hex
    remote = f"/data/local/tmp/srx-upgrade-{token}.zip"
    lock = recovery["LOCK"]
    original = {}
    seeded_web = False
    web_marker = False
    attempted = False
    current = True
    disabled = False
    fault_root = f"/data/local/tmp/srx-upgrade-{token}"
    fault_root_owned = False
    uninstall_started = False
    fault_in_progress = False
    ksud = device.su('for tool in /data/adb/ksud /data/adb/ksu/bin/ksud; do if test -x "$tool"; then echo "$tool"; exit 0; fi; done; exit 1').strip()
    if ksud not in ("/data/adb/ksud", "/data/adb/ksu/bin/ksud"):
        raise RuntimeError("无法确认 KernelSU 安装器路径")
    def module_command(action):
        return device.su(f'cd /data/local/tmp && PATH=/data/adb/ksu/bin:/data/adb/ksu:/data/local/tmp:$PATH {ksud} module {action}', timeout=240)
    def reboot():
        old = tools["boot"]("", 60)
        device.su("sync")
        if os.getenv("SRT_UPGRADE_REBOOT_MARKER"):
            Path(os.environ["SRT_UPGRADE_REBOOT_MARKER"]).write_text(old, encoding="ascii")
        device.adb("reboot")
        identity = tools["boot"](old, 900)
        device.su(f'test "$(cat {lock}/owner)" = {token}')
        if os.getenv("SRT_UPGRADE_REBOOT_MARKER"):
            if device.adb("emu", "avd", "name").splitlines()[0] != os.environ["AVD_NAME"]:
                raise RuntimeError("重启后模拟器身份不符")
            Path(os.environ["SRT_UPGRADE_REBOOT_MARKER"]).unlink()
        device.prepare_user(0)
        app_apk = os.environ.get("APP_APK")
        if app_apk:
            paths = device.adb("shell", "pm path --user 0 " + recovery["APP"]).strip().splitlines()
            if len(paths) != 1 or not paths[0].startswith("package:/data/app/") or not paths[0].endswith("/base.apk"):
                raise RuntimeError(f"重启后测试 APK 未就绪：{paths}")
            if device.su("sha256sum " + shlex.quote(paths[0][8:])).split()[0] != hashlib.sha256(Path(app_apk).read_bytes()).hexdigest():
                raise ValueError("重启后的测试 APK 摘要不符")
        return identity
    def install(path):
        nonlocal attempted, current
        attempted, current = True, False
        device.adb("push", str(path), remote, timeout=180)
        out = module_command(f"install {remote}")
        identity = reboot()
        hashes = tools["wait_runtime"]("x86_64", path, 120)
        current = path == args.candidate
        (args.output/(path.stem+"-install.txt")).write_text(out+"\n"+identity+"\n"+hashes, encoding="utf8")
    device.su(f"mkdir {lock} && printf %s {token} > {lock}/owner")
    try:
        tools["runtime"]("x86_64", args.candidate)
        paths = [recovery["CONFIG"], recovery["GLOBAL"], module+"/config/templates.json", module+"/config/file_monitor_filters.json"]
        original = {path:device.config_snapshot(path) for path in paths}
        (args.output/"before.json").write_text(json.dumps(original), encoding="utf8")
        install(args.previous)
        device.write(paths[0], json.dumps({"users":{"0":{"enabled":True}},"future_option":token}))
        device.write(paths[2], json.dumps({"templates":[{"id":token,"name":"回归模板","config":{"users":{}}}]}))
        expected = {path:device.config_snapshot(path) for path in paths}
        device.su(f"mkdir {fault_root}")
        fault_root_owned = True
        check_copy_failures(device, args.candidate, module, fault_root, paths, expected)
        tools["runtime"]("x86_64", args.previous)
        for phase in ("backup", "restore"):
            marker = f"SRX_FIXTURE_COPY_FAILURE_{phase}_{token}"
            fault_zip = args.output/f"fault-{phase}.zip"
            digest = installer_fault_zip(args.candidate, fault_zip, phase, marker)
            device.adb("push", str(fault_zip), remote)
            if device.su(f"sha256sum {remote}").split()[0] != digest:
                raise ValueError("Uploaded fault fixture digest mismatch")
            pending = f'for entry in /data/adb/modules_update/storage.redirect.x {module}/update {module}/remove; do if test -e "$entry" || test -L "$entry"; then echo "异常的待激活条目：$entry"; exit 1; fi; done'
            fault_in_progress = True
            device.su(pending)
            try:
                output = module_command(f"install {remote}")
            except RuntimeError as failure:
                output = str(failure)
                if marker not in output: raise
            else:
                raise AssertionError(f"KernelSU accepted the {phase} fault: {output}")
            (args.output/f"install-failure-{phase}.txt").write_text(f"fixture_sha256={digest}\n" + output, encoding="utf8")
            device.su(pending)
            reboot()
            tools["wait_runtime"]("x86_64", args.previous, 120)
            if {p:device.config_snapshot(p) for p in paths} != expected:
                raise AssertionError(f"Old configuration did not survive {phase} failure and reboot")
            fault_in_progress = False
        if device.su(f"if test ! -e {module}/webroot; then mkdir {module}/webroot && echo created; fi").strip() == "created":
            seeded_web = True
        device.su(f"set -C; printf %s {token} > {module}/webroot/{token}")
        web_marker = True
        install(args.candidate)
        device.su(f"test ! -e {module}/webroot")
        if expected != {path:device.config_snapshot(path) for path in paths}:
            raise ValueError("升级改变了旧配置内容或元数据")
        device.su(f"test ! -e {module}/disable && touch {module}/disable")
        disabled = True
        reboot()
        device.su(f"test -f {module}/disable && ! pidof srx_daemon >/dev/null")
        check = device.app_write(0, token+"-disabled", token)
        recovery["validate_unredirected_io"](check)
        device.su(f"rm {module}/disable")
        disabled = False
        reboot()
        tools["wait_runtime"]("x86_64", args.candidate, 120)
        device.start(0, any_redirect=True)
        recovery["validate_io"](device.app_write(0, token+"-reenabled", token))
        uninstall_started = True
        current = False
        module_command("uninstall storage.redirect.x")
        reboot()
        device.su(f"test ! -e {module} && test ! -e /data/adb/modules_update/storage.redirect.x && ! pidof srx_daemon >/dev/null")
        recovery["validate_unredirected_io"](device.app_write(0, token+"-uninstalled", token))
    finally:
        if fault_in_progress:
            raise RuntimeError(f"Unexpected old-module or staging state; retaining lock and evidence in {args.output}")
        if disabled:
            device.su(f"rm {module}/disable")
            reboot()
            tools["wait_runtime"]("x86_64", args.candidate, 120)
        if attempted and not current and not uninstall_started:
            install(args.candidate)
        if not uninstall_started:
            for path, snapshot in original.items():
                device.restore_config(path, snapshot)
        if web_marker:
            device.su(f"rm -f {module}/webroot/{token}")
        if attempted:
            device.su(f"rm -f {remote}")
        if fault_root_owned:
            device.su(f"rm -rf {fault_root}")
        if seeded_web:
            device.su(f"test ! -d {module}/webroot || rmdir {module}/webroot")
        for path in device.owned_files:
            device.su("rm -f " + shlex.quote(path))
        device.su(f'test "$(cat {lock}/owner)" = {token} && rm {lock}/owner && rmdir {lock}')
    (args.output/"result.json").write_text(json.dumps({"previous":args.previous_sha256, "candidate":args.candidate_sha256, "final_state":"uninstalled-discard-guest", "passed":True}), encoding="utf8")


if __name__ == "__main__":
    main()
