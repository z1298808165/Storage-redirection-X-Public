#!/system/bin/sh
set -eu

app="${1:?缺少测试应用包名}"
user="${2:-0}"
mode="${3:-check}"
case "$mode" in check) ;; disposable) [ "$(getprop ro.kernel.qemu)" = 1 ] || exit 1 ;; *) exit 2 ;; esac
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
    if [ "$mode" = disposable ]; then
      pm grant --user "$user" "$app" "android.permission.$permission"
    fi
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
# 已持有 MANAGE_EXTERNAL_STORAGE（全量外部存储访问）时，平台会把旧存储权限的 uid 模式
# 钉成 ignore（SDK 33+ 常见）：这两个 op 对实际访问没有影响，直接跳过——不写 uid 模式，
# 也不对它们做断言。其余 op 仍按原判据严格校验（逐 op 必须 allow，出现 ignore/deny/
# errored 即失败），否则 uid 模式被拒的真实问题会被"包级已放行"掩盖。
manage_allowed=0
if cmd appops get --user "$user" "$app" MANAGE_EXTERNAL_STORAGE |
  grep -Eq ': allow([;[:space:]]|$)'; then
  manage_allowed=1
fi
for operation in $operations; do
  if [ "$manage_allowed" -eq 1 ]; then
    case "$operation" in
      READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE)
        echo "测试 AppOps 跳过旧存储权限（已持有 MANAGE_EXTERNAL_STORAGE）：$operation" >&2
        continue
        ;;
    esac
  fi
  if [ "$mode" = disposable ]; then
    cmd appops set --user "$user" --uid "$app" "$operation" allow
    cmd appops set --user "$user" "$app" "$operation" allow
  fi
  effective="$(cmd appops get --user "$user" "$app" "$operation")"
  if ! printf '%s
' "$effective" | grep -Eq ': allow([;[:space:]]|$)' ||
    printf '%s
' "$effective" | grep -Eq ': (ignore|deny|errored)([;[:space:]]|$)'; then
    echo "测试 AppOps 未生效：$operation $effective" >&2
    exit 1
  fi
done
printf '测试存储权限已就绪 package=%s user=%s sdk=%s\n' "$app" "$user" "$sdk"
