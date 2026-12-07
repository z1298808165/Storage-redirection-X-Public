#!/system/bin/sh

SKIPUNZIP=1

MODULE_ID="storage.redirect.x"
ACTIVE_MODULE_DIR="/data/adb/modules/$MODULE_ID"
BACKUP_CONFIG_DIR="$MODPATH/.backup_config"
LEGACY_MODULE_IDS="storage_redirect_x"

ui_print "-- Storage Redirect X"

print_progress() {
  ui_print "-- [$1%] $2"
}

safe_cleanup_modpath() {
  [ "$MODPATH" != "$ACTIVE_MODULE_DIR" ] || return 0
  case "$MODPATH" in
    /data/adb/modules/*)
      rm -rf "$MODPATH"
      ;;
    *)
      ui_print "-- warn: skip unsafe cleanup path=$MODPATH"
      ;;
  esac
}

backup_existing_config() {
  if [ "$ACTIVE_MODULE_DIR" = "$MODPATH" ]; then
    [ ! -d "$MODPATH/config" ] || { ui_print "无法保护原地升级的活动配置，安装已停止"; exit 1; }
    return 0
  fi

  if [ ! -d "$ACTIVE_MODULE_DIR/config" ]; then
    return 0
  fi

  exec 8>"$ACTIVE_MODULE_DIR/config/.srx-restore.lock" || fail_staged_upgrade
  flock -n 0 <&8 || { ui_print "无法获得活动配置锁，安装已停止"; fail_staged_upgrade; }
  [ ! -e "$ACTIVE_MODULE_DIR/config/.srx-restore" ] || { ui_print "旧配置需要先完成恢复，安装已停止"; fail_staged_upgrade; }

  ui_print "-- backup existing config"
  [ ! -e "$BACKUP_CONFIG_DIR" ] && [ ! -L "$BACKUP_CONFIG_DIR" ] && mkdir "$BACKUP_CONFIG_DIR" || { ui_print "已有或无法创建升级备份，保留现场并停止安装"; fail_staged_upgrade; }

  cp -a "$ACTIVE_MODULE_DIR/config/." "$BACKUP_CONFIG_DIR/" || {
    ui_print "backup copy failed status=$?"
    fail_staged_upgrade
  }
  if ! verify_saved_config "$ACTIVE_MODULE_DIR/config" "$BACKUP_CONFIG_DIR"; then
    ui_print "无法完整备份配置，保留活动模块并停止安装"
    fail_staged_upgrade
  fi
}

fail_staged_upgrade() {
  if [ "$MODPATH" = /data/adb/modules_update/storage.redirect.x ] &&
     [ "$(readlink -f "$MODPATH")" = "$MODPATH" ] && [ ! "$MODPATH" -ef "$ACTIVE_MODULE_DIR" ]; then
    failed_dir=$(mktemp -d /data/adb/srx-failed-upgrade.XXXXXXXX) || exit 1
    chmod 700 "$failed_dir" && mv "$MODPATH" "$failed_dir/staged" || exit 1
    ui_print "已隔离失败的升级暂存目录：$failed_dir/staged"
  fi
  exit 1
}

verify_saved_config() (
  src=$1 dst=$2
  rel=${3:-.}
  verify_error() { ui_print "config verification failed path=$rel reason=$1"; exit 1; }
  [ ! -L "$src" ] && [ ! -L "$dst" ] || verify_error symlink
  if [ -f "$src" ]; then
    [ -f "$dst" ] || verify_error destination-not-file
    old=$(sha256sum < "$src") || verify_error source-read
    new=$(sha256sum < "$dst") || verify_error destination-read
    [ "$old" = "$new" ] || verify_error content-mismatch
  else
    [ -d "$src" ] || verify_error source-not-directory
    [ -d "$dst" ] || verify_error destination-not-directory
    for child in "$src"/* "$src"/.[!.]* "$src"/..?*; do
      [ -e "$child" ] || [ -L "$child" ] || continue
      verify_saved_config "$child" "$dst/${child##*/}" "$rel/${child##*/}" || return 1
    done
  fi
)

restore_existing_config() {
  if [ ! -d "$BACKUP_CONFIG_DIR" ]; then
    return 0
  fi

  ui_print "-- restore config"
  mkdir -p "$MODPATH/config"

  cp -a "$BACKUP_CONFIG_DIR/." "$MODPATH/config/" || {
    ui_print "restore copy failed status=$?"
    fail_staged_upgrade
  }
  if ! verify_saved_config "$BACKUP_CONFIG_DIR" "$MODPATH/config"; then
    ui_print "配置还原失败，保留备份并停止安装"
    fail_staged_upgrade
  fi

  rm -rf "$BACKUP_CONFIG_DIR"
}

