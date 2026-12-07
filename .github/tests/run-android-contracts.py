"""只接受已安装到本轮模拟器的测试 APK，逐项核对 AndroidJUnitRunner 的回执。"""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess


ROOT = Path(__file__).resolve().parents[2]
CATALOG = Path(__file__).with_name("android-contracts.json")
INVENTORY = "org.srx.manager.data.RootInventoryInstrumentedTest#enumeratesAndResolvesOnlyTheRequestedUser"
REJECTION = "me.fakerqu.test.storageredirect.MediaBindingLifecycleTest#rejectedBindingLeavesNoItemOrNotification"
PREVIEW = "me.fakerqu.test.storageredirect.MediaPreviewTest#"
WAL = "me.fakerqu.test.storageredirect.WalViewTest#peerSeesOnlyCommittedRowsAcrossViews"
PERMISSIONS = "me.fakerqu.mediafileapi.RestrictedMediaTest#foreignImageUsesTheCurrentReadGrant"
PHOTOS = "me.fakerqu.mediafileapi.SelectedPhotosTest#grantsOnlyTheSelectedAlbumItem"
PICKER = "me.fakerqu.test.storageredirect.PickerFlowTest#"
EDITOR = "org.srx.manager.data.ManagerProfileFlowTest#staleEditorDoesNotReplaceTheOtherUser"
GRANT = "me.fakerqu.test.storageredirect.SelectedItemGrantTest#ownerChangesOnlyTheNamedItemGrant"
APP = "me.fakerqu.test.storageredirect"
API = "me.fakerqu.mediafileapi.test"
MANAGER = "org.srx.manager.debug"


def verdict(report, expected):
    finished = []
    failures = []
    fields = {}
    for line in report.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            name, _, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            fields[name] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            status = int(line.partition(": ")[2])
            if status <= 0:
                if status or not {"class", "test"} <= fields.keys():
                    failures.append(f"用例失败、跳过或缺少身份：{fields}，状态={status}")
                if {"class", "test"} <= fields.keys():
                    finished.append(fields["class"] + "#" + fields["test"])
            fields = {}
    if Counter(finished) != Counter(expected) or report.splitlines()[-1:] != ["INSTRUMENTATION_CODE: -1"]:
        failures.append(f"设备用例清单不符：预期={expected}，实际={finished}")
    if failures:
        raise ValueError("\n".join(failures))
    return finished


