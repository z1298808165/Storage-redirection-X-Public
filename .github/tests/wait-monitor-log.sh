#!/system/bin/sh
# 在设备端轮询 file_monitor.log，命中即返回整行；超时返回 TIMEOUT。
#
# 原实现每 200ms 从 Windows 侧经 su 全文件 grep 一次，30 秒窗口就是 150 次 adb 往返
# （每次约 150ms Windows 进程启动）——一个等待点就要二十多秒。下沉到设备端后整个
# 窗口只付一次往返，轮询间隔仍是 200ms，判据与匹配规则保持不变。
set -u

file="${1:?缺少文件名}"
expect="${2:?缺少期望类型}"
timeout_s="${3:-30}"
log="${4:-/data/adb/modules/storage.redirect.x/logs/file_monitor.log}"

elapsed=0
while :; do
  if [ -f "$log" ]; then
    case "$expect" in
      success)
        hit="$(grep -F -- "$file" "$log" 2>/dev/null | grep -v 'ret=-1' | grep -v 'op=close_write' | head -n 1 || true)"
        ;;
      write)
        hit="$(grep -F -- "$file" "$log" 2>/dev/null | grep -E 'op=open:write|op_filter=open:write|op=write' | grep -v 'ret=-1' | head -n 1 || true)"
        ;;
      failure)
        hit="$(grep -F -- "$file" "$log" 2>/dev/null | grep 'ret=-1' | grep 'deny_reason=read_only_rule' | head -n 1 || true)"
        ;;
      *)
        printf 'BAD_EXPECT\n'
        exit 2
        ;;
    esac
    if [ -n "$hit" ]; then
      printf 'FOUND|%s\n' "$hit"
      exit 0
    fi
  fi
  if [ "$elapsed" -ge "$timeout_s" ]; then
    printf 'TIMEOUT\n'
    exit 1
  fi
  elapsed=$((elapsed + 1))
  sleep 0.2
done