# 一次性迁移：旧版本把 stats 存在模块目录内，新版本改到持久目录。
# 升级时若持久目录还没有 stats 但旧模块目录里有，把它迁移过去。
# 迁移完成后旧文件保留，让旧 daemon 继续正常写入，重启后由新 daemon 接管。
migrate_stats_to_persistent_dir() {
  stats_dir="/data/adb/storage.redirect.x"
  old_stats="$ACTIVE_MODULE_DIR/stats"
  new_stats="$stats_dir/stats"

  if [ -f "$new_stats" ]; then
    return 0
  fi

  if [ ! -f "$old_stats" ]; then
    return 0
  fi

  ui_print "-- migrate stats to persistent dir"
  mkdir -p "$stats_dir" 2>/dev/null
  if ! cp -f "$old_stats" "$new_stats" 2>/dev/null; then
    ui_print "-- warn: stats migration failed, counter will restart from 0"
  fi
}


print_progress 10 "prepare module"
backup_existing_config
migrate_stats_to_persistent_dir

# 解压文件
print_progress 20 "extract module files"
unzip -o "$ZIPFILE" -d "$MODPATH" >&2 || exit 1
# 覆盖安装时，旧版管理页面可能仍在模块目录里。
if ! rm -rf "${MODPATH:?}/webroot"; then
  ui_print "error: cannot remove legacy webroot"
  exit 1
fi

for required_file in module.prop post-fs-data.sh service.sh sepolicy.rule LICENSE COPYING; do
  if [ ! -s "$MODPATH/$required_file" ]; then
    ui_print "error: extracted file is empty or missing: $required_file"
    safe_cleanup_modpath
    exit 1
  fi
done

# 获取设备架构
ARCH=$(getprop ro.product.cpu.abi 2>/dev/null)
if [ -z "$ARCH" ]; then
  ABILIST64=$(getprop ro.product.cpu.abilist64 2>/dev/null)
  if [ -n "$ABILIST64" ]; then
    ARCH=$(echo "$ABILIST64" | awk -F',' '{print $1}')
  else
    ABILIST=$(getprop ro.product.cpu.abilist 2>/dev/null)
    if [ -n "$ABILIST" ]; then
      ARCH=$(echo "$ABILIST" | awk -F',' '{print $1}')
    else
      ARCH=$(uname -m)
    fi
  fi
fi

print_progress 30 "detect architecture"

case "$ARCH" in
    arm64-v8a|aarch64)
        PRIMARY_ARCH="arm64-v8a"
        KEEP_ARCHES="arm64-v8a"
        ;;
    x86_64|x86-64)
        PRIMARY_ARCH="x86_64"
        KEEP_ARCHES="x86_64"
        ;;
    *)
        ui_print "-- unsupported arch=$ARCH"
        exit 1
        ;;
esac

contains_abi() {
  target="$1"
  for abi in $KEEP_ARCHES; do
    if [ "$abi" = "$target" ]; then
      return 0
    fi
  done
  return 1
}

verify_abi() {
  abi="$1"
  so_file="$MODPATH/zygisk/$abi.so"
  sha256_file="$MODPATH/zygisk/$abi.so.sha256"

  if [ ! -f "$so_file" ]; then
    if [ "$abi" = "$PRIMARY_ARCH" ]; then
      ui_print "error: missing $abi lib path=$so_file"
      safe_cleanup_modpath
      exit 1
    fi
    return 0
  fi

  if [ -f "$sha256_file" ]; then
    ui_print "-- verify $abi lib"
    expected_sha256=$(cat "$sha256_file")
    actual_sha256=$(sha256sum "$so_file" 2>/dev/null | awk '{print $1}')
    if [ -z "$actual_sha256" ] && command -v toybox >/dev/null 2>&1; then
      actual_sha256=$(toybox sha256sum "$so_file" 2>/dev/null | awk '{print $1}')
    fi

    if [ -z "$actual_sha256" ]; then
      ui_print "error: cannot compute $abi sha256"
      safe_cleanup_modpath
      exit 1
    fi

    if [ "$expected_sha256" != "$actual_sha256" ]; then
      ui_print "error: $abi sha256 mismatch"
      ui_print "expect=$expected_sha256"
      ui_print "actual=$actual_sha256"
      safe_cleanup_modpath
      exit 1
    fi

    ui_print "-- ok: $abi verified"
    rm -f "$sha256_file"
  else
    ui_print "-- warn: missing $abi sha256, skip verify"
  fi
}

print_progress 40 "verify native libraries"
for abi in $KEEP_ARCHES; do
  verify_abi "$abi"
done

