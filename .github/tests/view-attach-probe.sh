#!/system/bin/sh
# 一次往返同时给出：被测应用主进程 pid、系统视图 st_dev、该进程命名空间里的 st_dev。
#
# 场景脚本的「等模块视图接管」原本每轮要发 3 条 adb（取 pid / stat / nsenter stat），
# 60 秒窗口里就是上百次 Windows 端进程启动。把这些合并成一次执行，并支持在设备端
# 轮询，整个等待窗口只付一次 adb 往返。
#
# 主进程判定与 test-app-pid.sh 同一口径：同包的工作资料进程也会出现在 pidof 里，
# 必须同时匹配用户 0 与完整包名，且只认唯一匹配。两处若分叉，场景 43 的根视图
# 一致性断言会先失败。
set -u

package="${1:?缺少包名}"
root="${2:-/storage/emulated/0}"
timeout_s="${3:-0}"

elapsed=0
while :; do
  pid="$(ps -A -o UID,PID,NAME | awk -v package="$package" '
    $1 ~ /^[0-9]+$/ && $1 + 0 < 100000 && $2 ~ /^[1-9][0-9]*$/ && $3 == package {
      pid = $2
      count++
    }
    END { if (count == 1) print pid }
  ')"
  sys_dev="$(stat -c %d "$root" 2>/dev/null || true)"
  app_dev=""
  if [ -n "$pid" ]; then
    app_dev="$(nsenter -t "$pid" -m -- stat -c %d "$root" 2>/dev/null || true)"
  fi
  # 接管判据：两边都拿到了 dev 且不同（与 PowerShell 侧原判定逐字等价）。
  if [ -n "$pid" ] && [ -n "$sys_dev" ] && [ -n "$app_dev" ] && [ "$app_dev" != "$sys_dev" ]; then
    break
  fi
  if [ "$timeout_s" -le 0 ] || [ "$elapsed" -ge "$timeout_s" ]; then
    break
  fi
  elapsed=$((elapsed + 1))
  sleep 1
done

printf '%s|%s|%s|%s\n' "$pid" "$sys_dev" "$app_dev" "$elapsed"
