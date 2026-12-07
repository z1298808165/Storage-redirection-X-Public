import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).resolve().parents[2] / "assets/zygisk_module/restore/srx-restore.sh"
ITEMS = ("apps/pkg.json", "global.json", "templates.json", "file_monitor_filters.json")


@unittest.skipUnless(os.name == "posix" and shutil.which("flock"), "需要 POSIX 文件系统与 flock")
class RestoreTransactionTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.config, self.stage = self.root / "config", self.root / "stage"
        for directory in (self.config, self.stage):
            (directory / "apps").mkdir(parents=True)
            for item in ITEMS:
                (directory / item).write_bytes(f"{directory.name}:{item}".encode())
        (self.config / "sentinel").write_bytes(b"keep")

    def run_restore(self, script="", stage=None):
        env = os.environ | {"PATH": str(self.root) + os.pathsep + os.environ["PATH"]}
        return subprocess.run(["sh", "-c", 'sync(){ :; };\n' + script + '\n. "$4"', "restore", str(self.config),
                               str(stage or self.stage), "restore", str(SCRIPT)], capture_output=True, env=env)

    def test_each_backup_and_publish_failure(self):
        for operation in ("cp", "mv"):
            for item in ("apps", *ITEMS[1:]):
                origins = [item] if operation == "cp" else [item, f".srx-restore/new/{item}"]
                for source in origins:
                    with self.subTest(operation=operation, source=source):
                        pos = 2 if operation == "cp" else 1
                        fault = f'{operation}() {{ [ "${pos}" != "{source}" ] || return 1; command {operation} "$@"; }}'
                        self.assertEqual(1, self.run_restore(fault).returncode)
                        for name in ITEMS:
                            self.assertEqual(f"config:{name}".encode(), (self.config/name).read_bytes())
                        self.assertEqual(b"keep", (self.config/"sentinel").read_bytes())

    def test_snapshot_owns_one_lock_and_rejects_incomplete_sources(self):
        import base64
        import fcntl
        def snapshot():
            return subprocess.run(["sh", str(SCRIPT), str(self.config), "", "snapshot"], capture_output=True)
        def contents():
            result = snapshot()
            self.assertEqual(0, result.returncode, result.stderr)
            return {name:base64.b64decode(encoded) for name, encoded in
                    (line.split("\t") for line in result.stdout.decode().splitlines())}
        self.assertEqual({name:("config:"+name).encode() for name in ITEMS}, contents())
        with (self.config/".srx-restore.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertEqual(75, snapshot().returncode)
        self.assertEqual(0, self.run_restore().returncode)
        self.assertEqual({name:("stage:"+name).encode() for name in ITEMS}, contents())
        (self.config/"templates.json").unlink()
        self.assertNotIn("templates.json", contents())
        (self.config/"templates.json").touch()
        self.assertNotEqual(0, snapshot().returncode)
        (self.config/"templates.json").unlink()
        (self.config/"templates.json").symlink_to(self.config/"missing")
        self.assertNotEqual(0, snapshot().returncode)
        (self.config/"templates.json").unlink()
        (self.config/"global.json").unlink()
        self.assertNotEqual(0, snapshot().returncode)

    def test_failed_rollback_survives_then_retries(self):
        (self.config / "templates.json").unlink()
        failed = self.run_restore('mv() { case "$1" in .srx-restore/new/file_monitor_filters.json|.srx-restore/held/global.json) return 1;; esac; command mv "$@"; }')
        self.assertEqual(74, failed.returncode, failed.stderr)
        self.assertEqual(b"config:global.json", (self.config/".srx-restore/snapshot/global.json").read_bytes())
        self.assertNotEqual(0, self.run_restore(stage=self.root/"missing").returncode)
        self.assertFalse((self.config/"templates.json").exists())
        self.assertEqual(b"config:global.json", (self.config/"global.json").read_bytes())
        success = self.run_restore()
        self.assertEqual(0, success.returncode, success.stderr)
        for name in ITEMS:
            self.assertEqual(f"stage:{name}".encode(), (self.config/name).read_bytes())
        self.assertFalse((self.config/".srx-restore").exists())

    def test_killed_publisher_is_recoverable(self):
        failed = self.run_restore('mv() { command mv "$@" || return 1; [ "$1" != .srx-restore/new/global.json ] || kill -KILL $$; }')
        self.assertNotEqual(0, failed.returncode)
        self.assertNotEqual(0, self.run_restore(stage=self.root/"missing").returncode)
        for name in ITEMS:
            self.assertEqual(f"config:{name}".encode(), (self.config/name).read_bytes())

    def test_batch_rollback_only_replaces_apps(self):
        batch = self.root/"batch"
        batch.mkdir()
        (self.config/"apps/pkg.json").chmod(0o600)
        (batch/"new.json").write_bytes(b"new")
        invoke = ["sh", "-c", 'sync(){ :; }; ' + 'mv(){ [ "$1" != .srx-restore/new/apps ] || return 1; command mv "$@"; }; . "$4"',
                  "restore", str(self.config), str(batch), "merge-apps", str(SCRIPT)]
        self.assertEqual(1, subprocess.run(invoke, capture_output=True).returncode)
        self.assertFalse((self.config/".srx-restore").exists())
        self.assertFalse((self.config/"apps/new.json").exists())
        invoke[2] = 'sync(){ :; }; . "$4"'
        self.assertEqual(0, subprocess.run(invoke, capture_output=True).returncode)
        self.assertEqual(b"new", (self.config/"apps/new.json").read_bytes())
        self.assertEqual(0o600, (self.config/"apps/pkg.json").stat().st_mode & 0o777)
        for name in ITEMS:
            self.assertEqual(f"config:{name}".encode(), (self.config/name).read_bytes())

    def test_foreign_stage_is_not_removed(self):
        for name in (".srx-restore", ".srx-restore.retired"):
            foreign = self.config/name
            foreign.mkdir()
            (foreign/"keep").write_bytes(b"foreign")
            self.assertEqual(74, self.run_restore().returncode)
            self.assertEqual(b"foreign", (foreign/"keep").read_bytes())
            (foreign/"keep").unlink()
            foreign.rmdir()

    def test_competing_restore_cannot_publish(self):
        import fcntl
        with (self.config/".srx-restore.lock").open("w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertEqual(75, self.run_restore().returncode)
        for name in ITEMS:
            self.assertEqual(f"config:{name}".encode(), (self.config/name).read_bytes())

    def test_recover_only_does_not_begin_another_restore(self):
        before = (self.config / "global.json").read_bytes()
        out = subprocess.run(["sh", str(SCRIPT), str(self.config)], capture_output=True)
        self.assertEqual(0, out.returncode, out.stderr)
        self.assertEqual(before, (self.config / "global.json").read_bytes())
        self.assertFalse((self.config / ".srx-restore").exists())

    def test_interruption_after_commit_does_not_roll_back(self):
        result = self.run_restore('sync(){ if [ -e .srx-restore/committed ]; then kill -KILL $$; fi; }')
        self.assertNotEqual(0, result.returncode)
        self.assertNotEqual(0, self.run_restore(stage=self.root/"missing").returncode)
        for name in ITEMS:
            self.assertEqual(f"stage:{name}".encode(), (self.config/name).read_bytes())

    def test_upgrade_copy_failures_leave_active_config_intact(self):
        installer = (SCRIPT.parents[1]/"customize.sh").read_text()
        functions = installer[installer.index("backup_existing_config() {"):installer.index("migrate_stats_to_persistent_dir() {")]
        for phase in ("backup", "restore", "normal"):
            module = self.root/phase
            module.mkdir()
            env = os.environ | {"ACTIVE_MODULE_DIR":str(self.root), "MODPATH":str(module), "PHASE":phase,
                                "BACKUP_CONFIG_DIR":str(module/".backup_config")}
            control = '''ui_print(){ printf '%s' "$*"; }
cp(){ case "$PHASE:$2" in backup:*/config/.|restore:*/.backup_config/.) return 1;; esac; command cp "$@"; }
backup_existing_config
restore_existing_config'''
            result = subprocess.run(["sh", "-eu", "-c", functions + control], env=env, capture_output=True)
            self.assertEqual(phase == "normal", result.returncode == 0, (phase, result.stderr))
            if phase == "backup":
                self.assertIn(b"backup copy failed status=1", result.stdout)
            elif phase == "restore":
                self.assertIn(b"restore copy failed status=1", result.stdout)
            for name in ITEMS:
                self.assertEqual(f"config:{name}".encode(), (self.config/name).read_bytes())
                if phase != "backup":
                    target = module/("config" if phase == "normal" else ".backup_config")/name
                    self.assertEqual((self.config/name).read_bytes(), target.read_bytes())

    def test_config_backup_verification_reports_first_mismatched_path(self):
        installer = (SCRIPT.parents[1]/"customize.sh").read_text()
        start = installer.index("verify_saved_config() (")
        end = installer.index("\n)\n", start) + 3
        verify = installer[start:end]
        source = self.root/"source"
        backup = self.root/"backup"
        (source/"apps").mkdir(parents=True)
        (backup/"apps").mkdir(parents=True)
        (source/"apps/pkg.json").write_bytes(b"original")
        (backup/"apps/pkg.json").write_bytes(b"partial")
        result = subprocess.run(
            ["sh", "-c", "ui_print(){ printf '%s' \"$*\"; }\n" + verify
             + '\nverify_saved_config "$1" "$2"', "verify", str(source), str(backup)],
            capture_output=True,
        )
        self.assertEqual(1, result.returncode)
        self.assertIn(b"config verification failed path=./apps/pkg.json reason=content-mismatch", result.stdout)