print_progress 50 "prune unused libraries"
for so_file in "$MODPATH"/zygisk/*.so; do
  if [ -f "$so_file" ]; then
    abi=$(basename "$so_file" .so)
    if ! contains_abi "$abi"; then
      rm -f "$so_file" "$so_file.sha256"
    fi
  fi
done

print_progress 60 "restore config"
restore_existing_config

# 设置权限
print_progress 70 "set permissions"
set_perm_recursive $MODPATH 0 0 0755 0644
if [ -d "$MODPATH/zygisk" ]; then
  set_perm_recursive $MODPATH/zygisk 0 0 0755 0644
fi
if [ -d "$MODPATH/bin" ]; then
  set_perm_recursive $MODPATH/bin 0 0 0755 0755
  [ -f "$MODPATH/bin/srxctl" ] && chmod 755 "$MODPATH/bin/srxctl"
fi

# Magisk/KernelSU 启动脚本需要可执行权限
if [ -f "$MODPATH/post-fs-data.sh" ]; then
  chmod 755 "$MODPATH/post-fs-data.sh"
fi
if [ -f "$MODPATH/service.sh" ]; then
  chmod 755 "$MODPATH/service.sh"
fi

# 创建配置目录结构
print_progress 80 "create config dir"
mkdir -p "$MODPATH/config/apps"
chmod 755 "$MODPATH/config"
chmod 755 "$MODPATH/config/apps"
find "$MODPATH/config" -type f -name '*.json' -exec chmod 644 {} \; 2>/dev/null
if command -v chcon >/dev/null 2>&1; then
  chcon -R u:object_r:shell_data_file:s0 "$MODPATH/config" 2>/dev/null
fi

# 如果全局配置不存在，创建默认全局配置
if [ ! -f "$MODPATH/config/global.json" ]; then
    ui_print "-- create default global config"
    cat > "$MODPATH/config/global.json" << 'EOF'
{
  "file_monitor_enabled": true,
  "fuse_fix_enabled": true,
  "verbose_logging_enabled": false,
  "auto_enable_redirect_for_new_apps": false,
  "auto_enable_new_apps_template_id": "",
  "app_config_auto_save": false
}
EOF
    chmod 644 "$MODPATH/config/global.json"
fi
chmod 644 "$MODPATH/config/global.json" 2>/dev/null

# 如果文件监视过滤配置不存在，创建默认过滤配置
if [ ! -f "$MODPATH/config/file_monitor_filters.json" ]; then
    ui_print "-- create default file monitor filters"
    cat > "$MODPATH/config/file_monitor_filters.json" << 'EOF'
{
  "excluded_paths": [
    "Android/data"
  ],
  "excluded_operations": [
    "attrib*",
    "chmod*",
    "delete*",
    "fchmod*",
    "ftruncate*",
    "futimens*",
    "link*",
    "open*:read",
    "open:read",
    "provider_open:read",
    "rename*",
    "rmdir*",
    "symlink*",
    "truncate*",
    "unlink*",
    "utimens*"
  ]
}
EOF
    chmod 644 "$MODPATH/config/file_monitor_filters.json"
fi
chmod 644 "$MODPATH/config/file_monitor_filters.json" 2>/dev/null

# 创建日志目录和文件（供日志采集器落盘）
print_progress 90 "create logs dir"
mkdir -p "$MODPATH/logs"
chmod 777 "$MODPATH/logs"
touch "$MODPATH/logs/running.log"
touch "$MODPATH/logs/file_monitor.log"
touch "$MODPATH/logs/package_events.log"
touch "$MODPATH/logs/.recent_source_hint"
touch "$MODPATH/logs/.recent_path_caller_hint"
touch "$MODPATH/logs/.package_event_receiver_ready"
touch "$MODPATH/logs/media_provider_state.log"
touch "$MODPATH/logs/app_status.log"
chmod 666 "$MODPATH/logs/running.log"
chmod 666 "$MODPATH/logs/file_monitor.log"
chmod 666 "$MODPATH/logs/package_events.log"
chmod 666 "$MODPATH/logs/.recent_source_hint"
chmod 666 "$MODPATH/logs/.recent_path_caller_hint"
chmod 666 "$MODPATH/logs/.package_event_receiver_ready"
chmod 666 "$MODPATH/logs/media_provider_state.log"
chmod 666 "$MODPATH/logs/app_status.log"

# 清理旧模块 ID 残留，防止 ZygiskNext 同时加载多份 so
for legacy_id in $LEGACY_MODULE_IDS; do
  legacy_dir="/data/adb/modules/$legacy_id"
  if [ -d "$legacy_dir" ]; then
    ui_print "-- remove legacy module id=$legacy_id"
    rm -rf "$legacy_dir"
  fi
done

print_progress 100 "install done"
ui_print "-- config=$MODPATH/config"
ui_print "-- logs=$MODPATH/logs"
ui_print "-- reboot required"
