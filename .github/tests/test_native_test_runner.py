import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BASH = shutil.which("bash")


@unittest.skipUnless(BASH and os.name == "posix", "需要 POSIX Bash 验证 native 测试编排")
class NativeTestRunnerTest(unittest.TestCase):
    def test_build_uses_reported_artifacts_and_rejects_incomplete_sets(self):
        for missing in ("", "srx_daemon"):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                for name in ("srx_core", "srx_daemon", "zn-runtime-fixture"):
                    (root / name).write_bytes(name.encode())
                output = root / "output"
                output.mkdir()
                (output / "srx_daemon-tests").write_bytes(b"stale")
                cargo = root / "cargo"
                cargo.write_text('''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
for name in (("srx_core", "srx_daemon") if sys.argv[1] == "test" else ("zn-runtime-fixture",)):
    if name == os.environ["SRX_NATIVE_MISSING"]:
        continue
    print(json.dumps({"reason": "compiler-artifact", "executable": str(Path(os.environ["SRX_NATIVE_BIN"]) / name),
                      "target": {"name": name}, "profile": {"test": sys.argv[1] == "test"}}))
''')
                cargo.chmod(0o755)
                compiler = root / "x86_64-linux-android29-clang"
                compiler.write_text('''#!/usr/bin/env python3
import sys
from pathlib import Path
assert ".github/tests/storage-view-fixture.c" in sys.argv
assert "-Werror" in sys.argv
Path(sys.argv[sys.argv.index("-o") + 1]).write_bytes(b"fixture")
''')
                compiler.chmod(0o755)
                result = subprocess.run(
                    [BASH, ".github/scripts/build_native_tests.sh", "x86_64-linux-android", str(output)],
                    cwd=ROOT, capture_output=True, text=True, timeout=15,
                    env={**os.environ, "PATH": f"{root}:{os.environ['PATH']}",
                         "SRX_NATIVE_BIN": str(root), "SRX_NATIVE_MISSING": missing},
                )
                self.assertEqual(not missing, result.returncode == 0, result.stdout + result.stderr)
                if missing:
                    self.assertEqual(b"stale", (output / "srx_daemon-tests").read_bytes())
                else:
                    self.assertEqual(b"fixture", (output / "storage-view-fixture").read_bytes())
                    for name in ("srx_core", "srx_daemon", "zn-runtime-fixture"):
                        target = name if name == "zn-runtime-fixture" else name + "-tests"
                        self.assertEqual(name.encode(), (output / target).read_bytes())

    def test_failures_preserve_exit_status_and_always_attempt_cleanup(self):
        source = (ROOT/".github/tests/run-android-test-flow.sh").read_text()
        start = source.index('if [[ "$(cat "$SRT_ARTIFACT_DIR/native-cleanup.txt"')
        gate = source[start:source.index("\nfi", start)+3] + '\nexit "$native_exit"'
        for fault, expected, safe, dispatched in (
            ("none", 0, True, True), ("first-push", 7, True, False), ("second-push", 7, True, False),
            ("test", 8, True, True), ("cleanup", 1, False, True), ("no-proof", 1, False, True),
            ("double", 1, False, True), ("owner-write", 1, False, False),
            ("root-before-dispatch", 1, True, False), ("save-refused", 1, True, False),
            ("wrong-boot", 1, False, False), ("reboot", 1, False, True),
            ("stale-proof", 1, False, True), ("disposable", 0, True, True),
        ):
            with self.subTest(fault=fault), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                adb = root/"adb"
                shutil.copyfile(ROOT/".github/tests/harness/native-runner-adb.py", adb)
                adb.chmod(0o755)
                stage = "mock/boot-test/stage"
                (root/"native-cleanup.txt").write_text(stage + "\n")
                env = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}", MOCK_HOME=directory,
                           ANDROID_SERIAL="mock", FAULT=fault, SRT_STAGE_ID=stage, SRT_ARTIFACT_DIR=directory,
                           SRT_DEDICATED_DEVICE="1", SRT_DISPOSABLE_DEVICE="1" if fault in ("save-refused","disposable") else "0")
                result = subprocess.run([BASH, ".github/tests/run-native-tests.sh", directory, "x86_64"],
                                        env=env, cwd=ROOT, capture_output=True, text=True, timeout=20)
                self.assertEqual(expected, result.returncode, result.stderr)
                self.assertEqual(dispatched, (root/"started").exists(), result.stderr)
                receipt = root/"native-cleanup.txt"
                self.assertEqual(safe, receipt.exists(), result.stderr)
                if safe:
                    self.assertEqual(stage, receipt.read_text().strip())
                    self.assertFalse((root/"lock").exists())
                    self.assertFalse((root/"remote").exists())
                if fault == "double":
                    status = json.loads((root/"native-status.json").read_text())
                    self.assertEqual(8, status["test_exit"])
                    self.assertTrue(status["cleanup_errors"])
                checked = subprocess.run([BASH, "-c", gate], env=env | {"native_exit":str(result.returncode)})
                self.assertEqual(expected if safe else 125, checked.returncode)


if __name__ == "__main__":
    unittest.main()