def standard_cases():
    return [name + "#" + method for name, methods in json.loads(CATALOG.read_text()).items()
            for method in methods if name + "#" + method not in (INVENTORY, REJECTION, WAL, PERMISSIONS, EDITOR, GRANT, PHOTOS)
            and not (name + "#" + method).startswith(PICKER)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--profile", choices=("standard", "inventory", "rejection", "mapped-preview", "wal-native", "wal-redirect", "permissions", "picker", "editor", "item-grant", "selected-photos"), default="standard")
    parser.add_argument("--fixture-name")
    parser.add_argument("--foreign-uri")
    parser.add_argument("--sibling-uri")
    parser.add_argument("--expected-digest")
    parser.add_argument("--expected-read", choices=("true", "false"))
    parser.add_argument("--secondary-user", type=int)
    parser.add_argument("--secondary-only")
    parser.add_argument("--owner-only")
    parser.add_argument("--rejected-name")
    parser.add_argument("--method", action="append", help="只运行指定的标准用例，不生成全量回执")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    serial = os.environ.get("ANDROID_SERIAL", "")
    if not serial:
        parser.error("必须显式指定 ANDROID_SERIAL")
    def adb(*arguments, timeout=120):
        return subprocess.check_output(["adb", "-s", serial, *map(str, arguments)], text=True, timeout=timeout).strip()
    if adb("shell", "getprop ro.kernel.qemu") != "1":
        parser.error("测试契约只在隔离模拟器上运行")
    all_cases = [name + "#" + method for name, methods in json.loads(CATALOG.read_text()).items() for method in methods]
    extras = []
    if args.profile == "standard":
        cases = standard_cases()
        if args.method:
            if len(set(args.method)) != len(args.method) or not set(args.method) <= set(cases):
                parser.error("标准用例名称重复或不在清单内")
            cases = args.method
    elif args.profile == "selected-photos":
        if not args.fixture_name: parser.error("Missing fixture album")
        cases, extras = [PHOTOS], ["-e", "fixtureAlbum", args.fixture_name]
    elif args.profile == "inventory":
        if not (args.secondary_user and args.secondary_user > 0 and args.secondary_only and args.owner_only and args.owner_only != args.secondary_only):
            parser.error("需要已准备的次用户和两个独占包")
        cases = [INVENTORY]
        extras = ["-e", "secondaryUser", str(args.secondary_user), "-e", "secondaryOnly", args.secondary_only, "-e", "ownerOnly", args.owner_only]
    elif args.profile == "rejection":
        if not args.rejected_name:
            parser.error("需要设备已配置的拒绝夹具文件名")
        cases = [REJECTION]
        extras = ["-e", "srxRejectedName", args.rejected_name]
    elif args.profile == "editor":
        if not args.secondary_user or args.secondary_user <= 0 or not args.fixture_name:
            parser.error("配置编辑需要次用户")
        cases = [EDITOR]
        extras = ["-e", "secondaryUser", str(args.secondary_user), "-e", "auditTemplate", args.fixture_name]
    elif args.profile == "picker":
        cases = [case for case in all_cases if case.startswith(PICKER)]
    elif args.profile == "item-grant":
        if not all((args.foreign_uri, args.sibling_uri, args.fixture_name)) or args.foreign_uri == args.sibling_uri:
            parser.error("逐项授权缺少本轮 URI、文件名或操作")
        cases = [GRANT]
        extras = ["-e", "foreignUri", args.foreign_uri, "-e", "siblingUri", args.sibling_uri, "-e", "fixtureName", args.fixture_name]
    elif args.profile == "permissions":
        if not args.foreign_uri or not args.expected_read or not args.expected_digest:
            parser.error("权限对照需要其他应用的媒体 URI、预期摘要和授权状态")
        cases = [PERMISSIONS]
        extras = ["-e", "foreignUri", args.foreign_uri, "-e", "expectedRead", args.expected_read, "-e", "expectedDigest", args.expected_digest]
    elif args.profile.startswith("wal-"):
        cases = [WAL]
        extras = ["-e", "distinctViews", str(args.profile == "wal-redirect").lower()]
    else:
        cases = [case for case in all_cases if case.startswith(PREVIEW)]
        extras = ["-e", "mappedPreview", "true"]
    def install(folder):
        files = list((ROOT / folder).glob("*.apk"))
        if len(files) != 1:
            raise RuntimeError(f"测试 APK 不唯一：{folder}")
        expected_hash = hashlib.sha256(files[0].read_bytes()).hexdigest()
        base = {"app/build/outputs/apk/debug": MANAGER, "app/build/outputs/apk/androidTest/debug": MANAGER+".test",
                "tests/storage-redirect-test/app/build/outputs/apk/debug": APP,
                "tests/storage-redirect-test/app/build/outputs/apk/androidTest/debug": APP+".test",
                "tests/storage-redirect-test/media-file-api/build/outputs/apk/androidTest/debug": API}[folder]
        def matches():
            try:
                paths = adb("shell", "pm path --user 0 " + base).splitlines()
            except subprocess.CalledProcessError:
                return False
            if len(paths) != 1 or not re.fullmatch(r"package:/data/app/[^\s]+/base\.apk", paths[0]):
                return False
            return adb("shell", "sha256sum " + shlex.quote(paths[0][8:])).partition(" ")[0] == expected_hash
        if matches():
            return
        if args.profile in ("permissions", "selected-photos"):
            raise RuntimeError("权限用例不能在取证前重新安装被测包")
        if adb("install", "--user", "0", "-r", "-t", files[0]).splitlines()[-1:] != ["Success"] or not matches():
            raise RuntimeError(f"测试 APK 不唯一或安装失败：{folder}")
    groups = [(MANAGER+".test", "org.srx.", ["app/build/outputs/apk/debug", "app/build/outputs/apk/androidTest/debug"]),
              (APP+".test", APP+".", ["tests/storage-redirect-test/app/build/outputs/apk/debug", "tests/storage-redirect-test/app/build/outputs/apk/androidTest/debug"]),
              (API, "me.fakerqu.mediafileapi.", ["tests/storage-redirect-test/media-file-api/build/outputs/apk/androidTest/debug"])]
    if args.method and args.profile != "standard":
        parser.error("显式方法只适用于标准用例")
    failures = []
    finished = []
    for package, prefix, folders in groups:
        expected = [case for case in cases if case.startswith(prefix)]
        if not expected:
            continue
        log = args.output / f"instrumentation-{args.profile}-{package}.txt"
        try:
            for folder in folders:
                install(folder)
            runner = package + "/androidx.test.runner.AndroidJUnitRunner"
            registered = adb("shell", "pm list instrumentation").splitlines()
            if not any(row.startswith("instrumentation:" + runner + " ") for row in registered):
                raise ValueError(f"测试运行器未注册：{runner}")
            command = ["am", "instrument", "--user", "0", "-w", "-r", *extras, "-e", "class", ",".join(expected), runner]
            with log.open("w", encoding="utf8") as stream:
                subprocess.run(["adb", "-s", serial, "shell", shlex.join(command)], stdout=stream, stderr=subprocess.STDOUT, check=True, timeout=360)
            finished.extend(verdict(log.read_text(encoding="utf8").strip(), expected))
        except (OSError, subprocess.SubprocessError, ValueError, RuntimeError) as error:
            failures.append(f"{package}: {error}")
    if failures:
        raise SystemExit("\n".join(failures))
    (args.output / f"methods-{args.profile}.json").write_text(json.dumps(sorted(finished)), encoding="utf8")
    print(f"仪器测试通过：{args.profile}，用例数={len(cases)}")


if __name__ == "__main__":
    main()
