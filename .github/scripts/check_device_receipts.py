"""发布门禁只接受同一提交、同一运行、同一组构件的完整设备回执。"""
import json
import os
from pathlib import Path, PurePosixPath
import re
import sys
import runpy

RECEIPT = runpy.run_path(str(Path(__file__).with_name("scenario_receipt.py")))


def check_execution(row, basic, smoke, probe, audit, build_digest):
    platform = row["platform"]
    large = platform == "37.2-16k"
    standard = large or (basic or smoke) and not probe
    extended = audit and platform == "35-4k"
    planned = {"native":"0", "numbered":"0", "extended":"0" if extended else "not_scheduled",
               "standard":"0" if standard else "not_scheduled", "page_size_gate":"0" if large else "not_scheduled"}
    identity = row["identity"]
    uuid = r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"
    if not re.fullmatch(rf"[^/\s]+/{uuid}/{uuid}", identity):
        raise ValueError("设备身份无效")
    expected_cleanup = {name:identity for name in (("native","numbered","extended") if extended else ("native","numbered"))}
    if row["stages"] != planned or row["cleanup"] != expected_cleanup:
        raise ValueError("设备阶段或清理回执不匹配")
    root = Path(__file__).resolve().parents[1]
    contracts = runpy.run_path(str(root/"tests/run-android-contracts.py"))
    planned_methods = {}
    if standard:
        expected = ["org.srx.hook.SafDocumentRowsTest#providerPublishesMatchingRows", "org.srx.manager.data.ArchivePublicationTest#cancelledExportPreservesOriginal"] if large else contracts["standard_cases"]()
        planned_methods["methods-standard.json"] = sorted(expected)
    required = set(json.loads((root/"tests/extended-steps.json").read_text(encoding="utf8")))
    if extended:
        steps = row["extended"]
        catalog = json.loads(contracts["CATALOG"].read_text(encoding="utf8"))
        for profile, key in (("inventory","INVENTORY"), ("editor","EDITOR"), ("rejection","REJECTION"),
                             ("wal-native","WAL"), ("wal-redirect","WAL")):
            planned_methods[f"extended/methods-{profile}.json"] = [contracts[key]]
        for profile, key in (("picker","PICKER"), ("mapped-preview","PREVIEW")):
            prefix = contracts[key]
            planned_methods[f"extended/methods-{profile}.json"] = sorted(prefix + method for method in catalog[prefix[:-1]])
        for enabled in (0, 1):
            for profile, key in (("item-grant","GRANT"), ("selected-photos","PHOTOS")):
                phase = f"{profile}-{enabled}"
                required.add(phase)
                planned_methods[f"extended/{phase}/methods-{profile}.json"] = [contracts[key]]
            for state in ("deny","one","selected","removed"):
                for index in (0, 1):
                    phase = f"permission-{enabled}-{state}-{index}"
                    required.add(phase)
                    if state != "one":
                        planned_methods[f"extended/{phase}/methods-permissions.json"] = [contracts["PERMISSIONS"]]
        if sorted(step["step"] for step in steps) != sorted(required) or not all(step["passed"] is True for step in steps):
            raise ValueError("扩展审计回执不完整")
    elif row["extended"]:
        raise ValueError("计划外扩展审计")
    if row["methods"] != planned_methods:
        raise ValueError("仪器方法与执行计划不匹配")
    zn = "passthrough uncached_identity mapping shared_namespace unknown_package disconnected empty_mapping read_only isolation disabled_profile reload monitor_only monitor_shared_namespace monitor_record runtime_disabled".split()
    if sorted(row["zn"]) != sorted(zn): raise ValueError("ZN 用例清单不匹配")
    if RECEIPT["digest"](row["artifacts"]) != build_digest:
        raise ValueError("设备构件与构建任务摘要不符")


