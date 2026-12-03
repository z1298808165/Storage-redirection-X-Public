#!/system/bin/sh

MODDIR=${0%/*}

LOGS_DIR="$MODDIR/logs"
FILE_MONITOR_LOG_FILE="$LOGS_DIR/file_monitor.log"
PACKAGE_EVENT_LOG_FILE="$LOGS_DIR/package_events.log"
RECENT_SOURCE_HINT_FILE="$LOGS_DIR/.recent_source_hint"
RECENT_PATH_CALLER_HINT_FILE="$LOGS_DIR/.recent_path_caller_hint"
MAX_PACKAGE_EVENT_LOG_BYTES=524288
LOG_ROTATE_BACKUPS=2
MONITOR_COLLECTOR_PID_FILE="$LOGS_DIR/.monitor_collector.pid"
CONFIG_EVENT_COLLECTOR_PID_FILE="$LOGS_DIR/.config_event_collector.pid"
PACKAGE_EVENT_COLLECTOR_PID_FILE="$LOGS_DIR/.package_event_collector.pid"
CONFIG_STATE_FILE="$LOGS_DIR/.config_apps_state"
PACKAGE_EVENT_OFFSET_FILE="$LOGS_DIR/.package_events.offset"
PACKAGE_EVENT_RECEIVER_READY_FILE="$LOGS_DIR/.package_event_receiver_ready"
UID_MAP_LAST_REFRESH_FILE="$LOGS_DIR/.uid_map_last_refresh"
CONFIG_DIR="$MODDIR/config"
AUTO_NEW_APPS_BASELINE_FILE="$CONFIG_DIR/auto_new_apps_baseline"
SYSTEM_WRITER_UIDS_FILE="$CONFIG_DIR/system_writer_uids.list"
APPS_CONFIG_DIR="$CONFIG_DIR/apps"
BOOT_PENDING_FILE="$MODDIR/.boot_pending"
BOOT_OK_FILE="$MODDIR/.boot_ok"
BOOT_FAIL_COUNT_FILE="$MODDIR/.boot_fail_count"
RUNTIME_DISABLE_FILE="$MODDIR/.runtime_disabled"
MEDIA_HOOK_DEFERRED_FILE="$LOGS_DIR/.media_hook_deferred"

if [ -f "$RUNTIME_DISABLE_FILE" ]; then
  log -p i -t Boot "srx runtime disabled; skip service startup"
  exit 0
fi

mkdir -p "$LOGS_DIR"
chmod 755 "$LOGS_DIR"
touch "$PACKAGE_EVENT_LOG_FILE"
chmod 666 "$PACKAGE_EVENT_LOG_FILE" 2>/dev/null
touch "$RECENT_SOURCE_HINT_FILE" "$RECENT_PATH_CALLER_HINT_FILE"
chmod 666 "$RECENT_SOURCE_HINT_FILE" "$RECENT_PATH_CALLER_HINT_FILE" 2>/dev/null

mkdir -p "$CONFIG_DIR/apps"
chmod 755 "$CONFIG_DIR" "$CONFIG_DIR/apps" 2>/dev/null
find "$CONFIG_DIR" -type f -name '*.json' -exec chmod 644 {} \; 2>/dev/null
if command -v chcon >/dev/null 2>&1; then
  chcon -R u:object_r:shell_data_file:s0 "$CONFIG_DIR" 2>/dev/null
fi

start_srx_daemon() {
  daemon_bin="$MODDIR/bin/srx_daemon"
  daemon_pid_file="$LOGS_DIR/.srx_daemon.pid"
  if [ ! -x "$daemon_bin" ]; then
    log -p w -t Boot "srx daemon missing: $daemon_bin"
    return 0
  fi

  if [ -r "$daemon_pid_file" ]; then
    old_pid=$(cat "$daemon_pid_file" 2>/dev/null)
    if [ -n "$old_pid" ] && daemon_process_matches "$old_pid"; then
      log -p i -t Boot "srx daemon already running pid=$old_pid"
      return 0
    fi
  fi

  for running_pid in $(pidof srx_daemon 2>/dev/null); do
    if daemon_process_matches "$running_pid"; then
      printf '%s\n' "$running_pid" > "$daemon_pid_file"
      chmod 600 "$daemon_pid_file" 2>/dev/null
      log -p i -t Boot "srx daemon pid file repaired pid=$running_pid"
      return 0
    fi
  done

  "$daemon_bin" >/dev/null 2>&1 &
  daemon_pid=$!
  echo "$daemon_pid" > "$daemon_pid_file"
  chmod 600 "$daemon_pid_file" 2>/dev/null
  log -p i -t Boot "srx daemon started pid=$daemon_pid"
}

daemon_process_matches() {
  pid="$1"
  [ -n "$pid" ] || return 1
  kill -0 "$pid" 2>/dev/null || return 1
  # 僵尸进程同样能被 kill -0 命中、comm 也还是 srx_daemon，但它的父进程没回收它：
  # 把它当作「在运行」会让 start_srx_daemon 永远跳过启动，模块再也起不来
  # （真机 2026-12-03 复现：守护进程被杀死后僵尸挂在 zygisk companion 下）。
  if grep -q "^State:.*Z" "/proc/$pid/status" 2>/dev/null; then
    return 1
  fi
  # 按 comm 而不是 exe 判定：daemon 的宿主会话（srx_fuse_host）与 scoped FUSE
  # 子进程（srx_fuse）都由 daemon fork 而来、exe 同样是 srx_daemon，只有 comm
  # 被 prctl 改过。若按 exe 判断，daemon 主进程崩溃后这些孤儿子进程会让存活检测
  # 误判为「还在运行」，pid 文件修复失效，新应用只能走 scoped。
  [ "$(cat "/proc/$pid/comm" 2>/dev/null)" = "srx_daemon" ]
}

# daemon 的崩溃自动重启由 daemon 自守护看门狗承担（pidfd 事件驱动，空闲零唤醒、
# 退出即时感知），见 src/daemon_watchdog.rs；本脚本不再运行周期性 pidof 轮询。


start_srx_daemon

SERVICE_DIR="$MODDIR/service.d"
RUNNING_LOG_FILE="$LOGS_DIR/running.log"
MEDIA_STATE_LOG_FILE="$LOGS_DIR/media_provider_state.log"
APP_STATUS_LOG_FILE="$LOGS_DIR/app_status.log"
MAX_MEDIA_STATE_LOG_BYTES=10485760
MAX_APP_STATUS_LOG_BYTES=10485760
RUNNING_COLLECTOR_PID_FILE="$LOGS_DIR/.running_collector.pid"
MEDIA_STATE_COLLECTOR_PID_FILE="$LOGS_DIR/.media_state_collector.pid"
APP_STATUS_COLLECTOR_PID_FILE="$LOGS_DIR/.app_status_collector.pid"
APP_STATUS_SNAPSHOT_PID_FILE="$LOGS_DIR/.app_status_snapshot.pid"
STATS_COLLECTOR_PID_FILE="$LOGS_DIR/.stats_collector.pid"
APP_ERROR_RING_PID_FILE="$LOGS_DIR/.app_error_ring.pid"
APP_ERROR_RING_LOG_FILE="$LOGS_DIR/app-errors.log"
# daemon 进程内接管 crash 环形采集后写下的标记（见 src/app_error_ring.rs）；
# 存在时不再启动外部 logcat 采集器，避免同一份 ring 被两个写者重复写入。
APP_ERROR_RING_INPROC_MARKER="$LOGS_DIR/.app_error_ring_inproc"
# 主缓冲「按需窗口采集」的产物与状态（见 debug_collectors.sh）。
APP_ERROR_WINDOW_PID_FILE="$LOGS_DIR/.app_error_window.pid"
APP_ERROR_WINDOW_LOG_FILE="$LOGS_DIR/app-errors-window.log"
# 应用错误 ring 的过滤器版本。改动过滤器语义时必须改这个值，下一次启动会清掉
# 旧过滤器攒下的 ring（内容口径不同，混在一起无法判读）。v1 = `*:E` 全量（噪声）；
# v2 = 白名单 + `*:S` 默认静音。
APP_ERROR_RING_FILTER_VERSION="v2-whitelist"
COLLECTOR_STATUS_LOG_FILE="$LOGS_DIR/collector_status.log"
DEBUG_COLLECTORS_STATE_FILE="$LOGS_DIR/.debug_collectors_state"
MEDIA_STATE_LAST_PID_FILE="$LOGS_DIR/.media_state_last_pid"
MEDIA_STATE_DETAIL_TS_FILE="$LOGS_DIR/.media_state_detail_ts"
SERVICE_PARTS="common.sh log_collectors.sh config_events.sh media_state.sh app_status.sh debug_collectors.sh boot.sh"

for service_name in $SERVICE_PARTS; do
  service_part="$SERVICE_DIR/$service_name"
  if [ ! -r "$service_part" ]; then
    log -p e -t Boot "missing service part: $service_part"
    exit 1
  fi
  . "$service_part"
done

boot_guard_wait &
