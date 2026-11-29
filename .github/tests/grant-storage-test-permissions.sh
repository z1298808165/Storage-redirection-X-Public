#!/system/bin/sh
set -eu

app="${1:?缺少测试应用包名}"
user="${2:-0}"
case "$user" in
  *[!0-9]*|'') echo "无效测试用户：$user" >&2; exit 1 ;;
esac
case "$app" in
  *[!a-zA-Z0-9_.]*|'') echo "无效测试应用包名：$app" >&2; exit 1 ;;
esac
sdk="$(getprop ro.build.version.sdk)"
case "$sdk" in
  *[!0-9]*|'') echo "无法读取 Android SDK 版本" >&2; exit 1 ;;
esac
# 不把 dumpsys 全量塞进变量再 `printf '%s\n' "$var" | grep`：Android 的 printf 是外部
# 程序，整段 dumpsys 作为 argv 会撞上内核单参数上限（实测报
# `/system/bin/printf: Argument list too long`，`set -e` 下脚本直接中止）。判定改为
# 现取现用的管道，逐条读取。
has_declared_permission() {
  # 不用 `grep -q`：它命中即退出会让 dumpsys 收到 SIGPIPE 并打印
  # `Failed to write while dumping service package: Broken pipe` 噪声。
  dumpsys package "$app" | grep -E "^[[:space:]]+android[.]permission[.]$1$" >/dev/null
}
permissions="READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE ACCESS_MEDIA_LOCATION"
operations="READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE READ_MEDIA_IMAGES READ_MEDIA_VIDEO READ_MEDIA_AUDIO WRITE_MEDIA_IMAGES WRITE_MEDIA_VIDEO WRITE_MEDIA_AUDIO MANAGE_EXTERNAL_STORAGE MANAGE_MEDIA"
if [ "$sdk" -ge 33 ]; then
  permissions="$permissions READ_MEDIA_IMAGES READ_MEDIA_VIDEO READ_MEDIA_AUDIO POST_NOTIFICATIONS"
fi
if [ "$sdk" -ge 34 ]; then
  permissions="$permissions READ_MEDIA_VISUAL_USER_SELECTED"
  operations="$operations READ_MEDIA_VISUAL_USER_SELECTED"
fi
if [ "$sdk" -ge 37 ]; then
  permissions="$permissions ACCESS_LOCAL_NETWORK"
fi

granted=""
for permission in $permissions; do
  # 仅授予 APK 已声明的权限，系统特权权限不通过 pm grant 强行补入。
  if has_declared_permission "$permission"; then
    pm grant --user "$user" "$app" "android.permission.$permission"
    granted="$granted $permission"
    if [ "$permission" = ACCESS_MEDIA_LOCATION ]; then
      operations="$operations ACCESS_MEDIA_LOCATION"
    fi
  fi
done
for permission in $granted; do
  if ! dumpsys package "$app" | awk -v user="$user" '
    /^[[:space:]]*User [0-9]+:/ { active = ($2 == user ":") }
    active { print }
  ' | grep -F "android.permission.$permission: granted=true" >/dev/null; then
    echo "测试权限未生效：android.permission.$permission" >&2
    exit 1
  fi
done
for operation in $operations; do
  cmd appops set --user "$user" --uid "$app" "$operation" allow
  cmd appops set --user "$user" "$app" "$operation" allow
  effective="$(cmd appops get --user "$user" "$app" "$operation")"
  # 部分平台在 uid 模式为 ignore 时**只回显** `Uid mode:` 行、不打印逐 op 行，所以不能
  # 只按 `: allow` 判定。deny/errored 一律失败；ignore 只有在应用同时持有
  # MANAGE_EXTERNAL_STORAGE（等价于全量外部存储访问）时才接受——那时这些细粒度媒体权限
  # 本就是冗余的，场景自身的写入/查询断言才是真凭据。
  if printf '%s\n' "$effective" | grep -Eq "^Uid mode: $operation: (deny|errored)([;[:space:]]|$)"; then
    echo "测试 AppOps 未生效：$operation $effective" >&2
    exit 1
  fi
  if printf '%s\n' "$effective" | grep -Eq ': allow([;[:space:]]|$)'; then
    continue
  fi
  if printf '%s\n' "$effective" | grep -Eq "^Uid mode: $operation: ignore([;[:space:]]|$)"; then
    if cmd appops get --user "$user" "$app" MANAGE_EXTERNAL_STORAGE |
      grep -Eq ': allow([;[:space:]]|$)'; then
      echo "测试 AppOps uid 模式为 ignore（已持有 MANAGE_EXTERNAL_STORAGE，按平台行为接受）：$operation" >&2
      continue
    fi
  fi
  echo "测试 AppOps 未生效：$operation $effective" >&2
  exit 1
done
printf '测试存储权限已就绪 package=%s user=%s sdk=%s\n' "$app" "$user" "$sdk"