def check(receipts, platforms, ids, basic, commit, run, attempt, release_sha=None, *, build_digest=None, smoke=False, probe=False, audit=False):
    seen = set()
    artifacts = None
    for row in receipts:
        platform = row["platform"]
        large = platform == "37.2-16k"
        if (platform in seen or platform not in platforms or row["commit"] != commit
                or row.get("page_bytes") != (16384 if large else 4096)
                or row["run"] != run or not (1 <= int(row["attempt"]) <= int(attempt))
                or row["scenarios"] != ([1, 2] if large else ids) or row["basic"] is not (False if large else basic)):
            raise ValueError(f"设备回执身份、范围或终态不匹配：{platform}")
        hashes = row["artifacts"]
        if not hashes or not all(re.fullmatch(r"[0-9a-f]{64}", value) for value in hashes.values()):
            raise ValueError("设备回执缺少构件摘要")
        paths = [PurePosixPath(path) for path in hashes]
        expected = ("build/test-flow/assets/*.zip", *RECEIPT["APK_PATTERNS"])
        if any(sum(path.parent == PurePosixPath(pattern).parent and path.match(pattern) for path in paths) != 1 for pattern in expected):
            raise ValueError("设备回执缺少唯一的模块或测试 APK")
        managers = {}
        if large:
            apk = next(path for path in hashes if PurePosixPath(path).parent == PurePosixPath("app/build/outputs/apk/debug") and path.endswith(".apk"))
            managers["manager"] = dict(package="org.srx.manager.debug", sha256=hashes[apk], page_size=16384, page_size_compat=0)
            if release_sha is not None:
                if not re.fullmatch(r"[0-9a-f]{64}", release_sha):
                    raise ValueError("发布 APK 摘要缺失")
                managers["release"] = managers["manager"] | dict(package="org.srx.manager", sha256=release_sha)
        if row.get("managers") != managers:
            raise ValueError("管理 APK 页大小验收回执不匹配")
        if not all("build/test-flow/native/" + binary in hashes for binary in RECEIPT["NATIVE_BINARIES"]):
            raise ValueError("设备回执缺少原生测试构件")
        if artifacts is not None and hashes != artifacts:
            raise ValueError("不同分片使用了不同构件")
        artifacts = hashes
        seen.add(platform)
        if build_digest is not None:
            check_execution(row, basic, smoke, probe, audit, build_digest)
    if seen != set(platforms):
        raise ValueError(f"设备分片缺失：{set(platforms) - seen}")


def read_receipts(root, platforms, commit, run, attempt, build_digest):
    records = []
    rejected = []
    diagnosed = set()
    folders = {p.parent for name in ("terminal.json", "scenarios.json") for p in root.rglob(name)}
    for folder in sorted(folders):
        platform = folder.name
        try:
            status = json.loads((folder / "terminal.json").read_text(encoding="utf8"))
            platform = status["platform"]
            diagnosed.add(platform)
            failed = [n for n, result in status["cases"] if result == "FAIL"]
            print(f"{platform} attempt={status['attempt']} exit={status['exit']} "
                  f"failed={failed} missing={status['missing']} stages={status['stages']} "
                  f"cleanup_verified={status['cleanup_verified']}", flush=True)
            if (platform not in platforms or status["commit"] != commit or status["run"] != run
                    or not 1 <= int(status["attempt"]) <= int(attempt)
                    or status["build_digest"] != build_digest):
                raise ValueError("terminal identity mismatch")
            if (status["exit"] != 0 or status["cleanup_verified"] is not True or failed
                    or status["missing"] or status["duplicates"] or status["unexpected"]):
                raise ValueError("unsuccessful terminal")
            row = json.loads((folder / "scenarios.json").read_text(encoding="utf8"))
            if (any(row[key] != status[key] for key in ("platform","commit","run","attempt","identity","stages","cleanup"))
                    or status["planned"] != row["scenarios"]
                    or status["cases"] != [[n, "PASS"] for n in row["scenarios"]]
                    or status["basic"] != (["PASS"] if row["basic"] else [])
                    or RECEIPT["digest"](row["artifacts"]) != build_digest):
                raise ValueError("proof mismatch")
            records.append(row)
        except (OSError, ValueError, KeyError, TypeError) as error:
            rejected.append(f"{platform} ({folder}): {error}")
    absent = set(platforms) - diagnosed
    if rejected or absent:
        raise ValueError(f"失败或不一致的终态：{rejected}；无执行记录：{sorted(absent)}")
    return records


if __name__ == "__main__":
    scope = os.environ["SRT_SCENARIOS"]
    platforms = ["35-4k", "36-4k", "37.0-4k", "37.2-16k"]
    if os.getenv("SRT_DEVICE_SMOKE") == "true":
        platforms, scope = ["35-4k", "37.2-16k"], "1"
    elif os.getenv("SRT_PROBE_REDUCED") == "true":
        platforms = ["35-4k", "37.0-4k", "37.2-16k"]
    manifest = Path(__file__).resolve().parents[1]/"tests/storage-redirect-scenarios.json"
    ids = [entry["id"] for entry in json.loads(manifest.read_text(encoding="utf8"))["scenarios"]] if scope == "all" else list(map(int, scope.split(",")))
    check(read_receipts(Path(sys.argv[1]), platforms, os.environ["GITHUB_SHA"], os.environ["GITHUB_RUN_ID"],
                        os.environ["GITHUB_RUN_ATTEMPT"], os.environ["SRT_BUILD_DIGEST"]),
          platforms, ids, scope == "all", os.environ["GITHUB_SHA"], os.environ["GITHUB_RUN_ID"], os.environ["GITHUB_RUN_ATTEMPT"],
          os.environ.get("SRT_RELEASE_SHA256", "") if os.getenv("SRT_EXPECT_RELEASE") == "true" else None,
          build_digest=os.environ["SRT_BUILD_DIGEST"], smoke=os.getenv("SRT_DEVICE_SMOKE") == "true",
          probe=bool(os.getenv("SRT_PROBE")), audit=os.getenv("SRT_DEVICE_AUDIT") == "true")
