"""从本轮终态核对执行计划，不从子项或历史产物推断成功。"""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile


NATIVE_BINARIES = ("srx_core-tests", "srx_daemon-tests", "zn-runtime-fixture", "storage-view-fixture")
APK_PATTERNS = (
    "tests/storage-redirect-test/app/build/outputs/apk/debug/*.apk",
    "app/build/outputs/apk/debug/*.apk",
    "app/build/outputs/apk/androidTest/debug/*.apk",
    "tests/storage-redirect-test/app/build/outputs/apk/androidTest/debug/*.apk",
    "tests/storage-redirect-test/media-file-api/build/outputs/apk/androidTest/debug/*.apk",
)


def scenario_ids():
    manifest = Path(__file__).resolve().parents[1] / "tests/storage-redirect-scenarios.json"
    return [entry["id"] for entry in json.loads(manifest.read_text(encoding="utf8"))["scenarios"]]


def log_results(log):
    rows = re.findall(r"^(PASS|FAIL) \[scenario\] id=(\d+)\s*$", log, re.M)
    baseline = re.findall(r"^(PASS|FAIL) \[basic\]\s*$", log, re.M)
    return [(int(number), status) for status, number in rows], baseline


def verify(log, planned, basic):
    rows, baseline = log_results(log)
    actual = [number for number, status in rows if status == "PASS"]
    if (not planned or actual != planned or len(rows) != len(planned)
            or baseline != (["PASS"] if basic else [])):
        raise ValueError(f"场景回执与计划不一致：计划={planned}，实际={rows}，基线={baseline}")
    return actual


def artifact_hashes(archive):
    inputs = [archive]
    for name in NATIVE_BINARIES:
        path = Path("build/test-flow/native", name)
        if not path.is_file() or path.stat().st_size == 0:
            raise ValueError(f"缺少本轮原生构件：{path}")
        inputs.append(path)
    for pattern in APK_PATTERNS:
        files = sorted(path for path in Path.cwd().glob(pattern) if path.is_file())
        if len(files) != 1 or files[0].stat().st_size == 0:
            raise ValueError(f"缺少唯一的本轮构件：{pattern}")
        inputs.extend(files)
    return {path.resolve().relative_to(Path.cwd()).as_posix(): hashlib.sha256(path.read_bytes()).hexdigest() for path in inputs}


def digest(hashes):
    return hashlib.sha256(json.dumps(hashes, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def terminal_record(folder, exit_code, env):
    def read(name):
        path = folder / name
        return path.read_text(encoding="utf8", errors="replace") if path.is_file() else ""
    scope = env.get("SRT_SCENARIOS_OVERRIDE") or env.get("SRT_SCENARIOS") or "all"
    if env.get("SRT_DEVICE_SMOKE") == "true":
        scope = "1"
    if env.get("AVD_PAGE_SIZE") == "16k":
        scope = "1,2"
    catalog = scenario_ids()
    planned = catalog if scope.lower() == "all" else [int(x) for x in scope.split(",")]
    cases, baseline = log_results(read("scenarios.log"))
    stages = dict(line.split("=", 1) for line in read("device-stages.txt").splitlines() if "=" in line)
    required = ["native", "numbered"]
    if env.get("SRT_DEVICE_AUDIT") == "true":
        required.append("extended")
    cleanup = {name:read("extended/cleanup.txt" if name == "extended" else name+"-cleanup.txt").strip() for name in required}
    identity = env.get("SRT_STAGE_ID", "")
    observed = Counter(number for number, _ in cases)
    return dict(platform=env.get("ANDROID_API_LEVEL","unknown")+"-"+env.get("AVD_PAGE_SIZE","4k"),
                commit=env.get("GITHUB_SHA",""), run=env.get("GITHUB_RUN_ID","local"),
                attempt=env.get("GITHUB_RUN_ATTEMPT","1"), identity=identity,
                build_digest=env.get("SRT_BUILD_DIGEST",""), exit=exit_code, stages=stages,
                planned=planned, cases=cases, missing=[n for n in planned if n not in observed],
                duplicates=sorted(number for number, count in observed.items() if count > 1),
                unexpected=sorted(set(observed)-set(planned)),
                basic=baseline, cleanup=cleanup,
                cleanup_verified=bool(identity and all(value == identity for value in cleanup.values())))


def write_terminal(folder, exit_code):
    record = terminal_record(folder, exit_code, os.environ)
    with tempfile.NamedTemporaryFile(mode="w", dir=folder, encoding="utf8", delete=False) as f:
        json.dump(record, f, ensure_ascii=False)
        f.write("\n")
    os.replace(f.name, folder/"terminal.json")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("log", "artifact", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    for name in ("commit", "platform", "scope", "run", "attempt"):
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--page-bytes", required=True, type=int, choices=(4096, 16384))
    args = parser.parse_args()
    if args.platform.rpartition("-")[2] != {4096: "4k", 16384: "16k"}[args.page_bytes]:
        parser.error("平台身份和实际页大小不一致")
    ids = scenario_ids()
    basic = args.scope == "all"
    planned = ids if basic else [int(value) for value in args.scope.split(",")]
    if len(set(planned)) != len(planned) or not set(planned) <= set(ids):
        raise ValueError("回执的场景范围无效")
    actual = verify(args.log.read_text(encoding="utf8"), planned, basic)
    hashes = artifact_hashes(args.artifact)
    folder = args.output.parent
    stages = dict(line.split("=", 1) for line in (folder/"device-stages.txt").read_text().splitlines())
    identity = os.environ["SRT_STAGE_ID"]
    cleanup = {name:(folder/path).read_text().strip() for name,path in
               (("native","native-cleanup.txt"),("numbered","numbered-cleanup.txt"))}
    extended = []
    if stages["extended"] == "0":
        cleanup["extended"] = (folder/"extended/cleanup.txt").read_text().strip()
        extended = json.loads((folder/"extended/results.json").read_text(encoding="utf8"))
    methods = {path.relative_to(folder).as_posix(): json.loads(path.read_text(encoding="utf8"))
               for path in folder.rglob("methods-*.json")}
    native = (folder/"native.log").read_text(encoding="utf8", errors="replace")
    zn = re.findall(r"^PASS \[zn_(\w+)\]", native, re.M)
    if re.findall(r"^ZN_FIXTURE_SUMMARY passed=(\d+) failed=(\d+)$", native, re.M) != [(str(len(zn)+2), "0")]:
        raise ValueError("原生及 ZN 回执不完整")
    pages = {}
    if args.page_bytes == 16384:
        for name in ("manager", "release"):
            path = args.output.parent / (name + "-pages.json")
            if name == "manager" or path.exists():
                pages[name] = json.loads(path.read_text(encoding="utf8"))
    args.output.write_text(json.dumps(dict(commit=args.commit, platform=args.platform, run=args.run,
        page_bytes=args.page_bytes, managers=pages,
        attempt=args.attempt, artifacts=hashes,
        basic=basic, scenarios=actual, identity=identity, cleanup=cleanup, stages=stages,
        methods=methods, extended=extended, zn=zn), sort_keys=True) + "\n", encoding="utf8")


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--terminal":
        write_terminal(Path(sys.argv[2]), int(sys.argv[3]))
    elif sys.argv[1:] == ["--build-digest"]:
        archive, = Path("build/test-flow/assets").glob("*.zip")
        print(digest(artifact_hashes(archive)))
    else:
        main()
