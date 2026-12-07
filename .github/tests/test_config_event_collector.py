import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


SOURCE = Path(__file__).resolve().parents[2] / "assets/zygisk_module/service.d/config_events.sh"


@unittest.skipUnless(shutil.which("bash"), "需要 Bash")
class ConfigEventCollectorTest(unittest.TestCase):
    def test_template_copy_failure_does_not_commit_default_profile(self):
        with tempfile.TemporaryDirectory() as directory:
            script = r'''
set -eu
. "$1"
CONFIG_DIR=$2; LOGS_DIR=$2
get_auto_enable_new_apps_template_id() { echo template; }
extract_template_user_profile() { [ "$mode" != missing ] && echo '{}'; }
write_user_profile_app_config() { [ "$mode" != failure ]; }
write_default_enabled_app_config() { echo default >> "$2.tmp"; }
log() { :; }
cd "$2"
mode=failure; if write_auto_enabled_app_config test.app 0; then exit 1; fi
test ! -e 0.tmp
mode=ready; write_auto_enabled_app_config test.app 0; test ! -e 0.tmp
mode=missing; write_auto_enabled_app_config test.app 0; test "$(cat 0.tmp)" = default
'''
            subprocess.run(["bash", "-c", script, "template", str(SOURCE), directory], check=True, timeout=10)

    def test_failed_event_is_replayed_before_checkpoint(self):
        with tempfile.TemporaryDirectory() as directory:
            script = r'''
set -eu
. "$1"
LOGS_DIR=$2
PACKAGE_EVENT_LOG_FILE=$2/events
PACKAGE_EVENT_OFFSET_FILE=$2/offset
MAX_PACKAGE_EVENT_LOG_BYTES=10000; LOG_ROTATE_BACKUPS=1
ensure_log_file() { :; }; get_file_size() { wc -c < "$1"; }; rotate_log_file_if_needed() { :; }
printf 'first\nsecond\n' > "$PACKAGE_EVENT_LOG_FILE"; echo 0 > "$PACKAGE_EVENT_OFFSET_FILE"
handle_package_event_line() { printf '%s\n' "$1" >> "$LOGS_DIR/calls"; [ "$1" != second ] || [ -f "$LOGS_DIR/ready" ]; }
if process_package_event_log_delta; then exit 1; fi
test "$(cat "$PACKAGE_EVENT_OFFSET_FILE")" = 0
touch "$LOGS_DIR/ready"; process_package_event_log_delta; process_package_event_log_delta
test "$(cat "$PACKAGE_EVENT_OFFSET_FILE")" -eq "$(wc -c < "$PACKAGE_EVENT_LOG_FILE")"
'''
            subprocess.run(["bash", "-c", script, "fixture", str(SOURCE), directory], check=True, timeout=10)
            self.assertEqual((Path(directory)/"calls").read_text().splitlines(), ["first", "second", "first", "second"])

    def test_reconciles_app_config_after_global_event(self) -> None:
        for events, expected_refreshes in (
            ([".srx-restore.retired"], ["force"]),
            (["global.json"], []),
            (["global.json", "com.example.global.json", "com.example.global.json.tmp"], ["force"]),
        ):
            with self.subTest(events=events), tempfile.TemporaryDirectory() as directory:
                result = subprocess.run(
                    ["bash", "-c", r'''
                        set -eu
                        . "$1"
                        LOGS_DIR=$2
                        CONFIG_DIR=$2/config
                        APPS_CONFIG_DIR=$CONFIG_DIR/apps
                        CONFIG_STATE_FILE=$2/state
                        CONFIG_EVENT_COLLECTOR_PID_FILE=$2/pid
                        shift 2
                        events=("$@")
                        inotifyd() {
                            for name in "${events[@]}"; do
                                case "$name" in
                                    global.json|.srx-restore.retired) watch=$3 ;;
                                    *) watch=$2 ;;
                                esac
                                case "${watch##*:}" in
                                    *y*) printf 'y\t%s\t%s\n' "${watch%:*}" "$name" ;;
                                esac
                            done
                        }
                        build_config_state_file() { : > "$1"; }
                        refresh_uid_map() { printf '%s\n' "$1"; }
                        sleep() { exit 0; }
                        start_config_event_collector
                        wait "$(cat "$CONFIG_EVENT_COLLECTOR_PID_FILE")"
                    ''', "test-config-events", str(SOURCE), directory, *events],
                    capture_output=True, text=True, timeout=10, check=True,
                )
                self.assertEqual(result.stdout.splitlines(), expected_refreshes)
