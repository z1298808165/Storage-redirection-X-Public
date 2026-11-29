#!/system/bin/sh
# `fuse-bpf` 状态快照（post-fs-data 与 service.d 共用这一份实现，避免两处漂移）。
#
# 判据与 AOSP `FuseDaemon::Start()` 的两步一致：
#   1) 意图：属性链 ro.fuse.bpf.is_running → persist.sys.fuse.bpf.override → ro.fuse.bpf.enabled
#      → /sys/fs/fuse/features/fuse_bpf（vold 与 MP 读的是同一条链）；
#   2) 落地：意图为 on 时还要真的能取到 prog（/sys/fs/bpf/prog_fuseMedia_fuse_media），
#      取不到按 AOSP 的逻辑降级为 false。
#
# 为什么需要这个文件：`Android/{data,obb}/<pkg>` 的服务方随这条状态而变——on 时由
# MediaProvider 的 FUSE 服务（mode 归一 0664、跨进程同层页缓存）；off 时 vold 从 f2fs
# 直连 bind，而 MP 的 `is_app_accessible_path` 会对经 FUSE 访问 app-private 的请求一律回
# ENOENT（连属主也拒）。恢复自有私有目录必须选对服务方（公开 issue #22）。
#
# 写入权限 0644：应用命名空间内的伴生进程要读它；内容只有"是否启用 BPF"与几项诊断字段。

FUSE_BPF_STATE_FILE="$MODDIR/logs/.fuse_bpf_state"
FUSE_BPF_PROG_PATH="/sys/fs/bpf/prog_fuseMedia_fuse_media"

# 输出 "<source> <1|0|unknown>"
srx_fuse_bpf_probe() {
  for prop in ro.fuse.bpf.is_running persist.sys.fuse.bpf.override ro.fuse.bpf.enabled; do
    value=$(getprop "$prop" 2>/dev/null)
    case "$value" in
      "") continue ;;
      1|true|TRUE|yes|YES) echo "$prop 1"; return ;;
      *) echo "$prop 0"; return ;;
    esac
  done
  if [ -r /sys/fs/fuse/features/fuse_bpf ]; then
    if [ "$(cat /sys/fs/fuse/features/fuse_bpf 2>/dev/null)" = "supported" ]; then
      echo "kernel-file 1"
    else
      echo "kernel-file 0"
    fi
    return
  fi
  echo "none unknown"
}

# $1 = early（只写意图，post-fs-data 阶段 vold 还没起来）| full（带 prog，服务阶段）
srx_write_fuse_bpf_state() {
  mode="$1"
  # shellcheck disable=SC2046 # probe 只输出两个纯 ASCII 词
  set -- $(srx_fuse_bpf_probe)
  source_name="$1"
  intent="$2"
  prog="unchecked"
  if [ "$mode" = "full" ]; then
    if [ -e "$FUSE_BPF_PROG_PATH" ]; then prog=pinned; else prog=absent; fi
  fi
  case "$intent:$prog" in
    1:pinned|1:unchecked) state=1 ;;
    1:absent) state=0 ;;
    0:*) state=0 ;;
    *) state=unknown ;;
  esac
  case "$intent" in 1) intent=on ;; 0) intent=off ;; *) intent=unknown ;; esac
  case "$state" in 1) state=on ;; 0) state=off ;; *) state=unknown ;; esac
  boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
  state_file="$FUSE_BPF_STATE_FILE"
  tmp_file="$state_file.$$"
  {
    echo "version=1"
    echo "boot_id=$boot_id"
    echo "intent=$intent"
    echo "source=$source_name"
    echo "prog=$prog"
    echo "state=$state"
  } >"$tmp_file" 2>/dev/null || return 0
  chmod 644 "$tmp_file" 2>/dev/null
  mv -f "$tmp_file" "$state_file" 2>/dev/null
  log -p i -t Boot "fuse_bpf state=$state intent=$intent source=$source_name prog=$prog"
}
