#!/system/bin/sh
# 两个宿主运行器共用设备端检查。stat 默认不跟随末级符号链接。
check=$1
shift
if [ "$check" = scan ]; then
  dirs=""
  for path do
    if [ -d "$path" ]; then
      dirs="$dirs $path"
    elif [ -L "$path" ] || [ -e "$path" ]; then
      printf '%s type=%s\n' "$path" "$(LC_ALL=C stat -c %F "$path")"
    else
      kind=$(LC_ALL=C stat -c %F "$path" 2>&1)
      case "$kind" in
        *"$path"*": No such file or directory") ;;
        *) echo "fixture_lookup_failed path=$path error=$kind" >&2; exit 1 ;;
      esac
    fi
  done
  # 一次 find 覆盖全部现存目录，避免每个夹具目录各 fork 一次
  # stat/find；真机场景切换的主要耗时来自这里。FUSE 目录可能在 -d 与 find
  # 之间失效（如映射目标被删后旧挂载点尚未刷新），批量 find 会报该目录
  # ENOENT；此时回退为逐目录扫描，过滤 find 的 ENOENT 诊断（目录已消失，
  # 不可能还有可报告文件），其余 I/O 或权限错误继续暴露。
  if [ -n "$dirs" ]; then
    if ! find $dirs -type f -printf '%p size=%s owner=%u:%g mtime=%T@\n' 2>/dev/null; then
      scan_failed=0
      for dir in $dirs; do
        output="$(find "$dir" -type f -printf '%p size=%s owner=%u:%g mtime=%T@\n' 2>&1)"
        status=$?
        if [ "$status" -eq 0 ]; then
          [ -z "$output" ] || printf '%s\n' "$output"
          continue
        fi
        cleaned="$(printf '%s\n' "$output" | grep -v '^find: .*: No such file or directory$' || true)"
        if [ -z "$cleaned" ]; then
          # find 没有输出说明不是 ENOENT 诊断，保留失败；只有 ENOENT 才按目录已消失处理。
          [ -n "$output" ] || scan_failed=1
          continue
        fi
        if printf '%s\n' "$cleaned" | grep -q '^find: '; then
          scan_failed=1
        else
          printf '%s\n' "$cleaned"
        fi
      done
      [ "$scan_failed" -eq 0 ] || exit 1
    fi
  fi
  exit 0
fi
for path do
  if kind=$(LC_ALL=C stat -c %F "$path" 2>&1); then
    if [ "$kind" = directory ]; then
      # 目录项消失后，stat 仍可能读到 FUSE 缓存的目录属性，因此还要核对父目录中的条目。
      if ! error=$(LC_ALL=C ls -A "$path" 2>&1 >/dev/null); then
        if [ "$error" = "ls: $path: No such file or directory" ]; then
          parent=${path%/*}
          names=$(LC_ALL=C ls -1A "$parent" 2>&1) || { echo "fixture_lookup_failed path=$parent error=$names" >&2; exit 1; }
          if ! printf '%s\n' "$names" | grep -Fxq "${path##*/}"; then continue; fi
        fi
        echo "fixture_lookup_failed path=$path error=$error" >&2
        exit 1
      fi
      echo "$check path=$path" >&2
      exit 1
    else
      echo "$check path=$path" >&2
      exit 1
    fi
  else
    case "$kind" in
      *"$path"*": No such file or directory") ;;
      *) echo "fixture_lookup_failed path=$path error=$kind" >&2; exit 1 ;;
    esac
  fi
done
