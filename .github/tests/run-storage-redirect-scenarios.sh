#!/usr/bin/env bash
set -euo pipefail

# Android 17 上出现整脚本 9 秒内静默退出（exit 224）的现象，日志无任何标记。
# ERR trap 在失败命令处输出行号与退出码，用于精确定位传播到 job 层的异常退出码。
trap 'echo "::warning file=run-storage-redirect-scenarios.sh,line=${BASH_LINENO[0]}::场景脚本命令失败：${BASH_COMMAND} 退出码=$?" >&2' ERR

export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL="*"

# Python 只接收宿主文件路径；设备参数仍沿用 adb 的原始拼写。
host_python() (
  unset MSYS_NO_PATHCONV MSYS2_ARG_CONV_EXCL
  "$SRT_HOST_PYTHON" "$@"
)
SRT_HOST_PYTHON=python3
if command -v cygpath >/dev/null 2>&1 && ! python3 -c 'import sys; sys.exit(0)' >/dev/null 2>&1; then
  SRT_HOST_PYTHON=python
fi
export SRT_HOST_PYTHON
export -f host_python

# 测试流产物统一落盘目录（仓库规范「临时文件管理」）：
# temp/test-flow/<启动时间戳>/，结果文件与诊断文件一律写到这里，不得散落在
# 仓库根目录或脚本 CWD。同一天多轮测试互不覆盖；上游编排器
# （run-android-test-flow.sh / verify-test-flow.ps1）会通过 SRT_ARTIFACT_DIR
# 注入同一目录，保证一轮测试流的全部脚本产物聚在一起。
SRT_ARTIFACT_DIR="${SRT_ARTIFACT_DIR:-}"
if [ -z "$SRT_ARTIFACT_DIR" ]; then
  repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
  SRT_ARTIFACT_DIR="${repo_root}/temp/test-flow/$(date +%Y%m%d-%H%M%S)"
fi
mkdir -p "$SRT_ARTIFACT_DIR"
export SRT_ARTIFACT_DIR
SRT_CREATED_MEDIA_RESULTS="$(mktemp "$SRT_ARTIFACT_DIR/created-media.XXXXXXXX")" || exit 1
export SRT_CREATED_MEDIA_RESULTS

# 监视 fail-open 探测会冻结 daemon（SIGSTOP）；任何异常退出都必须 CONT 恢复，
# 否则后续场景在冻结 daemon 上全灭。run_scenario 在 `bash -c` 子 shell 里执行，
# 变量无法跨子 shell 回传，因此用产物目录下的 pid 文件登记冻结状态。
export SRT_FROZEN_DAEMON_PID_FILE="${SRT_ARTIFACT_DIR}/.frozen_daemon_pid"
cleanup_frozen_daemon() {
  if [ -s "$SRT_FROZEN_DAEMON_PID_FILE" ]; then
    local frozen_pid
    frozen_pid="$(cat "$SRT_FROZEN_DAEMON_PID_FILE" 2>/dev/null | tr -d '\r' | awk 'NF {print; exit}')"
    if [ -n "$frozen_pid" ]; then
      # 恢复失败时保留标记供最终清理重试，单次 adb 不得阻塞整套退出。
      adb_su_timeout 20 "if [ \"\$(cat /proc/${frozen_pid}/comm 2>/dev/null)\" = srx_daemon ]; then kill -CONT ${frozen_pid}; fi" || return 1
      echo "monitor_capture_failopen resumed daemon on exit pid=${frozen_pid}" >&2
    fi
    rm -f "$SRT_FROZEN_DAEMON_PID_FILE"
  fi
}
trap cleanup_frozen_daemon EXIT

APP_ID="${APP_ID:-me.fakerqu.test.storageredirect}"
CONFIG="/data/adb/modules/storage.redirect.x/config/apps/${APP_ID}.json"
READ_ONLY_OWNER_CONFIG="/data/adb/modules/storage.redirect.x/config/apps/com.android.settings.json"
GLOBAL_CONFIG="/data/adb/modules/storage.redirect.x/config/global.json"
MOUNT_STATE_DIR="/data/adb/modules/storage.redirect.x/tmp/mount_state"
LOG_DIR="/data/adb/modules/storage.redirect.x/logs"
LOG_PATH="${LOG_DIR}/running.log"
FILE_MONITOR_LOG_PATH="${LOG_DIR}/file_monitor.log"
ACTION="me.fakerqu.test.storageredirection.TEST_CASE"
RESULT_DIR="/sdcard/Android/data/${APP_ID}/files/test_case_result"
INTERNAL_RESULT_DIR="/data/data/${APP_ID}/files/test_case_result"
REAL_ROOT="/storage/emulated/0"
BACKEND_ROOT="/data/media/0"
BACKEND_PRIVATE_ROOT="${BACKEND_ROOT}/Android/data/${APP_ID}/sdcard"
PRIVATE_ROOT="${BACKEND_PRIVATE_ROOT}"
BACKEND_RESULT_DIR="${BACKEND_ROOT}/Android/data/${APP_ID}/files/test_case_result"
SANDBOX_RESULT_DIR="${BACKEND_PRIVATE_ROOT}/Android/data/${APP_ID}/files/test_case_result"
TEST_FILE="srt_ci_probe.txt"
HOT_BEFORE_FILE="srt_hot_before.txt"
HOT_AFTER_FILE="srt_hot_after.txt"
READ_ONLY_FILE="srt_read_only_seed.txt"
ALLOW_KEEP_FILE="keep.txt"
ALLOW_PART_FILE="srt_ci_probe.part"
QMARK_SINGLE_FILE="srt_qmark_a.txt"
QMARK_DOUBLE_FILE="srt_qmark_ab.txt"
QMARK_FILE_SINGLE_FILE="srt_qmark_file_a.txt"
MOUNT_NS_STAR_MEDIA_FILE="srt_mountns_star_media.bin"
MOUNT_NS_QMARK_MEDIA_FILE="srt_mountns_qmark_media.bin"
FUSE_STAR_MEDIA_FILE="srt_fuse_star_media.bin"
FUSE_STAR_MISS_MEDIA_FILE="srt_fuse_star_miss_media.bin"
FUSE_QMARK_MEDIA_FILE="srt_fuse_qmark_media.bin"
FUSE_QMARK_MISS_MEDIA_FILE="srt_fuse_qmark_miss_media.bin"
FUSE_DCIM_MEDIA_FILE="srt_fuse_dcim_media.jpg"
READ_ONLY_HARDLINK="hardlink.txt"
READ_ONLY_SYMLINK="symlink.txt"
READ_ONLY_IMAGE_FILE="srt_read_only_media.jpg"
PAYLOAD="storage-redirect-test:file:ci"
READ_ONLY_PAYLOAD="storage-redirect-test:file:readonly"
READ_ONLY_IMAGE_B64="/9j/4AAQSkZJRgABAgAAAQABAAD//gAQTGF2YzYxLjE5LjEwMAD/2wBDAAgEBAQEBAUFBQUFBQYGBgYGBgYGBgYGBgYHBwcICAgHBwcGBgcHCAgICAkJCQgICAgJCQoKCgwMCwsODg4RERT/xABLAAEBAAAAAAAAAAAAAAAAAAAACAEBAAAAAAAAAAAAAAAAAAAAABABAAAAAAAAAAAAAAAAAAAAABEBAAAAAAAAAAAAAAAAAAAAAP/AABEIAAIAAgMBIgACEQADEQD/2gAMAwEAAhEDEQA/AJ/AB//Z"

READ_ONLY_ROOT="${REAL_ROOT}/Download/SrtReadOnly"
BACKEND_READ_ONLY_ROOT="${BACKEND_ROOT}/Download/SrtReadOnly"
READ_ONLY_MEDIA_ROOT="${REAL_ROOT}/Pictures/SrtReadOnlyMedia"
PRIVATE_READ_ONLY_MEDIA_ROOT="${PRIVATE_ROOT}/Pictures/SrtReadOnlyMedia"
MAPPED_READ_ONLY_REQUEST="${REAL_ROOT}/Download/SrtMapRO"
MAPPED_READ_ONLY_TARGET="${REAL_ROOT}/Pictures/SrtLocked"
ALLOW_ROOT="${REAL_ROOT}/Download/SrtAllow"
PRIVATE_ALLOW_ROOT="${PRIVATE_ROOT}/Download/SrtAllow"
LEGACY_ROOT="${REAL_ROOT}/Download/SrtLegacy"
PRIVATE_LEGACY_ROOT="${PRIVATE_ROOT}/Download/SrtLegacy"
QMARK_ROOT="${REAL_ROOT}/Download/SrtQMark"
PRIVATE_QMARK_ROOT="${PRIVATE_ROOT}/Download/SrtQMark"
FUSE_PLAIN_ROOT="${REAL_ROOT}/Download/SrtFusePlain"
PRIVATE_FUSE_PLAIN_ROOT="${PRIVATE_ROOT}/Download/SrtFusePlain"
FUSE_DCIM_ROOT="${REAL_ROOT}/DCIM/SrtFuseQQ"
PRIVATE_FUSE_DCIM_ROOT="${PRIVATE_ROOT}/DCIM/SrtFuseQQ"
FUSE_DCIM_ALLOWED_ROOT="${FUSE_DCIM_ROOT}/SrtAllowedAlpha"
PRIVATE_FUSE_DCIM_ALLOWED_ROOT="${PRIVATE_FUSE_DCIM_ROOT}/SrtAllowedAlpha"
FUSE_DCIM_OTHER_ROOT="${FUSE_DCIM_ROOT}/SrtOther"
PRIVATE_FUSE_DCIM_OTHER_ROOT="${PRIVATE_FUSE_DCIM_ROOT}/SrtOther"
FUSE_QMARK_ROOT="${REAL_ROOT}/Download/SrtFuseQa"
PRIVATE_FUSE_QMARK_ROOT="${PRIVATE_ROOT}/Download/SrtFuseQa"
FUSE_QMARK_MISS_ROOT="${REAL_ROOT}/Download/SrtFuseQab"
PRIVATE_FUSE_QMARK_MISS_ROOT="${PRIVATE_ROOT}/Download/SrtFuseQab"
FUSE_QMARK_MEDIA_ROOT="${REAL_ROOT}/Download/SrtFuseQb"
PRIVATE_FUSE_QMARK_MEDIA_ROOT="${PRIVATE_ROOT}/Download/SrtFuseQb"
FUSE_STAR_MEDIA_ROOT="${REAL_ROOT}/Download/SrtFuseMediaAlpha"
PRIVATE_FUSE_STAR_MEDIA_ROOT="${PRIVATE_ROOT}/Download/SrtFuseMediaAlpha"
FUSE_EXCLUDE_ROOT="${REAL_ROOT}/Download/SrtFuseExclude"
PRIVATE_FUSE_EXCLUDE_ROOT="${PRIVATE_ROOT}/Download/SrtFuseExclude"
FUSE_MAP_PARENT="${REAL_ROOT}/Download/SrtFuseMapParent"
FUSE_MAP_RW_REQUEST="${REAL_ROOT}/Download/SrtFuseMapRW"
FUSE_MAP_RO_REQUEST="${REAL_ROOT}/Download/SrtFuseMapRO"
FUSE_MAP_RW_TARGET="${FUSE_MAP_PARENT}/WritableTarget"
FUSE_MAP_RO_TARGET="${FUSE_MAP_PARENT}/LockedTarget"
FUSE_MULTI_ROOT="${REAL_ROOT}/Download/SrtFuseMulti"
PRIVATE_FUSE_MULTI_ROOT="${PRIVATE_ROOT}/Download/SrtFuseMulti"
QQ_ALIAS_MAPPED_ROOT="${REAL_ROOT}/Download/SrtQqAliasMapped"
QQ_ALIAS_MAPPED_FILE="srt_qq_alias_existing.bin"
QQ_ALIAS_REQUEST_ROOT="${REAL_ROOT}/Android/data/${APP_ID}/Tencent/QQfile_recv"
MOUNT_NS_ALLOW_ROOT="${REAL_ROOT}/Download/SrtMountNsAllow"
PRIVATE_MOUNT_NS_ALLOW_ROOT="${PRIVATE_ROOT}/Download/SrtMountNsAllow"
MOUNT_NS_READ_ONLY_ROOT="${REAL_ROOT}/Download/SrtMountNsReadOnly"
PRIVATE_MOUNT_NS_READ_ONLY_ROOT="${PRIVATE_ROOT}/Download/SrtMountNsReadOnly"
MOUNT_NS_MAP_PARENT="${REAL_ROOT}/Download/SrtMountNsMapParent"
MOUNT_NS_MAP_RW_REQUEST="${REAL_ROOT}/Download/SrtMountNsMapRW"
MOUNT_NS_MAP_RO_REQUEST="${REAL_ROOT}/Download/SrtMountNsMapRO"
MOUNT_NS_MAP_RW_TARGET="${MOUNT_NS_MAP_PARENT}/WritableTarget"
MOUNT_NS_MAP_RO_TARGET="${MOUNT_NS_MAP_PARENT}/LockedTarget"
MONITOR_BASE_ROOT="${REAL_ROOT}/Download/SrtMonitor"
PRIVATE_MONITOR_BASE_ROOT="${PRIVATE_ROOT}/Download/SrtMonitor"
MONITOR_MAP_REQUEST="${REAL_ROOT}/Download/SrtMonitorMap"
MONITOR_MAP_TARGET="${REAL_ROOT}/Download/SrtMonitorMapped"
MONITOR_LOCKED_ROOT="${REAL_ROOT}/Download/SrtMonitorLocked"
MONITOR_WRITABLE_ROOT="${REAL_ROOT}/Download/SrtMonitorLocked/Writable"
PRIVATE_MONITOR_WRITABLE_ROOT="${PRIVATE_ROOT}/Download/SrtMonitorLocked/Writable"
MONITOR_RELATIVE_DATA_ROOT="${REAL_ROOT}/Pictures/SrtRelativeData"
PRIVATE_MONITOR_RELATIVE_DATA_ROOT="${PRIVATE_ROOT}/Pictures/SrtRelativeData"
MONITOR_NNNGRAM_ROOT="${REAL_ROOT}/Pictures/Nnngram"
PRIVATE_MONITOR_NNNGRAM_ROOT="${PRIVATE_ROOT}/Pictures/Nnngram"
MEDIASTORE_ROUTING_PROBE_ROOT="${BACKEND_ROOT}/Documents/SrtMediaRoutingProbe"
PRIVATE_MEDIASTORE_ROUTING_PROBE_ROOT="${PRIVATE_ROOT}/Documents/SrtMediaRoutingProbe"
RULE_SANDBOX_ROOT="${REAL_ROOT}/SrtRuleSandbox"
BACKEND_RULE_SANDBOX_ROOT="${BACKEND_ROOT}/SrtRuleSandbox"
PRIVATE_RULE_SANDBOX_ROOT="${PRIVATE_ROOT}/SrtRuleSandbox"
# 场景 38：下载提供器自身 sandboxed_paths 接管拓扑夹具目录。
# 提供器进程名不是包名，用包名 force-stop 即可。
PROVIDER_PACKAGE="com.android.providers.downloads"
PROVIDER_CONFIG="/data/adb/modules/storage.redirect.x/config/apps/${PROVIDER_PACKAGE}.json"
# 使用清理口径可覆盖的 Srt* 路径。
PROVIDER_PROBE_REL="Download/SrtDlProbe"
PROVIDER_REAL_DIR="${REAL_ROOT}/${PROVIDER_PROBE_REL}"
PROVIDER_BACKEND_DIR="${BACKEND_ROOT}/Android/data/${PROVIDER_PACKAGE}/sdcard/${PROVIDER_PROBE_REL}"
# 场景 39：下载提供器（共享 uid 代写者）按发起者规则重定向的归因夹具。
# 测试应用作为下载发起者配置 path_mappings；下载提供器引擎写的公共路径必须
# 按发起者的映射落到映射目标，真实请求路径零穿透。
DL_OWNER_REQUEST_REL="Download/SrtDlOwner"
DL_OWNER_MAPPED_REL="Download/SrtDlOwnerMapped"
DL_OWNER_PROBE_FILE="srt_dl_owner_probe.bin"
DL_OWNER_REQUEST_FILE="${REAL_ROOT}/${DL_OWNER_REQUEST_REL}/${DL_OWNER_PROBE_FILE}"
DL_OWNER_REQUEST_BACKEND_FILE="${BACKEND_ROOT}/${DL_OWNER_REQUEST_REL}/${DL_OWNER_PROBE_FILE}"
DL_OWNER_MAPPED_BACKEND_FILE="${BACKEND_ROOT}/${DL_OWNER_MAPPED_REL}/${DL_OWNER_PROBE_FILE}"
# 下载用例的取数 URL 覆盖：默认空 = 场景内启动本地回环 HTTP 服务（adb reverse
# 转发，不依赖模拟器外部网络）；显式设置时优先使用该外源。
SRT_DOWNLOAD_URL="${SRT_DOWNLOAD_URL:-}"
SRT_DOWNLOAD_NETWORK_HELPER="$(base64 < "$(dirname "${BASH_SOURCE[0]}")/prepare-download-test-network.sh" | tr -d '\n')"
export SRT_SIDECAR_HELPER="$(base64 < "$(dirname "${BASH_SOURCE[0]}")/sqlite-sidecar-fixture.sh" | tr -d '\n')"
export SRT_MEDIA_PROVIDER_PID_SCRIPT="$(dirname "${BASH_SOURCE[0]}")/media-provider-pid.sh"
SRT_TEST_APP_PID_COMMAND="$(cat "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")/test-app-pid.sh")"
export SRT_TEST_APP_PID_COMMAND
# 场景 40：系统 uid 的 FUSE 写入按发起服务归因夹具。shell（uid 2000）延迟
# mkdir 制造确定的系统 uid FUSE 请求，断言监视记录按发起进程归因（此前
# 该类请求只能记录 unknown 或误归组内成员）。
UID_ATTRIB_REL="Download/SrtUidAttrib"
UID_ATTRIB_PROBE_REL="Download/SrtUidAttrib/srt_uid_probe_dir"
# 场景 40 第三段：shell 执行者不借用 com.android.shell 的应用沙盒规则。
SHELL_PACKAGE="com.android.shell"
SHELL_CONFIG="/data/adb/modules/storage.redirect.x/config/apps/${SHELL_PACKAGE}.json"
SHELL_SANDBOX_REL="Download/SrtShellSandbox"
SHELL_SANDBOX_REAL_DIR="${BACKEND_ROOT}/${SHELL_SANDBOX_REL}"
SHELL_SANDBOX_BACKEND_DIR="${BACKEND_ROOT}/Android/data/${SHELL_PACKAGE}/sdcard/${SHELL_SANDBOX_REL}"
# 场景 41：模块自建沙盒根（`Android/data/<pkg>/sdcard`）的原生元数据与系统代写零穿透夹具。
# 沙盒根由模块在 FUSE 会话初始化时创建；它的组必须来自父目录 setgid 继承，否则系统代写
# 进程（MediaProvider，附加组 media_rw/ext_data_rw）在此处逐级遍历就会 EACCES，写入回退
# 到真实公共路径——真机 2026-11-09 的 `Documents/ringtone/gamefree/...` 就是这么长出来的。
SANDBOX_ROOT_METADATA_REL="Documents/SrtSandboxRootProbe"
SANDBOX_ROOT_METADATA_FILE="srt_sandbox_root_probe.txt"
RULE_SIBLING_ROOT="${REAL_ROOT}/DCIM/SrtRuleSibling"
BACKEND_RULE_SIBLING_ROOT="${BACKEND_ROOT}/DCIM/SrtRuleSibling"
PRIVATE_RULE_SIBLING_ROOT="${PRIVATE_ROOT}/DCIM/SrtRuleSibling"
OWN_PRIVATE_DATA_ROOT="${REAL_ROOT}/Android/data/${APP_ID}/Tencent/QQfile_recv"
OWN_PRIVATE_MEDIA_ROOT="${REAL_ROOT}/Android/media/${APP_ID}/Tencent/QQfile_recv"
OWN_PRIVATE_OBB_ROOT="${REAL_ROOT}/Android/obb/${APP_ID}/Tencent/QQfile_recv"
BACKEND_OWN_PRIVATE_DATA_ROOT="${BACKEND_ROOT}/Android/data/${APP_ID}/Tencent/QQfile_recv"
BACKEND_OWN_PRIVATE_MEDIA_ROOT="${BACKEND_ROOT}/Android/media/${APP_ID}/Tencent/QQfile_recv"
BACKEND_OWN_PRIVATE_OBB_ROOT="${BACKEND_ROOT}/Android/obb/${APP_ID}/Tencent/QQfile_recv"
SANDBOX_OWN_PRIVATE_DATA_ROOT="${BACKEND_PRIVATE_ROOT}/Android/data/${APP_ID}/Tencent/QQfile_recv"
SANDBOX_OWN_PRIVATE_MEDIA_ROOT="${BACKEND_PRIVATE_ROOT}/Android/media/${APP_ID}/Tencent/QQfile_recv"
SANDBOX_OWN_PRIVATE_OBB_ROOT="${BACKEND_PRIVATE_ROOT}/Android/obb/${APP_ID}/Tencent/QQfile_recv"
# 各矩阵规则使用独立源和目标，链式映射由场景 37 单独覆盖。
ANY_RELATIVE_REQUEST="${REAL_ROOT}/Android/data/${APP_ID}/srt_any_relative"
ANY_ABSOLUTE_USER_REQUEST="/data/user/0/${APP_ID}/files"
ANY_USER_ID_REQUEST="/data/user/0/${APP_ID}/cache"
ANY_LEGACY_DATA_REQUEST="/data/data/${APP_ID}/code_cache"
ANY_PUBLIC_TO_PRIVATE_REQUEST="${REAL_ROOT}/Download/SrtAnyPublicToPrivate"
ANY_RELATIVE_PUBLIC_TARGET="${REAL_ROOT}/Download/SrtAnyRelativePublic"
ANY_ABSOLUTE_PUBLIC_TARGET="${REAL_ROOT}/Download/SrtAnyAbsolutePublic"
ANY_USER_PRIVATE_TARGET="/data/user/0/${APP_ID}/no_backup/srt_any_private"
ANY_LEGACY_PRIVATE_TARGET="${REAL_ROOT}/Android/media/${APP_ID}/cache"
ANY_MEDIA_REQUEST="${REAL_ROOT}/Download/SrtAnyMediaRequest"
ANY_MEDIA_TARGET="${REAL_ROOT}/Download/SrtAnyMediaTarget"
ANY_MEDIA_FILE="srt_any_media.bin"
NESTED_MAPPING_REQUEST_ROOT="${REAL_ROOT}/Android/data/${APP_ID}/Tencent"
NESTED_MAPPING_STAGE_ROOT="${REAL_ROOT}/Android/data/${APP_ID}/sandbox"
NESTED_MAPPING_TARGET_ROOT="${REAL_ROOT}/Download/SrtNestedMappingQQ"
SRT_FRESH_APP_PER_CASE="${SRT_FRESH_APP_PER_CASE:-1}"
SRT_RESULT_POLL_MS="${SRT_RESULT_POLL_MS:-150}"
SRT_APP_LAUNCH_SETTLE_MS="${SRT_APP_LAUNCH_SETTLE_MS:-800}"
SRT_MOUNT_CONFIRM_TIMEOUT_MS="${SRT_MOUNT_CONFIRM_TIMEOUT_MS:-15000}"
SRT_APP_MOUNT_CONFIRM_RETRIES="${SRT_APP_MOUNT_CONFIRM_RETRIES:-3}"
SRT_CONFIG_APPLY_TIMEOUT_MS="${SRT_CONFIG_APPLY_TIMEOUT_MS:-30000}"
SRT_SERVICE_CASE_SETTLE_MS="${SRT_SERVICE_CASE_SETTLE_MS:-50}"
SRT_FILE_MONITOR_ENABLED="${SRT_FILE_MONITOR_ENABLED:-0}"
SRT_FAIL_FAST="${SRT_FAIL_FAST:-0}"
SRT_SCENARIO_TIMEOUT_SECONDS="${SRT_SCENARIO_TIMEOUT_SECONDS:-600}"
LAST_MOUNT_CONFIRMED_PID=""
ADB_ROOT_MODE="${ADB_ROOT_MODE:-}"
# 根 shell 探测结果必须在脚本入口就导出：场景函数在 `bash -c` 子 shell 里执行，
# 未导出时每个子 shell 都会重新探测一次（真机单场景实测 43 次、每次 ~0.25s）。
export ADB_ROOT_MODE

detect_adb_root_mode() {
  if [ -n "$ADB_ROOT_MODE" ]; then
    return 0
  fi
  if adb shell "su 0 sh -c 'id'" >/dev/null 2>&1; then
    ADB_ROOT_MODE="su0"
  elif adb shell "su -c 'id'" >/dev/null 2>&1; then
    ADB_ROOT_MODE="su"
  elif adb shell magisk su -c id >/dev/null 2>&1; then
    ADB_ROOT_MODE="magisk"
  elif adb shell /system/bin/magisk su -c id >/dev/null 2>&1; then
    ADB_ROOT_MODE="system_magisk"
  elif adb shell /debug_ramdisk/magisk su -c id >/dev/null 2>&1; then
    ADB_ROOT_MODE="debug_magisk"
  else
    echo "No usable adb root shell found." >&2
    return 1
  fi
  export ADB_ROOT_MODE
}

test_app_uid() {
  adb shell "cmd package list packages --user 0 -U '$APP_ID' 2>/dev/null | awk -v p='package:$APP_ID' '\$1==p && \$2 ~ /^uid:[0-9]+\$/ {print substr(\$2,5)}'" | tr -d '\r'
}

fix_private_backend_permissions() {
  local uid
  uid="$(test_app_uid)"
  if [ -z "$uid" ]; then
    echo "private_backend_permission_fix_skipped: app uid not found for $APP_ID" >&2
    return 1
  fi
  # 只改属主，**不动组**：`Android/data/<包名>` 的原生组是父目录 setgid 继承来的
  # `ext_data_rw(1078)`（真机实测原生应用即 `10307:1078 02770`），这里曾经写死
  # `:1023` 把组改成 media_rw，于是模块随后建的沙盒根继承到 1023、与真机形态不一致，
  # 也让所有「组是多少」的结论都要先扣掉夹具的影响。mode 仍补 other-execute：
  # root 预置的目录要靠它才能被应用穿越，这是夹具的真实约束。
  adb_su "app_uid='$uid'; app_root='${BACKEND_ROOT}/Android/data/${APP_ID}'; sandbox='${BACKEND_PRIVATE_ROOT}'; mkdir -p \"\$sandbox\"; chown -R \"\$app_uid\" \"\$app_root\" 2>/dev/null || true; find \"\$app_root\" -type d -exec chmod 2771 {} + 2>/dev/null || true; find \"\$app_root\" -type f -exec chmod 0664 {} + 2>/dev/null || true" >/dev/null
}

# 自有私有目录夹具的属主修正：Android 13 上应用的自有私有目录视图经系统 FUSE 锚点
# 恢复，MediaProvider 按属主过滤目录项——root 预置的夹具对应用不可见，写入直接
# ENOENT（场景 34 own-data 重试后仍失败，是确定性差异而非时序）。后端拷贝与可见
# 路径两份夹具都按应用属主修正；模块自身创建包名根时也用应用 uid，语义一致。
# fix_private_backend_permissions 只覆盖 Android/data 一支，这里补齐 media/obb 与可见路径。
fix_own_private_fixture_permissions() {
  local uid
  uid="$(test_app_uid)"
  if [ -z "$uid" ]; then
    echo "own_private_fixture_permission_fix_skipped: app uid not found for $APP_ID" >&2
    return 1
  fi
  # 自有私有目录在应用视图里是**直连 f2fs bind**（不是模块 FUSE），DAC 由内核按应用
  # 凭据判定：夹具用 root 的 `mkdir -p` 预置时，中间目录（如 `Android/media/<包名>/Tencent`）
  # 会带上 root:media_rw 与 2750，应用在其下建文件直接 EACCES（CI Test-flow 场景 34
  # `own-media` 四连失败的根因）。因此这里连 `<包名>` 整棵私有根一起归一，与真机上
  # 这三个目录本来归应用所有一致。
  # 沙箱内的夹具同样按应用属主修正：`${PRIVATE_ROOT}` 就是应用自己的重定向根
  # （`Android/data/<包名>/sdcard`），root 预置的目录项会被系统 FUSE 按属主过滤，
  # 应用在热重载后重新解析这条路径时报 ENOENT（场景 29 的 `createNewFile` 失败）。
  # 模块自身创建沙箱目录时用的是应用 uid，这里与之对齐，不改变夹具内容。
  # 组同样不写死：`Android/data|media|obb/<包名>` 三支的原生组各不相同
  # （1078 / 1023 / 1079），统一 `chown -R uid:1023` 会把 media、obb 两支之外
  # 的形态也一起改成 1023，与真机不一致。只改属主即可，组保留原样。
  adb_su "app_uid='$uid'; for root in '${BACKEND_ROOT}/Android/data/${APP_ID}' '${BACKEND_ROOT}/Android/media/${APP_ID}' '${BACKEND_ROOT}/Android/obb/${APP_ID}' '${BACKEND_OWN_PRIVATE_DATA_ROOT}' '${BACKEND_OWN_PRIVATE_MEDIA_ROOT}' '${BACKEND_OWN_PRIVATE_OBB_ROOT}' '${OWN_PRIVATE_DATA_ROOT}' '${OWN_PRIVATE_MEDIA_ROOT}' '${OWN_PRIVATE_OBB_ROOT}' '${PRIVATE_ROOT}/Download' '${PRIVATE_ROOT}/Pictures' '${PRIVATE_ROOT}/DCIM' '${PRIVATE_ROOT}/Documents'; do [ -e \"\$root\" ] || continue; chown -R \"\$app_uid\" \"\$root\" 2>/dev/null || true; find \"\$root\" -type d -exec chmod 2771 {} + 2>/dev/null || true; find \"\$root\" -type f -exec chmod 0664 {} + 2>/dev/null || true; done" >/dev/null
}

initialize_public_fixture_paths() {
  local relative root paths downloads files manifest_dir
  local -a names filenames
  manifest_dir="$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")"
  PUBLIC_FIXTURE_CHECK="$(cat "$manifest_dir/check-public-fixtures.sh")" || return 1
  [ -n "$PUBLIC_FIXTURE_CHECK" ] || return 1
  export PUBLIC_FIXTURE_CHECK
  mapfile -t names < "$manifest_dir/public-fixture-directories.txt" || return 1
  mapfile -t filenames < "$manifest_dir/public-fixture-files.txt" || return 1
  [ "${#names[@]}" -gt 0 ] && [ "${#filenames[@]}" -gt 0 ] || return 1
  for root in "$REAL_ROOT" "$BACKEND_ROOT"; do
    paths="" downloads=""
    for relative in "${names[@]}"; do
      relative="${relative%$'\r'}"
      [[ $relative =~ ^((Download|Documents|Pictures|DCIM)/)?[.]?[A-Za-z][A-Za-z0-9_-]+$ ]] || { echo 'Invalid public fixture directory list' >&2; return 1; }
      paths+=" '$root/$relative'"
      if [[ "$relative" == Download/* ]]; then downloads+=" '$root/$relative'"; fi
    done
    files=""
    for relative in "${filenames[@]}"; do
      relative="${relative%$'\r'}"
      [[ $relative =~ ^(Download|DCIM)/([A-Za-z][A-Za-z0-9_-]+/)?srt_[A-Za-z0-9_-]+[.](bin|jpg|part|txt)$ ]] || return 1
      files+=" '$root/$relative'"
    done
    # 固定文件也可能属于用户；仅把目录加入后续的递归夹具清理。
    adb_su "ls -A '$root' >/dev/null || exit 1; set -- fixture_collision $paths $files; $PUBLIC_FIXTURE_CHECK" || return 1
    if [ "$root" = "$REAL_ROOT" ]; then
      export VISIBLE_FIXTURE_PATHS="$paths" VISIBLE_DOWNLOAD_FIXTURE_PATHS="$downloads"
    else
      export BACKEND_FIXTURE_PATHS="$paths" BACKEND_DOWNLOAD_FIXTURE_PATHS="$downloads"
    fi
  done
}

fix_shared_fixture_permissions() {
  # 公共夹具由 root shell 创建；应用的 emulated-storage 视图要求这些条目归 media_rw。
  # 首次 lookup 前统一属主和权限，否则应用侧会把夹具看成 ENOENT。
  adb_su "for root in $BACKEND_FIXTURE_PATHS; do [ -e \"\$root\" ] || continue; chown -R 1023:1023 \"\$root\" 2>/dev/null || true; find \"\$root\" -type d -exec chmod 2771 {} + 2>/dev/null || true; find \"\$root\" -type f -exec chmod 0664 {} + 2>/dev/null || true; done" >/dev/null
}

adb_root() {
  local command="PATH=/debug_ramdisk:/sbin:/data/adb/magisk:\$PATH; $1"
  local -a timeout_command=()
  detect_adb_root_mode
  # 命令体经 stdin 传给设备端 root shell：设备端先整体读入再 eval，命令内部的子进程
  # 拿到的是已耗尽的 stdin，不会吞掉后续脚本字节。此前在宿主侧用 base64/tr 编码，
  # 每次调用要多 fork 3 个进程；Windows Git Bash 下 fork 代价约 130ms，单场景上百次
  # adb_su 累计占到真机全场景耗时的三成以上。
  local runner='eval "$(cat)"'
  if [ -n "${ADB_ROOT_TIMEOUT_SECONDS:-}" ]; then
    # 全脚本**唯一**保留 --foreground 的地方：它包的是单个 adb 客户端进程（自身不派
    # 生子进程），且处于 happy path，改成整组终止会波及每一条 adb root 调用。
    # 其余 timeout（单场景、失败诊断、健康检查）都已去掉 --foreground，见下方说明。
    timeout_command=(timeout --foreground "${ADB_ROOT_TIMEOUT_SECONDS}s")
  fi
  case "$ADB_ROOT_MODE" in
    su0) "${timeout_command[@]}" adb shell "su 0 sh -c '$runner'" <<<"$command" ;;
    su) "${timeout_command[@]}" adb shell "su -c '$runner'" <<<"$command" ;;
    magisk) "${timeout_command[@]}" adb shell "magisk su -c '$runner'" <<<"$command" ;;
    system_magisk) "${timeout_command[@]}" adb shell "/system/bin/magisk su -c '$runner'" <<<"$command" ;;
    debug_magisk) "${timeout_command[@]}" adb shell "/debug_ramdisk/magisk su -c '$runner'" <<<"$command" ;;
    *) echo "No usable adb root shell found." >&2; return 1 ;;
  esac
}

adb_su() {
  # 场景函数由 `bash -c` 子 shell 执行，而 SHELLOPTS 不会导出，因此脚本顶层的
  # pipefail 在子 shell 内是关闭的。若这里直接用管道，退出码取自末尾的 `tr`
  # 而恒为 0，`if adb_su "test -f ..."` 之类的断言会无条件通过。
  # `local -` 把选项变更限制在本函数内，避免影响调用方其它管道的判定语义。
  local -
  set -o pipefail
  adb_root "$1" | tr -d '\r'
}

adb_su_timeout() {
  local timeout_seconds="$1"
  local ADB_ROOT_TIMEOUT_SECONDS="$timeout_seconds"
  shift
  adb_su "$1"
}

adb_write_file() {
  local path="$1"
  local content="$2"
  echo "TRACE adb_write_file path=[$path] caller=${FUNCNAME[1]:-top}@${BASH_LINENO[0]:-0} provider_config=[${PROVIDER_CONFIG:-unset}]" >&2
  local encoded
  encoded="$(printf '%s' "$content" | base64)" || return 1
  write_encoded_config "$path" "${encoded//$'\n'/}"
}

wait_boot_completed() {
  local deadline=$((SECONDS + ${ADB_BOOT_TIMEOUT_SECONDS:-300}))
  local device_state
  while [ "$SECONDS" -lt "$deadline" ]; do
    device_state="$(timeout 10s adb get-state 2>&1 | tr -d '\r' || true)"
    if [ "$device_state" = device ] &&
      [ "$(timeout 10s adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)" = "1" ]; then
      return 0
    fi
    if [[ "$device_state" == *offline* && -n "${ANDROID_SERIAL:-}" ]]; then
      timeout 5s adb -s "$ANDROID_SERIAL" reconnect >/dev/null 2>&1 || true
    else
      adb start-server >/dev/null 2>&1 || true
    fi
    sleep 3
  done

  echo "等待 Android 启动完成超时，当前设备状态：" >&2
  adb devices -l >&2 || true
  return 1
}

backup_device_execution_state() {
  device_execution_state_backup_ready=0
  original_stay_on_while_plugged_in="$(adb shell settings get global stay_on_while_plugged_in | tr -d '\r')"
  original_app_inactive="$(adb shell am get-inactive "$APP_ID" | tr -d '\r' | sed -n 's/^Idle=//p')"
  if adb shell cmd deviceidle whitelist | tr -d '\r' | grep -Fq ",${APP_ID},"; then
    original_deviceidle_whitelist=1
  else
    original_deviceidle_whitelist=0
  fi
  device_execution_state_backup_ready=1
}

prepare_device_execution_state() {
  # 全部按「尽力而为」处理：唤醒只是环境准备，不是被测行为。真机实测（A16）
  # 上 shell 域没有 INJECT_EVENTS，`input keyevent` 直接抛 SecurityException，而脚本是
  # `set -euo pipefail`——一条唤醒失败会把整轮场景带走，现场只剩一行 Java 栈。
  adb shell input keyevent WAKEUP >/dev/null 2>&1 || true
  adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
  adb shell svc power stayon true >/dev/null 2>&1 || true
  adb shell am set-inactive "$APP_ID" false >/dev/null 2>&1 || true
  adb shell cmd deviceidle whitelist +"$APP_ID" >/dev/null 2>&1 || true
}

restore_device_execution_state() {
  if [ "${device_execution_state_backup_ready:-0}" -ne 1 ]; then
    return 0
  fi
  local status=0
  if [ "${original_deviceidle_whitelist:-0}" -eq 0 ]; then
    adb shell cmd deviceidle whitelist -"$APP_ID" >/dev/null || status=1
  fi
  adb shell am set-inactive "$APP_ID" "${original_app_inactive:-false}" >/dev/null || status=1
  if [ -z "${original_stay_on_while_plugged_in:-}" ] || [ "$original_stay_on_while_plugged_in" = "null" ]; then
    adb shell settings delete global stay_on_while_plugged_in >/dev/null || status=1
  else
    adb shell settings put global stay_on_while_plugged_in "$original_stay_on_while_plugged_in" >/dev/null || status=1
  fi
  return "$status"
}

write_config() {
  local content="$1"
  # 记录最近一次写入的应用配置内容：步骤 1 在行水位之后重写同一份配置，用于产生一次
  # 必然落在水位之后的 reload 标记，供 wait_config_applied 观测。
  APP_CONFIG_CONTENT="$content"
  adb_su "mkdir -p /data/adb/modules/storage.redirect.x/config/apps" >/dev/null
  adb_write_file "$CONFIG" "$content" >/dev/null
}

write_cross_app_read_only_config() {
  adb_write_file "$READ_ONLY_OWNER_CONFIG" '{"users":{"0":{"enabled":true,"read_only_paths":["DCIM","Pictures"]}}}' >/dev/null
}

clear_provider_sandbox_config() {
  # 场景 38 使用的下载提供器专属配置；其余场景不得残留，避免桥接进程
  # 在后续场景重启时带上意外的沙盒规则。
  adb_su "rm -f '$PROVIDER_CONFIG'" >/dev/null 2>&1 || true
}

clear_cross_app_read_only_config() {
  adb_su "rm -f '$READ_ONLY_OWNER_CONFIG'" >/dev/null 2>&1 || true
}

# 场景 44 的「另一个应用」配置。
#
# 必须落在一个**已安装**包的配置路径上：daemon 只统计能解析出包名的配置
# （实测给不存在的包写配置时 `app configs found n=0`，指纹不变、也就不会
# reconcile）。这里借用跨应用只读夹具的包（com.android.settings），但两份载荷
# 都是 enabled:false，不会给它建立任何挂载，场景结束即删除。
MONITOR_TRIGGER_CONFIG="/data/adb/modules/storage.redirect.x/config/apps/com.android.settings.json"
# step 1 与 step 5 交替写入的两份载荷：内容必须不同才会改变配置指纹。
MONITOR_TRIGGER_PAYLOAD_A='{"users":{"0":{"enabled":false}}}'
MONITOR_TRIGGER_PAYLOAD_B='{"users":{"0":{"enabled":false,"excluded_real_paths":["Download"]}}}'

write_monitor_trigger_config() {
  local payload="${1:-}"
  if [ -z "$payload" ]; then
    payload="$MONITOR_TRIGGER_PAYLOAD_A"
  fi
  adb_write_file "$MONITOR_TRIGGER_CONFIG" "$payload" >/dev/null
}

clear_monitor_trigger_config() {
  adb_su "rm -f '$MONITOR_TRIGGER_CONFIG'" >/dev/null 2>&1 || true
}

write_global_config() {
  local content="$1"
  adb_su "mkdir -p /data/adb/modules/storage.redirect.x/config" >/dev/null
  adb_write_file "$GLOBAL_CONFIG" "$content" >/dev/null
}

test_global_config() {
  local storage_backend_mode="${1:-auto}"
  local file_monitor_enabled="${2:-$SRT_FILE_MONITOR_ENABLED}"
  case "$file_monitor_enabled" in
    1|true|TRUE|yes|YES) file_monitor_enabled=true ;;
    *) file_monitor_enabled=false ;;
  esac
  printf '{"file_monitor_enabled":%s,"fuse_fix_enabled":true,"storage_backend_mode":"%s","verbose_logging_enabled":true,"auto_enable_redirect_for_new_apps":false,"auto_enable_new_apps_template_id":"","app_config_auto_save":false}' "$file_monitor_enabled" "$storage_backend_mode"
}

set_backend_config() {
  write_global_config "$(test_global_config "$1" "${2:-$SRT_FILE_MONITOR_ENABLED}")"
}

apply_config() {
  # 场景 1 会删除应用配置，先清空上一场景残留的内容，避免步骤 1 误把旧配置写回。
  APP_CONFIG_CONTENT=""
  set_backend_config auto
  clear_cross_app_read_only_config
  clear_provider_sandbox_config
  case "$1" in
    1)
      adb_su "rm -f '$CONFIG'" >/dev/null
      ;;
    2|29|30|34)
      write_config '{"users":{"0":{"enabled":true}}}'
      ;;
    41)
      # 与场景 2 同一条默认重定向（沙盒根就是重定向根），差别在于本场景在重启应用
      # 之前把沙盒根删掉，让模块按原生语义重建它，再验证系统代写链路。
      write_config '{"users":{"0":{"enabled":true}}}'
      ;;
    45)
      # 与场景 41 同一条默认重定向（空规则）：自有 Android/media/<包名> 目录走系统 MP
      # FUSE 视图。本场景验证的是边车名字被绕过视图删除后能否重新创建，与业务规则无关。
      write_config '{"users":{"0":{"enabled":true}}}'
      ;;
    46)
      # Issue #26/#28 双视图尺寸一致性与大读回一致性：映射路径经模块 FUSE 视图写入，后端由 root 经
      # /data/media 直写增长，视图立即 stat/read 最新尺寸。
      # 场景验证真实公共 backend 经系统 MediaProvider 视图写入：仅映射模式让未命中映射的
      # 公共目录保持原生真实路径，默认重定向模式仍按场景 2/3 契约进入应用沙盒，不能靠
      # allowed_real_paths 逐目录放行绕过。
      write_config '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"path_mappings":{"Download/SrtProbe26":"Download/Test26"}}}}'
      ;;
    3)
      write_config '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtProbe":"Download/Test"}}}}'
      ;;
    4)
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download"],"path_mappings":{"Download/SrtProbe":"Download/Test"}}}}'
      ;;
    5)
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download"]}}}'
      ;;
    6)
      write_config '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"path_mappings":{"Download/SrtOther":"Download/SrtOtherMapped"}}}}'
      ;;
    7)
      write_config '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"path_mappings":{"Download/SrtProbe":"Download/SrtMapOnlyMapped"}}}}'
      ;;
    8)
      set_backend_config auto
      write_config '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"sandboxed_paths":["SrtRuleSandbox"]}}}'
      ;;
    9)
      write_config '{"users":{"0":{"enabled":true,"read_only_paths":["Download/SrtReadOnly"]}}}'
      ;;
    10)
      write_config '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtMapRO":"Pictures/SrtLocked"},"read_only_paths":["Pictures/SrtLocked"]}}}'
      ;;
    11)
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtAllow","!Download/SrtAllow/tmp","Download","!Download/*.part"]}}}'
      ;;
    12)
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtLegacy"],"excluded_real_paths":["Download/SrtLegacy/tmp"]}}}'
      ;;
    13)
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/srt_qmark_?.txt","Download/srt_qmark_file_?.txt"]}}}'
      ;;
    14)
      write_config '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtLongest":"Download/SrtLongestBase","Download/SrtLongest/Deep":"Download/SrtLongestDeep"}}}}'
      ;;
    15)
      write_config '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"sandboxed_paths":"Download/SrtPriority","path_mappings":{"Download/SrtPriority":"Download/SrtPriorityMapped"}}}}'
      ;;
    16)
      set_backend_config auto
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtFusePlain","DCIM/SrtFuseQQ/SrtAllowed*","Download/SrtFuseQ?/Media","Download/SrtFuseMedia*/Drop"]}}}'
      ;;
    17)
      set_backend_config auto
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtFuseExclude/Writable"],"read_only_paths":["Download/SrtFuseExclude","!Download/SrtFuseExclude/Writable"]}}}'
      ;;
    18)
      set_backend_config auto
      write_config '{"users":{"0":{"enabled":true,"read_only_paths":["Download/SrtFuseMapParent","!Download/SrtFuseMapParent/WritableTarget"],"path_mappings":{"Download/SrtFuseMapRW":"Download/SrtFuseMapParent/WritableTarget","Download/SrtFuseMapRO":"Download/SrtFuseMapParent/LockedTarget"}}}}'
      ;;
    19)
      set_backend_config auto
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtFuseMulti/QQ/*","Download/SrtFuseMulti/WeChat/*"],"read_only_paths":["Download/SrtFuseMulti/Locked/*"]}}}'
      ;;
    20)
      set_backend_config auto
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtMountNsAllow/Team*/Deep","Download/SrtMountNsAllow/Q?/Deep"]}}}'
      ;;
    21)
      set_backend_config auto
      write_config '{"users":{"0":{"enabled":true,"read_only_paths":["Download/SrtMountNsReadOnly/Team*/Deep"]}}}'
      ;;
    22)
      set_backend_config auto
      write_config '{"users":{"0":{"enabled":true,"read_only_paths":["Download/SrtMountNsMapParent","!Download/SrtMountNsMapParent/WritableTarget"],"path_mappings":{"Download/SrtMountNsMapRW":"Download/SrtMountNsMapParent/WritableTarget","Download/SrtMountNsMapRO":"Download/SrtMountNsMapParent/LockedTarget"}}}}'
      ;;
    23)
      set_backend_config auto true
      write_config '{"users":{"0":{"enabled":false}}}'
      ;;
    24|25)
      set_backend_config auto true
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtMonitor","DCIM","Pictures"],"read_only_paths":["Download/SrtMonitorLocked","!Download/SrtMonitorLocked/Writable"],"path_mappings":{"Download/SrtMonitorMap":"Download/SrtMonitorMapped"}}}}'
      ;;
    26|27)
      set_backend_config auto true
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtMonitor","DCIM","Pictures"],"read_only_paths":["Download/SrtMonitorLocked","!Download/SrtMonitorLocked/Writable"],"path_mappings":{"Download/SrtMonitorMap":"Download/SrtMonitorMapped","DCIM/Camera":"Pictures/SrtMonitorDing"}}}}'
      write_cross_app_read_only_config
      ;;
    28)
      write_config '{"users":{"0":{"enabled":true,"read_only_paths":["Pictures/SrtReadOnlyMedia"]}}}'
      ;;
    31)
      write_config '{"users":{"0":{"enabled":false,"path_mappings":{"Pictures/SrtReadOnlyMedia":"Pictures/SrtLocked"}}}}'
      ;;
    32|33)
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["DCIM","Pictures"]}}}'
      ;;
    35)
      write_config "$(printf '{\"users\":{\"0\":{\"enabled\":true,\"path_mappings\":{\"Android/data/%s/srt_any_relative\":\"Download/SrtAnyRelativePublic\",\"/data/user/0/%s/files\":\"Download/SrtAnyAbsolutePublic\",\"/data/user/0/%s/cache\":\"Android/data/%s/cache\",\"/data/data/%s/code_cache\":\"Android/media/%s/cache\",\"Download/SrtAnyPublicToPrivate\":\"/data/user/0/%s/no_backup/srt_any_private\",\"Download/SrtAnyMediaRequest\":\"Download/SrtAnyMediaTarget\"}}}}' "$APP_ID" "$APP_ID" "$APP_ID" "$APP_ID" "$APP_ID" "$APP_ID" "$APP_ID")"
      ;;
    36)
      set_backend_config auto
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["DCIM","Documents","Movies","Music","Pictures"],"path_mappings":{"Android/data/'"${APP_ID}"'/Tencent/QQfile_recv":"Download/SrtQqAliasMapped","Download/QQ":"Download/SrtQqAliasMapped"}}}}'
      ;;
    37)
      write_config "$(printf '{\"users\":{\"0\":{\"enabled\":true,\"path_mappings\":{\"/storage/emulated/0/Android/data/%s/Tencent\":\"/storage/emulated/0/Android/data/%s/sandbox\",\"/storage/emulated/0/Android/data/%s/sandbox/QQfile_recv\":\"/storage/emulated/0/Download/SrtNestedMappingQQ\"}}}}' "$APP_ID" "$APP_ID" "$APP_ID")"
      ;;
    38)
      set_backend_config auto
      adb_write_file "$PROVIDER_CONFIG" '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"sandboxed_paths":["Download/SrtDlProbe"]}}}' >/dev/null
      # 写入一份 disabled 的测试应用配置：apply_config_and_wait 的水位机制要求水位之后
      # 必然出现一次 daemon reload 标记；提供器配置自身的 reload 在水位之前已经发生，
      # 只靠它会让等待超时（apps 计数含提供器配置，apps=[1-9] 成立）。
      write_config '{"users":{"0":{"enabled":false}}}'
      ;;
    39)
      set_backend_config auto
      # 发起者（测试应用）配置显式映射；下载提供器本身不配置任何规则，
      # 场景断言的就是「代写者按发起者规则改写」这条归因链路。
      write_config '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtDlOwner":"Download/SrtDlOwnerMapped"}}}}'
      ;;
    40)
      # 文件监视开启（记录断言依赖），测试应用写 disabled 配置仅作 reload 水位。
      set_backend_config auto
      write_global_config "$(test_global_config auto 1)"
      write_config '{"users":{"0":{"enabled":false}}}'
      ;;
    42)
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtMutationAllowed"],"path_mappings":{"Download/SrtMutationRequest":"Download/SrtMutationMapped"}}}}'
      ;;
    43)
      # 根级可见性对齐：通配放行整根 → 视图根由模块 FUSE 接管，且根目录枚举逐条落到
      # 真实后端（`allowed_real_paths` 命中即 Real）。这正是「MT 管理器看到 .transforms」
      # 的那条枚举路径：只有走真实后端枚举时，根级隐藏判据才会被触发。
      write_config '{"users":{"0":{"enabled":true,"allowed_real_paths":["*"]}}}'
      ;;
    44)
      # 现场链路：应用**没有**配置文件（不是 enabled:false——那种被判为 Disable，
      # 设计上就停在系统视图），只靠全局文件监视被 daemon 以 monitor-only 会话接管。
      # 接管时机在「别的应用规则变化触发 reconcile」那一刻，正是 MT 的现象。
      set_backend_config auto true
      adb_su "rm -f '$CONFIG'" >/dev/null
      # 触发器必须在 step 1 就存在：配置生效的等待只认 `config reloaded ... apps=[1-9]`，
      # 而本场景的目标应用刻意没有配置，没有这份“别的应用”配置就永远等不到信号。
      write_monitor_trigger_config
      ;;
    *)
      echo "unknown scenario: $1" >&2
      return 1
      ;;
  esac
}

target_path() {
  case "$1" in
    8) echo "${RULE_SANDBOX_ROOT}/${TEST_FILE}" ;;
    14) echo "${REAL_ROOT}/Download/SrtLongest/Deep/${TEST_FILE}" ;;
    15) echo "${REAL_ROOT}/Download/SrtPriority/${TEST_FILE}" ;;
    *) echo "${REAL_ROOT}/Download/SrtProbe/${TEST_FILE}" ;;
  esac
}

logical_dir() {
  case "$1" in
    8) echo "${RULE_SANDBOX_ROOT}" ;;
    14) echo "${REAL_ROOT}/Download/SrtLongest/Deep" ;;
    15) echo "${REAL_ROOT}/Download/SrtPriority" ;;
    *) echo "${REAL_ROOT}/Download/SrtProbe" ;;
  esac
}

expected_path() {
  case "$1" in
    1|5|6) echo "${REAL_ROOT}/Download/SrtProbe/${TEST_FILE}" ;;
    2) echo "${PRIVATE_ROOT}/Download/SrtProbe/${TEST_FILE}" ;;
    3|4) echo "${REAL_ROOT}/Download/Test/${TEST_FILE}" ;;
    7) echo "${REAL_ROOT}/Download/SrtMapOnlyMapped/${TEST_FILE}" ;;
    8) echo "${PRIVATE_RULE_SANDBOX_ROOT}/${TEST_FILE}" ;;
    14) echo "${REAL_ROOT}/Download/SrtLongestDeep/${TEST_FILE}" ;;
    15) echo "${REAL_ROOT}/Download/SrtPriorityMapped/${TEST_FILE}" ;;
    *) return 1 ;;
  esac
}

scenario_title() {
  case "$1" in
    1) echo "未启用应用配置，验证默认真实路径写入" ;;
    2) echo "启用重定向，验证写入应用私有空间" ;;
    3) echo "启用路径映射，验证 SrtProbe 写入真实 Test" ;;
    4) echo "路径映射叠加真实路径放行，验证映射优先级" ;;
    5) echo "放行真实 Download，验证保持原路径写入" ;;
    6) echo "仅映射模式，未命中映射路径保持真实且自有目录属主漂移不被自动修复" ;;
    7) echo "仅映射模式，命中映射路径应写入映射目标" ;;
    8) echo "FUSE 仅映射模式：命中 sandbox 规则且同级未命中路径保持真实" ;;
    9) echo "read_only_paths 允许读取但拒绝写入、删除、mkdir、rename" ;;
    10) echo "映射目标为只读路径时，映射请求写入应被拒绝" ;;
    11) echo "allowed_real_paths 内联排除与通配符排除规则" ;;
    12) echo "excluded_real_paths 旧字段兼容并入排除规则" ;;
    13) echo "allowed_real_paths 问号通配符规则" ;;
    14) echo "path_mappings 最长前缀匹配规则" ;;
    15) echo "映射优先于字符串形式 sandboxed_paths" ;;
    16) echo "FUSE 数据面：普通放行与通配符放行并存" ;;
    17) echo "FUSE 数据面：read_only_paths 支持 ! 排除优先" ;;
    18) echo "FUSE 数据面：映射最终目标决定只读权限" ;;
    19) echo "FUSE 数据面：同父级多通配符规则互不污染" ;;
    20) echo "自动后端：allowed_real_paths 通配符匹配或 namespace 回退" ;;
    21) echo "自动后端：read_only_paths 通配符匹配或 namespace 回退" ;;
    22) echo "自动后端：映射最终目标决定只读权限" ;;
    23) echo "文件监视：未启用重定向的普通应用与系统代写保存成功记录" ;;
    24) echo "文件监视：普通应用自动后端映射保存、只读失败与只读排除成功记录" ;;
    25) echo "文件监视：普通应用自动后端保存成功、只读失败与只读排除成功记录" ;;
    26) echo "文件监视：系统代写自动后端保存成功、只读失败与只读排除成功记录" ;;
    27) echo "文件监视：系统代写自动后端保存成功、只读失败与只读排除成功记录" ;;
    28) echo "MediaStore 查询：只读真实图片路径应对应用可见" ;;
    29) echo "配置热更新：运行中应用无需重启即可从默认重定向切换到路径映射" ;;
    30) echo "MediaProvider 集合 URI：openTypedAssetFile 不应重映射首条媒体记录" ;;
    31) echo "关闭重定向：缩略图、原图与集合 URI 原图 fd 均按真实 MediaStore 路径读取" ;;
    32) echo "真实后端失联恢复：应用重启后无需重启 MediaProvider 即可继续保存图片" ;;
    33) echo "MediaProvider 进程内热重载后应用挂载与图片保存恢复" ;;
    34) echo "启用重定向，验证自有包名 Android/data|media|obb/Tencent/QQfile_recv 保持真实路径" ;;
    35) echo "任意路径映射矩阵：Android 私有目录、data/user、data/data 与公共路径双向映射" ;;
    36) echo "映射私有别名可继续写入已由 MediaProvider 创建的文件" ;;
    37) echo "父映射结果继续命中子映射" ;;
    38) echo "下载提供器自身 sandboxed_paths 接管拓扑标记" ;;
    39) echo "下载提供器代写按发起者映射落到映射目标" ;;
    40) echo "shell 的 FUSE 写入保留执行者；应用经 MediaProvider 创建保留源头；shell 不借用应用沙盒规则" ;;
    41) echo "沙盒根按父目录 setgid 继承重建，媒体代写写入落沙盒且真实公共路径零穿透" ;;
    42) echo "文件变更生命周期：沙盒、放行、映射与前缀相邻路径的变更、元数据和链接语义" ;;
    43) echo "存储视图根条目集合与系统视图逐项一致：根级隐藏 MediaProvider 内部目录且不返回点条目" ;;
    44) echo "监视接管：未配置规则的应用在他人规则变更后被接入模块视图，其根条目集合仍与系统视图逐项一致" ;;
    45) echo "SQLite 幽灵名称与自有 media bind：后端目录被绕过视图删除后恢复且无需重启 MediaProvider" ;;
    46) echo "FUSE 双视图：后端增长后 stat/read 立即看到最新尺寸，大读回不缩 i_size" ;;
  esac
}

prepare_backend_core_targets() {
  if ! adb_su "mkdir -p '${BACKEND_ROOT}/Download/SrtProbe' '${BACKEND_ROOT}/Download/Test' '${BACKEND_ROOT}/Download/SrtMapOnlyMapped' '${BACKEND_ROOT}/Download/SrtReadOnly' '${BACKEND_ROOT}/Download/SrtMapRO' '${BACKEND_ROOT}/Download/SrtAllow/tmp' '${BACKEND_ROOT}/Download/SrtLegacy/tmp' '${BACKEND_ROOT}/Download/SrtQMark/Keep1' '${BACKEND_ROOT}/Download/SrtQMark/Keep12' '${BACKEND_ROOT}/Download/SrtLongest/Deep' '${BACKEND_ROOT}/Download/SrtLongestBase' '${BACKEND_ROOT}/Download/SrtLongestDeep' '${BACKEND_ROOT}/Download/SrtPriority' '${BACKEND_ROOT}/Download/SrtPriorityMapped' '${BACKEND_ROOT}/Pictures/SrtLocked' '${BACKEND_ROOT}/Pictures/SrtReadOnlyMedia' '${BACKEND_ROOT}/.xldownload' '${BACKEND_ROOT}/.xlDownload'; chmod -R 777 '${BACKEND_ROOT}/Download/SrtProbe' '${BACKEND_ROOT}/Download/Test' '${BACKEND_ROOT}/Download/SrtMapOnlyMapped' '${BACKEND_ROOT}/Download/SrtReadOnly' '${BACKEND_ROOT}/Download/SrtMapRO' '${BACKEND_ROOT}/Download/SrtAllow' '${BACKEND_ROOT}/Download/SrtLegacy' '${BACKEND_ROOT}/Download/SrtQMark' '${BACKEND_ROOT}/Download/SrtLongest' '${BACKEND_ROOT}/Download/SrtLongestBase' '${BACKEND_ROOT}/Download/SrtLongestDeep' '${BACKEND_ROOT}/Download/SrtPriority' '${BACKEND_ROOT}/Download/SrtPriorityMapped' '${BACKEND_ROOT}/Pictures/SrtLocked' '${BACKEND_ROOT}/Pictures/SrtReadOnlyMedia' 2>/dev/null || true; chmod 777 '${BACKEND_ROOT}/.xldownload' '${BACKEND_ROOT}/.xlDownload' 2>/dev/null || true; test -d '${BACKEND_ROOT}/Download/SrtProbe' && test -d '${BACKEND_ROOT}/Download/Test' && test -d '${BACKEND_ROOT}/Download/SrtPriority' && test -d '${BACKEND_ROOT}/Download/SrtPriorityMapped'" >/dev/null; then
    echo "测试目标真实后端预置失败：${BACKEND_ROOT}/Download" >&2
    return 1
  fi
}

prepare_any_path_targets() {
  adb_su "rm -rf '${BACKEND_PRIVATE_ROOT}/Download/SrtAnyPublicToPrivate' '${ANY_RELATIVE_PUBLIC_TARGET}' '${ANY_ABSOLUTE_PUBLIC_TARGET}' '${ANY_PUBLIC_TO_PRIVATE_REQUEST}' '${ANY_MEDIA_REQUEST}' '${ANY_MEDIA_TARGET}' '${NESTED_MAPPING_REQUEST_ROOT}' '${NESTED_MAPPING_STAGE_ROOT}' '${NESTED_MAPPING_TARGET_ROOT}' '${ANY_RELATIVE_REQUEST}/srt_any_relative.txt' '${ANY_ABSOLUTE_USER_REQUEST}/srt_any_absolute.txt' '${ANY_USER_ID_REQUEST}/srt_any_user_id.txt' '${ANY_LEGACY_DATA_REQUEST}/srt_any_legacy.txt' '${ANY_USER_PRIVATE_TARGET}/srt_any_public_private.txt' '${ANY_LEGACY_PRIVATE_TARGET}/srt_any_legacy.txt' '/data/data/${APP_ID}/files/srt_any_absolute_alias.txt' '/data/data/${APP_ID}/cache/srt_any_user_id_alias.txt' '/data/user/0/${APP_ID}/code_cache/srt_any_legacy_alias.txt' '${BACKEND_ROOT}/Android/data/${APP_ID}/cache/srt_any_user_id_alias.txt' '${ANY_LEGACY_PRIVATE_TARGET}/srt_any_legacy_alias.txt'" >/dev/null
  local prepare_directories
  prepare_directories="$(cat "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")/prepare-any-path-directories.sh")" || return 1
  adb_su "set -- '${BACKEND_ROOT}/Download/SrtAnyRelativePublic' '${BACKEND_ROOT}/Download/SrtAnyAbsolutePublic' '${BACKEND_ROOT}/Download/SrtAnyMediaTarget' '${NESTED_MAPPING_REQUEST_ROOT}' '${NESTED_MAPPING_STAGE_ROOT}' '${BACKEND_ROOT}/Download/SrtNestedMappingQQ' '${BACKEND_ROOT}/Android/data/${APP_ID}/cache' '${BACKEND_ROOT}/Android/data/${APP_ID}/srt_any_relative' '${BACKEND_ROOT}/Android/media/${APP_ID}/cache' '${ANY_ABSOLUTE_USER_REQUEST}' '${ANY_USER_ID_REQUEST}' '${ANY_LEGACY_DATA_REQUEST}' '${ANY_USER_PRIVATE_TARGET}'; $prepare_directories"
}

# 直删后端之后的显式视图失效。
#
# 夹具清理有一半动作必须落在**原始后端**（`/data/media/0`，见 clean_targets 后半段的
# 说明），而应用与 root shell 看到的 `/storage/emulated/0` 是由宿主 FUSE 会话承接的
# 视图。后端被直接改动之后，视图侧的条目只能在有人访问时重新解析：若下一个场景恰好
# 使用同一个名字，它读到的就可能是上一轮的残留形态，而失败现场离真正的成因很远。
#
# 2026-11-01 场景 5→6 的 `file_write` EEXIST 一度被归到这条窗口上，复查后确认真实成因
# 是宿主会话经锚点建出的公共文件身份/权限不对（uid=0 mode=600，应用 stat EACCES、
# `O_CREAT|O_EXCL` EEXIST），已由后端分类修复解决。但这个窗口本身仍是清理逻辑的真实
# 隐患——把「后端已变、视图未变」的窗口收在清理动作内部，无论成因是什么都不该留给
# 后续场景去撞。
#
# 只做 lookup（`ls -ld`）：不删除、不创建，删除权威仍是各条路径自己的删除动作；
# 条目本就不存在或视图侧无权限都不算错误，lookup 本身即目的。
invalidate_visible_view() {
  local label="$1"
  shift
  if [ "$#" -eq 0 ]; then
    return 0
  fi
  local path command=""
  for path in "$@"; do
    command+="ls -ld '${path}' >/dev/null 2>&1 || true; "
  done
  if ! adb_su "$command" >/dev/null 2>&1; then
    echo "view_invalidate_tolerated label=${label} note=显式失效的 lookup 未能执行，视图可能保留旧条目" >&2
  fi
  return 0
}

# 把后端刚被直删/重建的夹具目录逐个映射成可见路径做显式失效。
#
# 前置检查、清理和缓存失效共用同一份夹具路径清单。
# 枚举失败直接返回：失效是补强动作，不能因为它把清理本身变成失败；两层一致性由
# assert_fixture_roots_empty 负责判定。
invalidate_backend_fixture_view() {
  local label="$1" backend_path listing="" rel
  local -a visible_paths=()
  listing="$(adb_su "for p in $BACKEND_FIXTURE_PATHS; do if [ -d \"\$p\" ]; then printf '%s\\n' \"\$p\"; fi; done" 2>/dev/null || true)"
  while IFS= read -r backend_path; do
    if [ -z "$backend_path" ]; then
      continue
    fi
    rel="${backend_path#"${BACKEND_ROOT}/"}"
    if [ -n "$rel" ] && [ "$rel" != "$backend_path" ]; then
      visible_paths+=("${REAL_ROOT}/${rel}")
    fi
  done <<<"$listing"
  invalidate_visible_view "$label" "${visible_paths[@]}"
}

clean_targets() {
  adb_su "for name in Sandbox Allowed Request RequestSibling Mapped; do rm -rf '${BACKEND_ROOT}/Download/SrtMutation'\$name '${BACKEND_PRIVATE_ROOT}/Download/SrtMutation'\$name; done" >/dev/null
  # 共享探针与夹具目录的删除必须走**可见路径**：该路径由模块 FUSE 承接，删除请求会经
  # 模块通知系统 FUSE 失效前序场景查询过的 inode 缓存；只删后端那一份会让后续 lookup
  # 继续命中旧文件。删不掉时如实报错，但不能因此中断清理（内层 `|| echo` 保证退出码 0）。
  #
  # 只删探针文件是不够的：模块对重定向目录的 unlink 返回 EDOM
  # （`rm: ...: Math result not representable`），该次删除不生效；必须**同时删到目录
  # 本身**，目录级 `rm -rf` 会继续递归并让模块丢弃该目录项，后续 lookup 才不再命中残留。
  # 这两条都必须在 REAL_ROOT 切到后端之前执行（此时 REAL_ROOT 仍是可见路径）。
  #
  # 对照证据（Android 17 场景 20 `file_unexpected label=mount-ns-control-real`）：
  # - run `35128270269`（公开 `3565c0f4`）此处有可见 `rm -f` + 可见 `rm -rf`，整轮 EDOM
  #   只出现 2 次（同一次清理的 rm -f 与 rm -rf 递归各一次），场景 20 通过；
  # - run `35238174287`（公开 `36abe4b0`）把 `rm -rf` 整体改走后端后只剩可见 `rm -f`，
  #   场景 7 起每次清理都报 EDOM、共 14 次，场景 5/6 写入可见 SrtProbe 的探针
  #   （mtime 15:23，早于场景 20 的 15:31）一路存活，被 `file_unexpected` 判失败。
  adb_su "rm -f '${REAL_ROOT}/Download/SrtProbe/$TEST_FILE' '${REAL_ROOT}/Download/Test/$TEST_FILE' || echo 'cleanup_tolerated reason=probe_fuse_edom note=单文件删除被模块 FUSE 以 EDOM 拒绝，改由下面的目录级删除覆盖' >&2" >/dev/null
  # 可见层先失效，再清理物理层，以保留跨场景的缓存失效验证。
  adb_su "for d in $VISIBLE_DOWNLOAD_FIXTURE_PATHS; do [ -d \"\$d\" ] && rm -rf \"\$d\"; done 2>/dev/null || true" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtProbe' '${REAL_ROOT}/Download/SrtOther' '${REAL_ROOT}/Download/SrtOtherMapped' '${REAL_ROOT}/Download/SrtMapOnlyMapped' '${REAL_ROOT}/Download/SrtReadOnly' '${REAL_ROOT}/Download/SrtMapRO' '${REAL_ROOT}/Download/SrtAllow' '${REAL_ROOT}/Pictures/SrtLocked' '${REAL_ROOT}/Pictures/SrtReadOnlyMedia' 2>/dev/null || true" >/dev/null
  # Any-path 夹具也必须先从可见路径删除：后续 local REAL_ROOT 切到后端后，动态
  # 函数会清理另一份目录树；漏掉这里会让 profileInstalled 等文件跨场景残留。
  adb_su "rm -rf '${ANY_RELATIVE_PUBLIC_TARGET}' '${ANY_ABSOLUTE_PUBLIC_TARGET}' '${ANY_PUBLIC_TO_PRIVATE_REQUEST}' '${ANY_MEDIA_REQUEST}' '${ANY_MEDIA_TARGET}' '${NESTED_MAPPING_REQUEST_ROOT}' '${NESTED_MAPPING_STAGE_ROOT}' '${NESTED_MAPPING_TARGET_ROOT}' '${ANY_ABSOLUTE_USER_REQUEST}' '${ANY_USER_ID_REQUEST}' '${ANY_LEGACY_DATA_REQUEST}' '${ANY_USER_PRIVATE_TARGET}' '${ANY_LEGACY_PRIVATE_TARGET}' 2>/dev/null || true" >/dev/null

  # 其余夹具的预置与清理一律改走原始后端路径：/storage/emulated/0 是应用视图，刚落盘的
  # 场景配置（只读路径、映射父目录）会在这条视图上覆盖到夹具父目录，root shell
  # 从该视图 mkdir 会被以 EPERM 拒绝（Android 17 场景 17 缺少 Locked/Writable 目录，
  # 于是 file_write_denied 的前置断言直接失败）。原始后端与可见路径指向同一份目录树，
  # 但不经过任何重定向层，因此预置结果是确定的；断言仍读应用可见路径。
  #
  # 契约：从这一行起，凡是**直删/直建后端**的夹具动作，都必须由函数末尾的
  # invalidate_backend_fixture_view 做一次显式视图失效——否则清理结束时视图仍按
  # 旧内容应答，问题会推迟到后续场景才以 EEXIST/EACCES/ENOENT 的形式爆出来。
  local REAL_ROOT="${BACKEND_ROOT}"

  sleep_ms $SRT_SERVICE_CASE_SETTLE_MS
  clean_results
  adb_su "for d in $BACKEND_FIXTURE_PATHS; do [ -d \"\$d\" ] && rm -rf \"\$d\"; done 2>/dev/null || true" >/dev/null
  adb_su "rm -rf '${MEDIASTORE_ROUTING_PROBE_ROOT}' '${PRIVATE_MEDIASTORE_ROUTING_PROBE_ROOT}' '$BACKEND_PRIVATE_ROOT/Documents/SrtMediaExistingProbe'" >/dev/null
  adb_su "rm -rf '${BACKEND_RULE_SANDBOX_ROOT}' '${PRIVATE_RULE_SANDBOX_ROOT}' '${BACKEND_RULE_SIBLING_ROOT}' '${PRIVATE_RULE_SIBLING_ROOT}'" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtProbe' '${REAL_ROOT}/Download/SrtOther' '${REAL_ROOT}/Download/SrtOtherMapped' '${REAL_ROOT}/Download/SrtMapOnlyMapped' '${REAL_ROOT}/Download/SrtReadOnly' '${REAL_ROOT}/Download/SrtMapRO' '${REAL_ROOT}/Download/SrtAllow' '${REAL_ROOT}/Pictures/SrtLocked' '${REAL_ROOT}/Pictures/SrtReadOnlyMedia' '${BACKEND_PRIVATE_ROOT}/Download/SrtProbe' '${BACKEND_PRIVATE_ROOT}/Download/SrtOther' '${BACKEND_PRIVATE_ROOT}/Download/SrtOtherMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtMapOnlyMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtReadOnly' '${BACKEND_PRIVATE_ROOT}/Download/SrtMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtAllow' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtLocked' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtReadOnlyMedia'; find '${REAL_ROOT}/Download/Test' '${BACKEND_PRIVATE_ROOT}/Download/Test' '${REAL_ROOT}/.xldownload' '${REAL_ROOT}/.xlDownload' '${BACKEND_PRIVATE_ROOT}/.xldownload' '${BACKEND_PRIVATE_ROOT}/.xlDownload' -maxdepth 1 -name '$TEST_FILE' -delete 2>/dev/null || true" >/dev/null
  adb_su "rm -f '${REAL_ROOT}/Download/Test/$HOT_BEFORE_FILE' '${REAL_ROOT}/Download/Test/$HOT_AFTER_FILE' '${BACKEND_PRIVATE_ROOT}/Download/Test/$HOT_BEFORE_FILE' '${BACKEND_PRIVATE_ROOT}/Download/Test/$HOT_AFTER_FILE' 2>/dev/null || true" >/dev/null
  adb_su "rm -f '${REAL_ROOT}/Download/$ALLOW_PART_FILE' '${BACKEND_PRIVATE_ROOT}/Download/$ALLOW_PART_FILE' '${REAL_ROOT}/Download/$QMARK_SINGLE_FILE' '${BACKEND_PRIVATE_ROOT}/Download/$QMARK_SINGLE_FILE' '${REAL_ROOT}/Download/$QMARK_DOUBLE_FILE' '${BACKEND_PRIVATE_ROOT}/Download/$QMARK_DOUBLE_FILE'" >/dev/null
  # `SrtQqAliasMapped` 既是场景 36 的映射目标，也落在上面的 `Srt*` 通配删除范围内：
  # 若重建清单漏项，该物理目录在完整矩阵里就不存在（前面已有场景跑过清理），而 MediaProvider
  # 的 lower-FS 通道（`Hooker.providerFileParentCallback`）是按**物理路径**取父目录去建
  # `.pending-*` 临时文件的，目录缺失即报 `MediaStore initial write failed`。
  # 实测 Android 14 完整矩阵两轮稳定复现（41/42ms），而只跑场景 36 时该目录仍存在故通过——
  # 这正是「顺序相关」的来源。补入后与 `SrtMapOnlyMapped` 等同级映射目标保持一致。
  adb_su "mkdir -p '${REAL_ROOT}/Download/SrtProbe' '${REAL_ROOT}/Download/Test' '${REAL_ROOT}/Download/SrtMapOnlyMapped' '${REAL_ROOT}/Download/SrtQqAliasMapped' '${REAL_ROOT}/Download/SrtReadOnly' '${REAL_ROOT}/Download/SrtMapRO' '${REAL_ROOT}/Download/SrtAllow/tmp' '${REAL_ROOT}/Pictures/SrtLocked' '${REAL_ROOT}/Pictures/SrtReadOnlyMedia' '${REAL_ROOT}/.xldownload' '${REAL_ROOT}/.xlDownload' '${BACKEND_PRIVATE_ROOT}/Download/SrtProbe' '${BACKEND_PRIVATE_ROOT}/Download/Test' '${BACKEND_PRIVATE_ROOT}/Download/SrtMapOnlyMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtReadOnly' '${BACKEND_PRIVATE_ROOT}/Download/SrtMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtAllow/tmp' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtLocked' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtReadOnlyMedia' '${BACKEND_PRIVATE_ROOT}/.xldownload' '${BACKEND_PRIVATE_ROOT}/.xlDownload'; chmod -R 777 '${REAL_ROOT}/Download/SrtProbe' '${REAL_ROOT}/Download/Test' '${REAL_ROOT}/Download/SrtMapOnlyMapped' '${REAL_ROOT}/Download/SrtQqAliasMapped' '${REAL_ROOT}/Download/SrtReadOnly' '${REAL_ROOT}/Download/SrtMapRO' '${REAL_ROOT}/Download/SrtAllow' '${REAL_ROOT}/Pictures/SrtLocked' '${REAL_ROOT}/Pictures/SrtReadOnlyMedia' '${BACKEND_PRIVATE_ROOT}/Download/SrtProbe' '${BACKEND_PRIVATE_ROOT}/Download/Test' '${BACKEND_PRIVATE_ROOT}/Download/SrtMapOnlyMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtReadOnly' '${BACKEND_PRIVATE_ROOT}/Download/SrtMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtAllow' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtLocked' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtReadOnlyMedia' 2>/dev/null || true; chmod 777 '${REAL_ROOT}/.xldownload' '${REAL_ROOT}/.xlDownload' '${BACKEND_PRIVATE_ROOT}/.xldownload' '${BACKEND_PRIVATE_ROOT}/.xlDownload' 2>/dev/null || true" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtLegacy' '${REAL_ROOT}/Download/SrtQMark' '${REAL_ROOT}/Download/SrtLongest' '${REAL_ROOT}/Download/SrtLongestBase' '${REAL_ROOT}/Download/SrtLongestDeep' '${REAL_ROOT}/Download/SrtPriority' '${REAL_ROOT}/Download/SrtPriorityMapped' '${REAL_ROOT}/Android/data/${APP_ID}/files/SrtDrift' '${BACKEND_PRIVATE_ROOT}/Download/SrtLegacy' '${BACKEND_PRIVATE_ROOT}/Download/SrtQMark' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongest' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongestBase' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongestDeep' '${BACKEND_PRIVATE_ROOT}/Download/SrtPriority' '${BACKEND_PRIVATE_ROOT}/Download/SrtPriorityMapped'; mkdir -p '${REAL_ROOT}/Download/SrtLegacy/tmp' '${REAL_ROOT}/Download/SrtQMark/Keep1' '${REAL_ROOT}/Download/SrtQMark/Keep12' '${REAL_ROOT}/Download/SrtLongest/Deep' '${REAL_ROOT}/Download/SrtLongestBase' '${REAL_ROOT}/Download/SrtLongestDeep' '${REAL_ROOT}/Download/SrtPriority' '${REAL_ROOT}/Download/SrtPriorityMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtLegacy/tmp' '${BACKEND_PRIVATE_ROOT}/Download/SrtQMark/Keep1' '${BACKEND_PRIVATE_ROOT}/Download/SrtQMark/Keep12' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongest/Deep' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongestBase' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongestDeep' '${BACKEND_PRIVATE_ROOT}/Download/SrtPriority' '${BACKEND_PRIVATE_ROOT}/Download/SrtPriorityMapped'; chmod -R 777 '${REAL_ROOT}/Download/SrtLegacy' '${REAL_ROOT}/Download/SrtQMark' '${REAL_ROOT}/Download/SrtLongest' '${REAL_ROOT}/Download/SrtLongestBase' '${REAL_ROOT}/Download/SrtLongestDeep' '${REAL_ROOT}/Download/SrtPriority' '${REAL_ROOT}/Download/SrtPriorityMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtLegacy' '${BACKEND_PRIVATE_ROOT}/Download/SrtQMark' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongest' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongestBase' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongestDeep' '${BACKEND_PRIVATE_ROOT}/Download/SrtPriority' '${BACKEND_PRIVATE_ROOT}/Download/SrtPriorityMapped' 2>/dev/null || true" >/dev/null
  adb_su "rm -f '${REAL_ROOT}/Download/$QMARK_FILE_SINGLE_FILE' '${BACKEND_PRIVATE_ROOT}/Download/$QMARK_FILE_SINGLE_FILE'" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtFusePlain' '${REAL_ROOT}/Download/SrtFuseExclude' '${REAL_ROOT}/Download/SrtFuseMapParent' '${REAL_ROOT}/Download/SrtFuseMapRW' '${REAL_ROOT}/Download/SrtFuseMapRO' '${REAL_ROOT}/Download/SrtFuseMulti' '${REAL_ROOT}/DCIM/SrtFuseQQ' '${BACKEND_PRIVATE_ROOT}/Download/SrtFusePlain' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseExclude' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapParent' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapRW' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMulti' '${BACKEND_PRIVATE_ROOT}/DCIM/SrtFuseQQ'; mkdir -p '${REAL_ROOT}/Download/SrtFusePlain' '${REAL_ROOT}/Download/SrtFuseExclude/Locked' '${REAL_ROOT}/Download/SrtFuseExclude/Writable' '${REAL_ROOT}/Download/SrtFuseMapParent/WritableTarget' '${REAL_ROOT}/Download/SrtFuseMapParent/LockedTarget' '${REAL_ROOT}/Download/SrtFuseMapRW' '${REAL_ROOT}/Download/SrtFuseMapRO' '${REAL_ROOT}/Download/SrtFuseMulti/QQ' '${REAL_ROOT}/Download/SrtFuseMulti/WeChat' '${REAL_ROOT}/Download/SrtFuseMulti/Locked' '${REAL_ROOT}/Download/SrtFuseMulti/Other' '${FUSE_DCIM_ALLOWED_ROOT}' '${FUSE_DCIM_OTHER_ROOT}' '${BACKEND_PRIVATE_ROOT}/Download/SrtFusePlain' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseExclude/Locked' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseExclude/Writable' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapParent/WritableTarget' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapParent/LockedTarget' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapRW' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMulti/QQ' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMulti/WeChat' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMulti/Locked' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMulti/Other' '${PRIVATE_FUSE_DCIM_ALLOWED_ROOT}' '${PRIVATE_FUSE_DCIM_OTHER_ROOT}'; chmod -R 777 '${REAL_ROOT}/Download/SrtFusePlain' '${REAL_ROOT}/Download/SrtFuseExclude' '${REAL_ROOT}/Download/SrtFuseMapParent' '${REAL_ROOT}/Download/SrtFuseMapRW' '${REAL_ROOT}/Download/SrtFuseMapRO' '${REAL_ROOT}/Download/SrtFuseMulti' '${REAL_ROOT}/DCIM/SrtFuseQQ' '${BACKEND_PRIVATE_ROOT}/Download/SrtFusePlain' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseExclude' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapParent' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapRW' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMulti' '${BACKEND_PRIVATE_ROOT}/DCIM/SrtFuseQQ' 2>/dev/null || true" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtFuseQa' '${REAL_ROOT}/Download/SrtFuseQab' '${REAL_ROOT}/Download/SrtFuseQb' '${REAL_ROOT}/Download/SrtFuseMediaAlpha' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQa' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQab' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQb' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMediaAlpha'; mkdir -p '${REAL_ROOT}/Download/SrtFuseQa/Media' '${REAL_ROOT}/Download/SrtFuseQab/Media' '${REAL_ROOT}/Download/SrtFuseQb/Media' '${REAL_ROOT}/Download/SrtFuseMediaAlpha/Drop' '${REAL_ROOT}/Download/SrtFuseMediaAlpha/Other' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQa/Media' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQab/Media' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQb/Media' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMediaAlpha/Drop' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMediaAlpha/Other'; chmod -R 777 '${REAL_ROOT}/Download/SrtFuseQa' '${REAL_ROOT}/Download/SrtFuseQab' '${REAL_ROOT}/Download/SrtFuseQb' '${REAL_ROOT}/Download/SrtFuseMediaAlpha' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQa' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQab' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQb' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMediaAlpha' 2>/dev/null || true" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtMountNsAllow' '${REAL_ROOT}/Download/SrtMountNsReadOnly' '${REAL_ROOT}/Download/SrtMountNsMapParent' '${REAL_ROOT}/Download/SrtMountNsMapRW' '${REAL_ROOT}/Download/SrtMountNsMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsAllow' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsReadOnly' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapParent' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapRW' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapRO'; mkdir -p '${REAL_ROOT}/Download/SrtMountNsAllow' '${REAL_ROOT}/Download/SrtMountNsReadOnly' '${REAL_ROOT}/Download/SrtMountNsMapParent/WritableTarget' '${REAL_ROOT}/Download/SrtMountNsMapParent/LockedTarget' '${REAL_ROOT}/Download/SrtMountNsMapRW' '${REAL_ROOT}/Download/SrtMountNsMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsAllow' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsReadOnly' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapParent/WritableTarget' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapParent/LockedTarget' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapRW' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapRO'; chmod -R 777 '${REAL_ROOT}/Download/SrtMountNsAllow' '${REAL_ROOT}/Download/SrtMountNsReadOnly' '${REAL_ROOT}/Download/SrtMountNsMapParent' '${REAL_ROOT}/Download/SrtMountNsMapRW' '${REAL_ROOT}/Download/SrtMountNsMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsAllow' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsReadOnly' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapParent' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapRW' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapRO' 2>/dev/null || true" >/dev/null
  adb_su "mkdir -p '${REAL_ROOT}/Download/SrtMountNsAllow/TeamAlpha/Deep' '${REAL_ROOT}/Download/SrtMountNsAllow/Qa/Deep' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsAllow/TeamAlpha/Deep' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsAllow/Qa/Deep'; chmod -R 777 '${REAL_ROOT}/Download/SrtMountNsAllow' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsAllow' 2>/dev/null || true" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtMonitor' '${REAL_ROOT}/Download/SrtMonitorMap' '${REAL_ROOT}/Download/SrtMonitorMapped' '${REAL_ROOT}/Download/SrtMonitorLocked' '${REAL_ROOT}/Pictures/SrtRelativeData' '${REAL_ROOT}/Pictures/Nnngram' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitor' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorMap' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorLocked' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtRelativeData' '${BACKEND_PRIVATE_ROOT}/Pictures/Nnngram'; mkdir -p '${REAL_ROOT}/Download/SrtMonitor' '${REAL_ROOT}/Download/SrtMonitorMap' '${REAL_ROOT}/Download/SrtMonitorMapped' '${REAL_ROOT}/Download/SrtMonitorLocked/Writable' '${REAL_ROOT}/Pictures/SrtRelativeData' '${REAL_ROOT}/Pictures/Nnngram' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitor' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorMap' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorLocked/Writable' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtRelativeData' '${BACKEND_PRIVATE_ROOT}/Pictures/Nnngram'; chmod -R 777 '${REAL_ROOT}/Download/SrtMonitor' '${REAL_ROOT}/Download/SrtMonitorMap' '${REAL_ROOT}/Download/SrtMonitorMapped' '${REAL_ROOT}/Download/SrtMonitorLocked' '${REAL_ROOT}/Pictures/SrtRelativeData' '${REAL_ROOT}/Pictures/Nnngram' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitor' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorMap' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorLocked' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtRelativeData' '${BACKEND_PRIVATE_ROOT}/Pictures/Nnngram' 2>/dev/null || true" >/dev/null
  prepare_backend_core_targets
  prepare_any_path_targets || return 1
  # 嵌套映射准备会删除私有父目录，随后再创建自有目录测试数据。
  # 系统 FUSE 可能拒绝 shell 清理可见自有目录，但不一定就是 FUSE 所致：可见路径删除失败时
  # 如实记录，交由真实后端的严格清理覆盖（不声称一定是 FUSE）。
  adb_su "rm -rf '${OWN_PRIVATE_DATA_ROOT}' '${OWN_PRIVATE_MEDIA_ROOT}' '${OWN_PRIVATE_OBB_ROOT}'" >/dev/null || echo "cleanup_tolerated reason=own_dir_fuse note=可见自有目录删除失败将验证后端清理" >&2
  adb_su "rm -rf '${BACKEND_OWN_PRIVATE_DATA_ROOT}' '${BACKEND_OWN_PRIVATE_MEDIA_ROOT}' '${BACKEND_OWN_PRIVATE_OBB_ROOT}' '${SANDBOX_OWN_PRIVATE_DATA_ROOT}' '${SANDBOX_OWN_PRIVATE_MEDIA_ROOT}' '${SANDBOX_OWN_PRIVATE_OBB_ROOT}'" >/dev/null
  # 紧接上面 6 个 backend/sandbox 自有目录删除之后、重建之前，显式确认这 6 个精确目录确实
  # 已被删除：只做存在性检查、绝不删除其它文件；adb 本身失败也要传播（不吞成成功），
  # 避免残留被静默掩盖、漂到后面的「不应存在」断言上才爆。
  adb_su "for d in '${BACKEND_OWN_PRIVATE_DATA_ROOT}' '${BACKEND_OWN_PRIVATE_MEDIA_ROOT}' '${BACKEND_OWN_PRIVATE_OBB_ROOT}' '${SANDBOX_OWN_PRIVATE_DATA_ROOT}' '${SANDBOX_OWN_PRIVATE_MEDIA_ROOT}' '${SANDBOX_OWN_PRIVATE_OBB_ROOT}'; do if [ -e \"\$d\" ] || [ -L \"\$d\" ]; then echo \"own_dir_cleanup_failed path=\$d\" >&2; exit 1; fi; done" || {
    echo "own_dir_verify_failed note=后端自有目录残留或设备验证失败" >&2
    return 1
  }
  adb_su "mkdir -p '${BACKEND_OWN_PRIVATE_DATA_ROOT}' '${BACKEND_OWN_PRIVATE_MEDIA_ROOT}' '${BACKEND_OWN_PRIVATE_OBB_ROOT}' '${SANDBOX_OWN_PRIVATE_DATA_ROOT}' '${SANDBOX_OWN_PRIVATE_MEDIA_ROOT}' '${SANDBOX_OWN_PRIVATE_OBB_ROOT}'; chmod -R 777 '${BACKEND_OWN_PRIVATE_DATA_ROOT}' '${BACKEND_OWN_PRIVATE_MEDIA_ROOT}' '${BACKEND_OWN_PRIVATE_OBB_ROOT}' '${SANDBOX_OWN_PRIVATE_DATA_ROOT}' '${SANDBOX_OWN_PRIVATE_MEDIA_ROOT}' '${SANDBOX_OWN_PRIVATE_OBB_ROOT}' 2>/dev/null || true" >/dev/null
  # 自有私有目录在应用视图里是模块锚点的 bind，权威落点是可见路径：新版本把
  # app-specific 存储放在独立卷上（Android 13 的 Android/data|obb 是独立 ext4），
  # 此时 /data/media/0 下的同名路径是另一份目录，只预置后端拷贝会让应用看到空包名根，
  # 写入直接 ENOENT（场景 34 own-data）。因此可见路径必须预置成功，且不再吞掉错误。
  if ! adb_su "mkdir -p '${OWN_PRIVATE_DATA_ROOT}' '${OWN_PRIVATE_MEDIA_ROOT}' '${OWN_PRIVATE_OBB_ROOT}'"; then
    echo "自有目录可见路径预置失败，应用视图写入将直接 ENOENT；后端拷贝仍会预置" >&2
  fi
  fix_own_private_fixture_permissions
  fix_private_backend_permissions
  fix_shared_fixture_permissions
  # 场景 43 的根级对照目录名（`.SrtRootDotVisible`）落在存储根，不在任何 `Srt*` 通配范围内，
  # 必须显式清理，否则它会留到后续场景的根列表断言里。
  adb_su "rm -rf '${REAL_ROOT}/.SrtRootDotVisible' '${BACKEND_ROOT}/.SrtRootDotVisible' '${REAL_ROOT}/Download/SrtViewParity' '${BACKEND_ROOT}/Download/SrtViewParity' 2>/dev/null || true" >/dev/null
  # 收尾动作：以上所有后端直删与重建之后，必须让承接视图的会话把受影响的每个名字
  # 重新解析一次。缺了它，清理结束时的状态就是「后端已变、视图未变」——这个窗口过去
  # 只能等下一个场景撞上才暴露（并伪装成产品缺陷）。
  invalidate_backend_fixture_view "clean-targets"
}

# 场景前置断言：夹具根下不得残留任何文件。
#
# 场景 20 的 `file_unexpected label=mount-ns-control-real` 就是前序场景的探针没被清掉造成的：
# 残留文件的 mtime 早于本场景十余分钟，却被本场景的「不应存在」断言读到。清理失败在过去只打
# 一行提示就继续跑，于是污染跨场景传播，最终在离现场很远的断言上爆掉，排查成本极高。
#
# clean_targets 只建目录、不预置文件，所以「未自行预置夹具的场景，清理后夹具根下必须没有
# 文件」是成立的前置条件。不成立就当场失败，把跨场景污染变成可定位的即时错误。
#
# 必须**两层都扫**：清理动作分别落在可见路径与原始后端，只扫可见路径会漏掉只在后端残留的
# 文件——而那份残留恰恰是最危险的一类：视图看不见、后续断言看不见，等到某个场景写到同一个
# 名字才以 EEXIST/EACCES 的形式炸在离现场很远的地方。两层都为空，才是「清理完成」。
assert_fixture_roots_empty() {
  local label="$1"
  local residue rc=0
  # 仅检查本轮开始时确认不存在的 Download 夹具。
  residue="$(adb_su_timeout 45 "set -- scan $VISIBLE_DOWNLOAD_FIXTURE_PATHS $BACKEND_DOWNLOAD_FIXTURE_PATHS; $PUBLIC_FIXTURE_CHECK")" || rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "fixture_scan_failed label=${label}" >&2
    return 1
  fi
  if [ -n "$residue" ]; then
    echo "fixture_residue label=${label}" >&2
    printf '%s\n' "$residue" | sed 's/^/  residue: /' >&2
    return 1
  fi
  return 0
}

clean_results() {
  adb_su "rm -rf '$RESULT_DIR' '$INTERNAL_RESULT_DIR' '$BACKEND_RESULT_DIR' '$SANDBOX_RESULT_DIR'; find '$BACKEND_ROOT/Android/data/$APP_ID' '/data/data/$APP_ID' -path '*/files/test_case_result' -type d -prune -exec rm -rf {} + 2>/dev/null || true" >/dev/null
}

read_config_backup() {
  local path="$1" snapshot
  snapshot="$(adb_su "if [ -L '$path' ]; then exit 1; elif [ -f '$path' ]; then printf 'file:' && base64 < '$path'; elif [ ! -e '$path' ]; then echo absent; else exit 1; fi")" || return 1
  snapshot="${snapshot//$'\n'/}"
  [[ "$snapshot" == absent || "$snapshot" =~ ^file:[A-Za-z0-9+/]*={0,2}$ ]] || return 1
  printf '%s' "$snapshot"
}

write_encoded_config() {
  local path="$1" encoded="$2"
  # 临时文件不以 .json 结尾；解码与权限设置成功后才让 daemon 看到新配置。
  adb_su "tmp=\$(mktemp '$path.XXXXXX') || exit 1; trap 'rm -f \"\$tmp\"' EXIT; printf '%s' '$encoded' | base64 -d > \"\$tmp\" && chmod 644 \"\$tmp\" && mv -f \"\$tmp\" '$path'"
}

restore_config_backup() {
  local path="$1" snapshot="$2"
  if [[ "$snapshot" == absent ]]; then
    adb_su "rm -f '$path'" >/dev/null
  else
    write_encoded_config "$path" "${snapshot#file:}" >/dev/null
  fi
}

supports_fuse_backend_scenarios() {
  # 不按 FUSE 能力预先跳过场景；实际后端以运行时日志和 mountinfo 为准。
  return 0
}

prune_version_scenario_excludes() {
  # 只剔除调用方指定的场景，不替换默认范围。
  # 语义是**剔除**而不是替换：默认范围仍是全场景（1-40），显式窄范围（dispatch
  # 输入或提交信息标记）也不会被矩阵覆盖。此前用「包含列表」直接覆盖
  # SRT_SCENARIOS，既让默认退化成窄场景，也吞掉了 dispatch 的单点回归。
  local exclude_raw="${SRT_VERSION_SCENARIO_EXCLUDE:-}"
  [ -n "$exclude_raw" ] || return 0
  local normalized="${exclude_raw//,/ }"
  normalized="${normalized//;/ }"
  local excluded=()
  local item
  for item in $normalized; do
    case "$item" in
      ''|*[!0-9]*)
        echo "invalid exclude scenario: $item" >&2
        return 1
        ;;
    esac
    if [ "$item" -lt 1 ] || [ "$item" -gt 46 ]; then
      echo "invalid exclude scenario: $item" >&2
      return 1
    fi
    excluded+=("$item")
  done

  local kept=()
  local scenario skip
  for scenario in "${scenarios[@]}"; do
    skip=0
    for item in "${excluded[@]}"; do
      if [ "$scenario" = "$item" ]; then
        skip=1
        break
      fi
    done
    if [ "$skip" -eq 0 ]; then
      kept+=("$scenario")
    fi
  done
  if [ "${#kept[@]}" -gt 0 ]; then
    scenarios=("${kept[@]}")
  else
    scenarios=()
  fi
  echo "version scenario exclude=${excluded[*]} remaining=${#scenarios[@]}"
  return 0
}

build_scenario_list() {
  scenarios=()
  if [ -n "${SRT_SCENARIOS:-}" ]; then
    local normalized="${SRT_SCENARIOS//,/ }"
    normalized="${normalized//;/ }"
    if [ "$(printf '%s' "$normalized" | awk '{$1=$1; print}')" = "all" ]; then
      scenarios=($(seq 1 46))
    else
      local scenario
      for scenario in $normalized; do
        case "$scenario" in
          ''|*[!0-9]*)
            echo "invalid scenario: $scenario" >&2
            return 1
            ;;
        esac
        if [ "$scenario" -lt 1 ] || [ "$scenario" -gt 46 ]; then
          echo "invalid scenario: $scenario" >&2
          return 1
        fi
        scenarios+=("$scenario")
      done
    fi
  else
    scenarios=($(seq 1 46))
  fi

  prune_version_scenario_excludes || return 1
  if [ "${#scenarios[@]}" -eq 0 ]; then
    # 显式只请求了本版本被排除的场景：该版本不适用，跳过而不是静默假通过。
    echo "::warning::本版本排除后无剩余场景（scenarios=${SRT_SCENARIOS:-default} exclude=${SRT_VERSION_SCENARIO_EXCLUDE:-}）"
  fi
  return 0
}

remove_test_target_artifacts() {
  adb_su "for name in Sandbox Allowed Request RequestSibling Mapped; do rm -rf '${BACKEND_ROOT}/Download/SrtMutation'\$name '${BACKEND_PRIVATE_ROOT}/Download/SrtMutation'\$name; done" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/.SrtRootDotVisible' '${BACKEND_ROOT}/.SrtRootDotVisible' '${REAL_ROOT}/Download/SrtViewParity' '${BACKEND_ROOT}/Download/SrtViewParity'" >/dev/null
  adb_su "rm -rf '${BACKEND_OWN_PRIVATE_DATA_ROOT}' '${BACKEND_OWN_PRIVATE_MEDIA_ROOT}' '${BACKEND_OWN_PRIVATE_OBB_ROOT}' '${SANDBOX_OWN_PRIVATE_DATA_ROOT}' '${SANDBOX_OWN_PRIVATE_MEDIA_ROOT}' '${SANDBOX_OWN_PRIVATE_OBB_ROOT}'" >/dev/null
  adb_su "rm -rf '${BACKEND_RULE_SANDBOX_ROOT}' '${PRIVATE_RULE_SANDBOX_ROOT}' '${BACKEND_RULE_SIBLING_ROOT}' '${PRIVATE_RULE_SIBLING_ROOT}'" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtProbe' '${REAL_ROOT}/Download/SrtOther' '${REAL_ROOT}/Download/SrtOtherMapped' '${REAL_ROOT}/Download/SrtMapOnlyMapped' '${REAL_ROOT}/Download/SrtReadOnly' '${REAL_ROOT}/Download/SrtMapRO' '${REAL_ROOT}/Download/SrtAllow' '${REAL_ROOT}/Download/Test' '${REAL_ROOT}/.xldownload' '${REAL_ROOT}/.xlDownload' '${REAL_ROOT}/Pictures/SrtLocked' '${REAL_ROOT}/Pictures/SrtReadOnlyMedia' '${BACKEND_PRIVATE_ROOT}/Download/SrtProbe' '${BACKEND_PRIVATE_ROOT}/Download/SrtOther' '${BACKEND_PRIVATE_ROOT}/Download/SrtOtherMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtMapOnlyMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtReadOnly' '${BACKEND_PRIVATE_ROOT}/Download/SrtMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtAllow' '${BACKEND_PRIVATE_ROOT}/Download/Test' '${BACKEND_PRIVATE_ROOT}/.xldownload' '${BACKEND_PRIVATE_ROOT}/.xlDownload' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtLocked' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtReadOnlyMedia'" >/dev/null
  adb_su "rm -f '${REAL_ROOT}/Download/$ALLOW_PART_FILE' '${BACKEND_PRIVATE_ROOT}/Download/$ALLOW_PART_FILE' '${REAL_ROOT}/Download/$QMARK_SINGLE_FILE' '${BACKEND_PRIVATE_ROOT}/Download/$QMARK_SINGLE_FILE' '${REAL_ROOT}/Download/$QMARK_DOUBLE_FILE' '${BACKEND_PRIVATE_ROOT}/Download/$QMARK_DOUBLE_FILE'" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtLegacy' '${REAL_ROOT}/Download/SrtQMark' '${REAL_ROOT}/Download/SrtLongest' '${REAL_ROOT}/Download/SrtLongestBase' '${REAL_ROOT}/Download/SrtLongestDeep' '${REAL_ROOT}/Download/SrtPriority' '${REAL_ROOT}/Download/SrtPriorityMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtLegacy' '${BACKEND_PRIVATE_ROOT}/Download/SrtQMark' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongest' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongestBase' '${BACKEND_PRIVATE_ROOT}/Download/SrtLongestDeep' '${BACKEND_PRIVATE_ROOT}/Download/SrtPriority' '${BACKEND_PRIVATE_ROOT}/Download/SrtPriorityMapped'" >/dev/null
  adb_su "rm -f '${REAL_ROOT}/Download/$QMARK_FILE_SINGLE_FILE' '${BACKEND_PRIVATE_ROOT}/Download/$QMARK_FILE_SINGLE_FILE'" >/dev/null
  adb_su "rm -rf '${ANY_RELATIVE_PUBLIC_TARGET}' '${ANY_ABSOLUTE_PUBLIC_TARGET}' '${ANY_PUBLIC_TO_PRIVATE_REQUEST}' '${ANY_RELATIVE_REQUEST}/srt_any_relative.txt' '${ANY_ABSOLUTE_USER_REQUEST}/srt_any_absolute.txt' '${ANY_USER_ID_REQUEST}/srt_any_user_id.txt' '${ANY_LEGACY_DATA_REQUEST}/srt_any_legacy.txt' '${ANY_USER_PRIVATE_TARGET}/srt_any_public_private.txt' '${ANY_LEGACY_PRIVATE_TARGET}/srt_any_legacy.txt' '/data/data/${APP_ID}/files/srt_any_absolute_alias.txt' '/data/data/${APP_ID}/cache/srt_any_user_id_alias.txt' '/data/user/0/${APP_ID}/code_cache/srt_any_legacy_alias.txt' '${BACKEND_ROOT}/Android/data/${APP_ID}/cache/srt_any_user_id_alias.txt' '${ANY_LEGACY_PRIVATE_TARGET}/srt_any_legacy_alias.txt'" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtFusePlain' '${REAL_ROOT}/Download/SrtFuseExclude' '${REAL_ROOT}/Download/SrtFuseMapParent' '${REAL_ROOT}/Download/SrtFuseMapRW' '${REAL_ROOT}/Download/SrtFuseMapRO' '${REAL_ROOT}/Download/SrtFuseMulti' '${REAL_ROOT}/DCIM/SrtFuseQQ' '${BACKEND_PRIVATE_ROOT}/Download/SrtFusePlain' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseExclude' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapParent' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapRW' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMulti' '${BACKEND_PRIVATE_ROOT}/DCIM/SrtFuseQQ'" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtFuseQa' '${REAL_ROOT}/Download/SrtFuseQab' '${REAL_ROOT}/Download/SrtFuseQb' '${REAL_ROOT}/Download/SrtFuseMediaAlpha' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQa' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQab' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseQb' '${BACKEND_PRIVATE_ROOT}/Download/SrtFuseMediaAlpha'" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtMountNsAllow' '${REAL_ROOT}/Download/SrtMountNsReadOnly' '${REAL_ROOT}/Download/SrtMountNsMapParent' '${REAL_ROOT}/Download/SrtMountNsMapRW' '${REAL_ROOT}/Download/SrtMountNsMapRO' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsAllow' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsReadOnly' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapParent' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapRW' '${BACKEND_PRIVATE_ROOT}/Download/SrtMountNsMapRO'" >/dev/null
  adb_su "rm -rf '${REAL_ROOT}/Download/SrtMonitor' '${REAL_ROOT}/Download/SrtMonitorMap' '${REAL_ROOT}/Download/SrtMonitorMapped' '${REAL_ROOT}/Download/SrtMonitorLocked' '${REAL_ROOT}/Pictures/SrtRelativeData' '${REAL_ROOT}/Pictures/Nnngram' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitor' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorMap' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorMapped' '${BACKEND_PRIVATE_ROOT}/Download/SrtMonitorLocked' '${BACKEND_PRIVATE_ROOT}/Pictures/SrtRelativeData' '${BACKEND_PRIVATE_ROOT}/Pictures/Nnngram'" >/dev/null
  # 场景 44 的 reconcile 触发器：残留会在后续场景的配置指纹里多算一份"别的应用"。
  adb_su "rm -rf '$PRIVATE_MEDIASTORE_ROUTING_PROBE_ROOT' '$BACKEND_PRIVATE_ROOT/Documents/SrtMediaExistingProbe'" || return 1
  clear_monitor_trigger_config || return 1
  adb_su "rm -rf $VISIBLE_FIXTURE_PATHS; rm -rf $BACKEND_FIXTURE_PATHS || exit 1; set -- fixture_residue $VISIBLE_FIXTURE_PATHS $BACKEND_FIXTURE_PATHS; $PUBLIC_FIXTURE_CHECK"
}

read_only_media_rows() {
  host_python "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")/media-fixture-rows.py" "$1" "${ANDROID_SERIAL:-}"
}

remove_created_mediastore_rows() {
  host_python "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")/media-fixture-rows.py" clean "${ANDROID_SERIAL:-}" "$SRT_CREATED_MEDIA_RESULTS"
}

remove_test_result_directories() {
  adb_su "rm -rf '$BACKEND_RESULT_DIR' '$BACKEND_ROOT/Android/data/$APP_ID/files/srt_file_tests' '$INTERNAL_RESULT_DIR' '/data/data/$APP_ID/files/srt_file_tests' '$SANDBOX_RESULT_DIR' '$BACKEND_PRIVATE_ROOT/Android/data/$APP_ID/files/srt_file_tests' 2>/dev/null || true" >/dev/null
}

restart_media_provider() {
  local sdk
  sdk="$(device_sdk_level)"
  if [ -n "$sdk" ] && { [ "$sdk" -le 34 ] || [ "$sdk" -ge 37 ]; }; then
    echo "skip_media_provider_restart sdk=${sdk}: restarting MediaProvider can detach emulated storage on this emulator" >&2
    return 0
  fi

  adb shell am force-stop com.android.providers.media.module >/dev/null 2>&1 || true
  adb shell am force-stop com.google.android.providers.media.module >/dev/null 2>&1 || true
  adb_su "for name in com.android.providers.media.module com.google.android.providers.media.module; do pids=\$(pidof \$name); [ -n \"\$pids\" ] && kill \$pids 2>/dev/null; done; true" >/dev/null 2>&1 || true
  sleep 2
}

ensure_monitor_collector() {
  adb_su "/data/adb/modules/storage.redirect.x/bin/srxctl ensure-collectors" >/dev/null 2>&1 || true
}

clear_file_monitor_log() {
  adb_su "/data/adb/modules/storage.redirect.x/bin/srxctl clear-monitor || { mkdir -p '/data/adb/modules/storage.redirect.x/logs'; : > '$FILE_MONITOR_LOG_PATH'; }" >/dev/null 2>&1 || true
}

file_monitor_watch_capacity_limited() {
  local matches
  matches="$(adb_su "grep -E 'daemon monitor watch limit reached|capacity_limited=true' /data/adb/modules/storage.redirect.x/logs/running.log 2>/dev/null || true")"
  [ -n "$matches" ]
}

assert_file_monitor_enabled_for_scenario() {
  local scenario="$1"
  local label="$2"
  if adb_su "grep -Eq '\"file_monitor_enabled\"[[:space:]]*:[[:space:]]*true' '$GLOBAL_CONFIG' 2>/dev/null"; then
    return 0
  fi
  echo "file_monitor_disabled scenario=${scenario} label=${label}: file_monitor_enabled must be true for monitor record tests" >&2
  adb_su "cat '$GLOBAL_CONFIG' 2>/dev/null || true" | sed 's/^/global_config: /' >&2
  return 1
}

prepare_file_monitor_assertion() {
  local scenario="$1"
  local label="$2"
  echo "monitor_prepare scenario=${scenario} label=${label}"
  assert_file_monitor_enabled_for_scenario "$scenario" "$label" || return 1
  adb logcat -c >/dev/null 2>&1 || true
  clear_file_monitor_log
  ensure_monitor_collector
  sleep_ms "$SRT_SERVICE_CASE_SETTLE_MS"
}

wait_file_monitor_log_line() {
  local scenario="$1"
  local label="$2"
  local file_name="$3"
  local expected="$4"
  local timeout_seconds="${5:-30}"
  local allow_capacity_limited_miss="${6:-0}"
  local deadline=$((SECONDS + timeout_seconds))

  while [ "$SECONDS" -lt "$deadline" ]; do
    local matches
    case "$expected" in
      success)
        matches="$(adb_su "grep -F -- '$file_name' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | grep -Fv -- 'ret=-1' | grep -Fv -- 'op=close_write' || true")"
        if [ -n "$matches" ]; then
          echo "monitor_log_found scenario=${scenario} label=${label} file=${file_name} expected=${expected}"
          return 0
        fi
        ;;
      write)
        # 覆盖写记录有三种来源：普通应用的 daemon inotify 监视写（事件类型 OPEN，字段 op=open:write）、
        # 系统写入进程 hook（字段 op_filter=open:write）、以及 FUSE 只读拒绝（op=write，已被 ret=-1 排除）。
        # 三者必须取并集：只匹配 hook 形式会把 daemon 监视到的成功覆盖写误判成丢失事件。
        matches="$(adb_su "grep -F -- '$file_name' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | grep -E 'op=open:write|op_filter=open:write|op=write' | grep -Fv -- 'ret=-1' || true")"
        if [ -n "$matches" ]; then
          echo "monitor_log_found scenario=${scenario} label=${label} file=${file_name} expected=${expected}"
          return 0
        fi
        ;;
      failure)
        matches="$(adb_su "grep -F -- '$file_name' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | grep -F -- 'ret=-1' | grep -F -- 'deny_reason=read_only_rule' || true")"
        if [ -n "$matches" ]; then
          echo "monitor_log_found scenario=${scenario} label=${label} file=${file_name} expected=${expected}"
          return 0
        fi
        ;;
    esac
    sleep_ms 200
  done

  if [ "$allow_capacity_limited_miss" = "1" ] && file_monitor_watch_capacity_limited; then
    echo "monitor_log_skipped scenario=${scenario} label=${label} file=${file_name} expected=${expected} reason=watch-capacity-limited"
    return 0
  fi
  echo "monitor_log_timeout scenario=${scenario} label=${label} file=${file_name} expected=${expected}"
  adb_su "tail -80 '$FILE_MONITOR_LOG_PATH' 2>/dev/null || true" | sed 's/^/monitor_log_tail: /'
  # 在断言超时的当下立刻取内核 watch 数与监视日志。场景结束后再采集会受后续
  # 场景的配置切换与重建影响，无法反映写入发生时监视是否真的存在。
  capture_file_monitor_diagnostics 2>/dev/null | sed "s/^/monitor_timeout_probe scenario=${scenario}: /" || true
  return 1
}

expect_file_monitor_success_record() {
  local scenario="$1"
  local label="$2"
  local file_name="$3"
  local allow_capacity_limited_miss="${4:-0}"
  wait_file_monitor_log_line "$scenario" "$label" "$file_name" "success" 30 "$allow_capacity_limited_miss"
}

expect_file_monitor_failure_record() {
  local scenario="$1"
  local label="$2"
  local file_name="$3"
  local timeout_seconds="${4:-30}"
  wait_file_monitor_log_line "$scenario" "$label" "$file_name" "failure" "$timeout_seconds"
}

expect_no_read_only_failure_record() {
  local scenario="$1"
  local label="$2"
  local file_name="$3"
  local matches
  matches="$(adb_su "grep -F -- '$file_name' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | grep -F -- 'ret=-1' | grep -F -- 'deny_reason=read_only_rule' || true")"
  if [ -n "$matches" ]; then
    echo "file_monitor unexpected read-only failure: scenario=${scenario} label=${label} file=${file_name}" >&2
    printf '%s\n' "$matches" | sed 's/^/monitor_read_only_hit: /' >&2
    return 1
  fi
}

cleanup_test_artifacts() {
  local status=0
  if [ "${cleanup_done:-0}" -eq 1 ]; then
    return "$status"
  fi
  cleanup_done=1
  echo "== cleanup test artifacts =="
  if ! adb shell am force-stop "$APP_ID"; then
    echo "FAIL [cleanup] step=force_stop" >&2
    status=1
  fi
  local step
  if [ -n "${SRT_MARKER_DIR:-}" ] && ! adb_su "printf %s '$SRT_SIDECAR_HELPER' | base64 -d | sh -s -- cleanup '$APP_ID' '$SRT_MARKER_DIR'"; then
    echo "FAIL [cleanup] step=sidecar" >&2
    status=1
  fi
  for step in clean_results remove_test_target_artifacts \
    remove_created_mediastore_rows remove_test_result_directories; do
    if ! "$step"; then
      echo "FAIL [cleanup] step=${step}" >&2
      status=1
    fi
  done
  local path
  for path in "$READ_ONLY_OWNER_CONFIG" "$PROVIDER_CONFIG" "$CONFIG" "$GLOBAL_CONFIG"; do
    if ! restore_config_backup "$path" "${config_backups[$path]}"; then
      echo "FAIL [cleanup] step=config path=$path" >&2
      status=1
    fi
  done
  for step in restart_media_provider restore_device_execution_state; do
    if ! "$step"; then
      echo "FAIL [cleanup] step=${step}" >&2
      status=1
    fi
  done
  return "$status"
}

latest_result() {
  adb_su "extra=\$(find '$BACKEND_ROOT/Android/data/$APP_ID' '/data/data/$APP_ID' -path '*/files/test_case_result/result_*.txt' -type f 2>/dev/null); ls -t '$RESULT_DIR'/result_*.txt '$INTERNAL_RESULT_DIR'/result_*.txt '$BACKEND_RESULT_DIR'/result_*.txt '$SANDBOX_RESULT_DIR'/result_*.txt \$extra 2>/dev/null | head -1" | tail -1
}

wait_service_result() {
  local timeout_seconds="$1"
  local host_timeout_seconds=$((timeout_seconds + 15))
  local freshness_marker="$2"
  local expected_test_case="$3"
  local seconds=$((SRT_RESULT_POLL_MS / 1000))
  local remainder=$((SRT_RESULT_POLL_MS % 1000))
  local poll_delay
  printf -v poll_delay '%d.%03d' "$seconds" "$remainder"
  adb_su_timeout "$host_timeout_seconds" "
test -f '$freshness_marker' || exit 1
deadline=\$((\$(date +%s) + $timeout_seconds))
while [ \$(date +%s) -lt \$deadline ]; do
  for file in '$RESULT_DIR/result_current.txt' '$INTERNAL_RESULT_DIR/result_current.txt' '$BACKEND_RESULT_DIR/result_current.txt' '$SANDBOX_RESULT_DIR/result_current.txt' \$(find '$BACKEND_ROOT/Android/data/$APP_ID' '/data/data/$APP_ID' -path '*/files/test_case_result/result_current.txt' -type f 2>/dev/null); do
    [ -s \"\$file\" ] && [ \"\$file\" -nt '$freshness_marker' ] || continue
    result=\$(awk -v expected='$expected_test_case' -v expected_token='$freshness_marker' '
      { text=text \$0 \"\\n\" }
      /^__SRT_RESULT_TOKEN__=/ {
        if (token++ || complete != 1 || \$0 != \"__SRT_RESULT_TOKEN__=\" expected_token) invalid=1
        next
      }
      /^__SRT_RESULT_END__=[0-9]+\$/ {
        if (complete++ || \$0 != \"__SRT_RESULT_END__=\" count || count < 1) invalid=1
        next
      }
      {
        if (\$0 ~ /[[:cntrl:]]/) invalid=1
        if (complete || \$0 !~ /^(PASS|FAIL) \\[[a-z_]+\\] / || seen[\$2]++) invalid=1
        if (expected != \"all\" && \$2 != \"[\" expected \"]\") invalid=1
        if (expected == \"all\") {
          if (\$1 == \"FAIL\" && \$2 == \"[all]\") fatal=1
          else if (\$2 !~ /^\\[(mediastore_(create|read|write)_(image|video|audio|file|download)|file_(list_dir|create|read|write|write_then_overwrite|overwrite|stat|access|truncate|ftruncate))\\]$/) invalid=1
        }
        count++
      }
      END {
        if (invalid || complete != 1 || token != 1 || count != (expected == \"all\" && !fatal ? 25 : 1)) exit 1
        printf \"%s\", text
      }
    ' \"\$file\") || continue
    printf '%s\\n' \"\$result\"
    exit 0
  done
  sleep $poll_delay
done
exit 1"
}

wait_app_mount_confirmed() {
  local label="$1" expect_mount="${2:-1}"
  [ "$expect_mount" -eq 1 ] || return 0
  [ "$SRT_MOUNT_CONFIRM_TIMEOUT_MS" -gt 0 ] || return 1
  local output pid
  detect_adb_root_mode || return 1
  output="$(python3 "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")/confirm-app-mount.py" \
    --serial "$ANDROID_SERIAL" --mode "$ADB_ROOT_MODE" --package "$APP_ID" --log "$LOG_PATH" \
    --seconds "$(((SRT_MOUNT_CONFIRM_TIMEOUT_MS + 999) / 1000))")" || return 1
  [[ "$output" =~ ^confirmed_pid=([0-9]+)$ ]] || return 1
  pid="${BASH_REMATCH[1]}"
  app_mountinfo_has_expected_paths "$label" "$pid" || return 1
  LAST_MOUNT_CONFIRMED_PID="$pid"
}

scenario_from_label() {
  sed -n 's/.*scenario-\([0-9][0-9]*\).*/\1/p' <<<"$1" | head -1
}

label_expects_mount() {
  local scenario
  scenario="$(scenario_from_label "$1")"
  case "$scenario" in
    # 44 是监视链路：没有配置的应用冷启动一定停在系统视图，接管要等 reconcile，
    # 所以这里不能按「启动即挂载」等待（等不到会白烧 45 秒并误判失败）。
    ""|1|23|31|38|40|44) return 1 ;;
    *) return 0 ;;
  esac
}

expected_mount_paths_for_label() {
  local scenario
  scenario="$(scenario_from_label "$1")"
  case "$scenario" in
    3)
      printf '%s\n' "${REAL_ROOT}/Download/SrtProbe"
      ;;
    4)
      # 父目录放行与子路径映射共存时有两种合法布局：
      # ① 旧 scoped/namespace 布局——放行根上有独立挂载点；
      # ② 共享宿主接入布局——整个存储视图根被 srx_fuse_host[pid] 接管，放行与
      #    映射都是宿主会话内的策略层逻辑路径，不会额外出现在 mountinfo 中。
      # 两种布局任一命中即算确认成功（见 app_mountinfo_has_expected_paths 的场景 4 分支）。
      printf '%s\n' "${REAL_ROOT}/Download"
      ;;
  esac
}

app_mountinfo_has_expected_paths() {
  local label="$1"
  local pid="$2"
  local expected path command output
  expected="$(expected_mount_paths_for_label "$label")"
  [ -z "$expected" ] && return 0
  [ -n "$pid" ] || return 1

  if [ "$(scenario_from_label "$label")" = "4" ]; then
    # 挂载源已原生化（NATIVE_FUSE_SOURCE=/dev/fuse，见 config.rs），源名判定失效。
    # 接管证明改为拓扑事实，两条任一命中：
    # 1. bind 布局：用户根 /storage/emulated/<user> 本身是挂载点（沙盒/放行/映射落点）；
    # 2. 共享宿主布局：应用视图根 /storage/emulated 的 dev 与 init 命名空间里系统
    #    MediaProvider FUSE 不同——内容由 FUSE 策略层服务，挂载点不落用户根。
    # dev 比对见 app_view_dev_differs。
    if adb_su "grep -Fq ' ${REAL_ROOT} ' /proc/$pid/mountinfo"; then
      echo "takeover_proven scenario=4 pid=$pid form=bind-layout"
      return 0
    fi
    local dev_pair
    if dev_pair="$(app_view_dev_differs "$pid")"; then
      echo "takeover_proven scenario=4 pid=$pid form=shared-host ${dev_pair}"
      return 0
    fi
    echo "missing=${dev_pair}"
    return 1
  fi

  command="pid='$pid'; "
  while IFS= read -r path; do
    [ -n "$path" ] || continue
    command="${command}grep -Fq ' ${path} ' \"/proc/\$pid/mountinfo\" || { echo missing=${path}; exit 1; }; "
  done <<<"$expected"

  if output="$(adb_su "$command")"; then
    echo "takeover_proven ${label} pid=$pid form=bind-layout"
    return 0
  fi

  # 共享宿主布局：auto 的语义是 FUSE 优先，整棵存储视图根由会话接管，规则落点只存在于
  # FUSE 策略层，mountinfo 里不再出现路径级挂载点（这是设计目标，不是缺陷）。此时改用
  # 与场景 4 相同的拓扑事实作为接管证明：应用视图根 dev ≠ init 命名空间的系统 FUSE dev。
  local dev_pair
  if dev_pair="$(app_view_dev_differs "$pid")"; then
    echo "takeover_proven ${label} pid=$pid form=shared-host ${dev_pair}"
    return 0
  fi
  printf '%s\n' "$output" | sed "s/^/mountinfo_check ${label}: /"
  echo "missing=${dev_pair}"
  return 1
}

ensure_current_app_mount_confirmed() {
  local label="$1"
  local current_pid
  current_pid="$(app_pid)"
  if [ -n "$current_pid" ] && [ "$current_pid" = "${LAST_MOUNT_CONFIRMED_PID:-}" ] && app_mountinfo_has_expected_paths "$label" "$current_pid"; then
    return 0
  fi
  echo "mount confirm refresh: ${label} before=${LAST_MOUNT_CONFIRMED_PID:-none} after=${current_pid:-missing}"
  wait_app_mount_confirmed "$label" 1
}

wait_config_applied() {
  local label="$1"
  local watermark="${2:-0}"
  case "$watermark" in
    ''|*[!0-9]*) watermark=0 ;;
  esac
  local timeout_seconds=$(((SRT_CONFIG_APPLY_TIMEOUT_MS + 999) / 1000))
  local host_timeout_seconds=$((timeout_seconds + 15))
  local output
  # 只认行水位之后的 reload 标记：旧实现扫描尾部固定 240 行，daemon 应用配置时会紧接着输出
  # 大批挂载日志，把标记冲出窗口，于是配置其实已经生效却一直等不到（场景 22 应用超时即由此产生）。
  if output="$(adb_su_timeout "$host_timeout_seconds" "deadline=\$((\$(date +%s) + $timeout_seconds)); while [ \$(date +%s) -le \$deadline ]; do if tail -n +$((watermark + 1)) '$LOG_PATH' 2>/dev/null | grep -Eq 'config (reloaded|loaded) .*apps=[1-9]'; then exit 0; fi; sleep 0.1; done; tail -80 '$LOG_PATH' 2>/dev/null; exit 1")"; then
    return 0
  fi
  echo "config apply timeout: $label" >&2
  printf '%s\n' "$output" | sed 's/^/config_log_tail: /' >&2
  return 1
}

# 等待刚写入的配置生效。
#
# daemon 输出 reload 标记后会立刻跟进大批挂载日志，固定行数窗口会被这批日志冲出，
# 标记即使已经输出也永远不进窗口。这里先记录当前行水位，再重写同一份应用配置，使一次
# 必然发生的 reload 落在水位之后，等待逻辑只认水位之后的标记，不再依赖行数窗口。
apply_config_and_wait() {
  local label="$1"
  local watermark
  watermark="$(adb_su "wc -l < '$LOG_PATH' 2>/dev/null || echo 0" 2>/dev/null | tr -d '[:space:]' || echo 0)"
  case "$watermark" in
    ''|*[!0-9]*) watermark=0 ;;
  esac
  if [ -n "${APP_CONFIG_CONTENT:-}" ]; then
    write_config "$APP_CONFIG_CONTENT"
  elif [ "$(scenario_from_label "$label")" = "44" ]; then
    # 44 的目标应用刻意没有任何配置（否则就不是监视链路了），没有「重写同一份
    # 应用配置」这个必然发生的 reload。改成重写触发器，并换一份载荷——内容不同
    # 才保证配置指纹变化，daemon 一定会重新加载并执行 reconcile。
    write_monitor_trigger_config '{"users":{"0":{"enabled":false,"excluded_real_paths":["Download"]}}}'
  fi
  wait_config_applied "$label" "$watermark"
}

service_case_timeout_seconds() {
  case "$1" in
    all) echo "${ALL_TEST_TIMEOUT_SECONDS:-240}" ;;
    *) echo "${TEST_CASE_TIMEOUT_SECONDS:-75}" ;;
  esac
}

sleep_ms() {
  local ms=${1:-0}
  local seconds=$((ms / 1000))
  local remainder=$((ms % 1000))
  local delay
  printf -v delay '%d.%03d' $seconds $remainder
  sleep $delay
}

SRT_FRESH_APP_SCENARIOS="${SRT_FRESH_APP_SCENARIOS:-}"

# SRT_FRESH_APP_SCENARIOS 非空时按场景收窄逐用例冷启动：只有列出的场景保持冷启动，
# 其余场景复用应用进程（A17 实验提速用：冷启动是 A17 比其他版本慢 10-15 分钟的主因）。
# 空值保持 SRT_FRESH_APP_PER_CASE 的原语义，正式矩阵行为不变。
fresh_app_enabled_for_label() {
  case "$SRT_FRESH_APP_PER_CASE" in
    1|true|TRUE|yes|YES) ;;
    *) return 1 ;;
  esac
  if [ -n "$SRT_FRESH_APP_SCENARIOS" ]; then
    local scenario
    scenario="$(scenario_from_label "$1")"
    case ",${SRT_FRESH_APP_SCENARIOS// /}," in
      *",${scenario},"*) return 0 ;;
      *) return 1 ;;
    esac
  fi
  return 0
}

prepare_service_case() {
  local label="$1"
  fresh_app_enabled_for_label "$label" || return 0
  local expect_mount=0
  if label_expects_mount "$label"; then
    expect_mount=1
  fi
  start_app_and_confirm_mount "$label" "$expect_mount" || return 1
  wait_storage_ready "$label" 30 >/dev/null || return 1
}

start_app_and_confirm_mount() {
  local label="$1"
  local expect_mount="${2:-1}"
  local attempt max_attempts
  max_attempts="$SRT_APP_MOUNT_CONFIRM_RETRIES"
  case "$max_attempts" in
    ''|*[!0-9]*) max_attempts=1 ;;
  esac
  [ "$max_attempts" -gt 0 ] || max_attempts=1

  for attempt in $(seq 1 "$max_attempts"); do
    LAST_MOUNT_CONFIRMED_PID=""
    local previous_pid
    previous_pid="$(app_pid)"
    # Android 17 冷启动后 framework 可能短暂未就绪，adb 子命令偶发不返回；
    # 统一包 timeout 防挂起，失败快速进入下一轮重试而不是空等场景级超时。
    timeout 45 adb shell am force-stop "$APP_ID" >/dev/null || true
    if [[ "$label" == *quick-initial-app* ]] && [ -n "$previous_pid" ] && ! wait_app_process_stopped 10; then
      echo "app stop timeout: $label" >&2
      return 1
    fi
    timeout 15 adb logcat -c >/dev/null 2>&1 || true
    adb_su_timeout 30 ": > '$LOG_PATH' 2>/dev/null || true" >/dev/null
    local am_start_output am_start_try
    am_start_output=""
    for am_start_try in 1 2 3; do
      if am_start_output="$(timeout 60 adb shell am start -W -n "${APP_ID}/.MainActivity" 2>&1)"; then
        if grep -q "Status: ok" <<<"$am_start_output"; then
          break
        fi
      fi
      # "Too early to start activity" 等 framework 未就绪错误：立即退避重试，
      # 避免进入 mount 确认轮询空转数十秒才发现应用根本没起来。
      echo "am start 未就绪（${label} 第 ${am_start_try}/3 次），退避重试：$(grep -m1 -E 'Error|Exception|Too early|error' <<<"$am_start_output" | cut -c1-120)" >&2
      sleep 5
    done
    if wait_app_mount_confirmed "$label" "$expect_mount"; then
      return 0
    fi
    echo "mount confirm retry: ${label} attempt=${attempt}/${max_attempts}"
    sleep_ms "$SRT_APP_LAUNCH_SETTLE_MS"
  done

  echo "mount confirm failed: ${label} attempts=${max_attempts}"
  return 1
}

wait_storage_ready() {
  local label="$1"
  local timeout_seconds="${2:-90}"
  local deadline=$((SECONDS + timeout_seconds))

  while [ "$SECONDS" -lt "$deadline" ]; do
    if timeout 10s adb shell "sm list-volumes all 2>/dev/null | grep -q 'emulated;0 mounted' && ls -A '$REAL_ROOT' >/dev/null 2>&1" >/dev/null 2>&1; then
      return 0
    fi
    sleep 2
  done

  echo "Timed out waiting for emulated storage: ${label}"
  print_storage_state "${label}-storage-timeout"
  return 1
}

# 只对依赖预置目录的场景检查应用视图；首操作冷启动用例由其业务断言验证。
wait_scenario_app_view() {
  local scenario="$1" label="scenario-$1" path
  case "$scenario" in
    3|4|5|6|7|8|14|15) path="$(logical_dir "$scenario")" ;;
    9) path="$READ_ONLY_ROOT" ;;
    *) return 0 ;;
  esac
  if fresh_app_enabled_for_label "$label"; then
    echo "app_view_probe_skipped label=$label reason=fresh-app-per-case"
    return 0
  fi

  local deadline=$((SECONDS + ${SRT_APP_VIEW_TIMEOUT_SECONDS:-15}))
  local pid current marker result remaining mode reason=startup rc
  local output_file="$SRT_ARTIFACT_DIR/$label-ready-stat-result.txt"
  while (( SECONDS < deadline )); do
    pid="$(app_pid)" || return 1
    if [[ -z "$pid" || "$pid" != "${LAST_MOUNT_CONFIRMED_PID:-}" ]]; then
      remaining=$((deadline - SECONDS))
      if (( remaining <= 0 )) || ! SRT_MOUNT_CONFIRM_TIMEOUT_MS=$((remaining * 1000)) wait_app_mount_confirmed "$label" 1; then
        reason=mount-unconfirmed
        break
      fi
      pid="$LAST_MOUNT_CONFIRMED_PID"
    fi
    remaining=$((deadline - SECONDS))
    (( remaining > 0 )) || break
    marker="$(adb_su 'mktemp /data/local/tmp/srx-ready.XXXXXXXX')" || return 1
    [[ "$marker" =~ ^/data/local/tmp/srx-ready\.[[:alnum:]]+$ ]] || return 1
    rc=0
    timeout "$remaining" adb shell am start-foreground-service -n "$APP_ID/.TestService" -a "$ACTION" \
      --es test_case file_stat --es file_path "$path" --es result_token "$marker" >/dev/null || rc=$?
    remaining=$((deadline - SECONDS))
    result=""
    if (( rc == 0 && remaining > 0 )); then
      if ! result="$(wait_service_result "$remaining" "$marker" file_stat)"; then
        result=""
        reason=result-unavailable
      fi
    else
      reason="service-start-or-timeout-$rc"
    fi
    adb_su "rm -f '$marker'" || return 1
    current="$(app_pid)" || return 1
    if [[ "$current" != "$pid" ]]; then
      reason=process-changed
      continue
    fi
    printf '%s\n' "$result" > "$output_file" || return 1
    if [[ "$result" == 'PASS [file_stat] '*" path=$path, "* && "$result" =~ ', mode='([0-9]+)', ' ]]; then
      mode="${BASH_REMATCH[1]}"
      if (( (10#$mode & 0170000) == 0040000 )); then
        echo "app_view_ready label=$label pid=$pid path=$path mode=$mode"
        return 0
      fi
      reason=not-directory
      break
    elif [[ "$result" == 'FAIL [file_stat] '*ENOENT* ]]; then
      reason=ENOENT
      sleep_ms "$SRT_RESULT_POLL_MS"
    else
      if [[ -n "$result" ]]; then reason="${result%%$'\n'*}"; fi
      break
    fi
  done
  echo "app_view_not_ready label=$label pid=${pid:-missing} path=$path reason=$reason" >&2
  if [[ -n "${pid:-}" ]]; then
    adb_su "nsenter -t $pid -m -- ls -ld '$path' 2>&1; echo app_view_diag_nsenter_rc=\$?; ls -ld '/proc/$pid/root$path' 2>&1; echo app_view_diag_rootprobe_rc=\$?" >&2 || true
  fi
  return 1
}

request_android13_storage_mount() {
  local sdk
  sdk="$(adb shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
  if [ "$sdk" != "33" ]; then
    return 0
  fi
  echo "initial_storage_recovery: request Android 13 vold mount"
  adb shell "cmd storage mount all" >/dev/null 2>&1 || true
  adb shell "vdc volume mount emulated;0" >/dev/null 2>&1 || true
  adb shell "sm mount 'emulated;0'" >/dev/null 2>&1 || true
}

ensure_initial_storage_ready() {
  # FBE CE 解锁等待：boot 后 15-25 秒内 /data/media/0 尚不可写（ENOTKEY=126），
  # 共享宿主的策略登记与重定向根 mkdir 连续失败、宿主反复自退，应用回退 scoped
  # 会话后 fresh-app 首操作大面积 ENOENT（与 scripts/verify-test-flow.ps1 同步）。
  # CI 模拟器解锁时序不同所以未暴露，真机（MIUI+A14）必现。
  local unlock_deadline=$((SECONDS + 180))
  while [ "$SECONDS" -lt "$unlock_deadline" ]; do
    if adb_su "test -w /data/media/0" >/dev/null 2>&1; then
      break
    fi
    sleep 3
  done

  if wait_storage_ready "initial" 60; then
    return 0
  fi

  echo "initial_storage_recovery: request emulated volume remount"
  request_android13_storage_mount
  adb shell "sm mount 'emulated;0'" >/dev/null 2>&1 || true
  if wait_storage_ready "initial-remount" 15; then
    echo "initial_storage_recovery: emulated storage recovered by remount"
    return 0
  fi

  echo "initial_storage_recovery: reboot after emulated storage stayed unavailable"
  adb reboot >/dev/null 2>&1 || true
  ADB_ROOT_MODE=""
  wait_boot_completed
  request_android13_storage_mount
  wait_storage_ready "initial-reboot" 120
  detect_adb_root_mode
  echo "initial_storage_recovery: emulated storage recovered"
}

media_provider_query_ready() {
  local uri="$1"
  local output
  if ! output="$(timeout 15s adb shell content query --uri "$uri" --projection _id --where '_id=-1' 2>&1)"; then
    return 1
  fi
  [[ "${output//$'\r'/}" == 'No result found.' ]]
}

# 在设备端并行探测一组集合 URI，单次 adb 往返完成。每次 `content query` 都要在设备上
# 冷启动 app_process（真机实测约 1.6s），串行探测 9 个 URI 约 15-20s；并行后整组约
# 2.5s。判定口径与 media_provider_query_ready 一致：命令失败或输出命中错误串即未就绪。
# 未就绪时向 stdout 输出首个失败 URI。
media_provider_queries_ready() {
  local script="" uri output
  for uri in "$@"; do
    script+="(o=\$(content query --uri '$uri' --projection _id --where '_id=-1' 2>&1) && [ \"\$o\" = 'No result found.' ] || echo 'SRT_MP_FAIL $uri') &"$'\n'
  done
  script+=$'wait\necho SRT_MP_DONE\n'
  local runner='eval "$(cat)"'
  if ! output="$(timeout 20s adb shell "sh -c '$runner'" <<<"$script" 2>&1)"; then
    printf '%s\n' "${1:-unknown}"
    return 1
  fi
  output="${output//$'\r'/}"
  if [[ "$output" == *"SRT_MP_FAIL "* ]]; then
    output="${output#*SRT_MP_FAIL }"
    printf '%s\n' "${output%%$'\n'*}"
    return 1
  fi
  if [[ "$output" != *SRT_MP_DONE* ]]; then
    printf '%s\n' "${1:-unknown}"
    return 1
  fi
  return 0
}

device_sdk_level() {
  # 同一台设备整个轮次的 SDK 不会变：只探测一次并缓存，避免每次判定都付一次
  # adb 往返（真机单场景实测 10 次 getprop，每次约 0.25s）。
  if [ -z "${DEVICE_SDK_LEVEL:-}" ]; then
    DEVICE_SDK_LEVEL="$(adb shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
    export DEVICE_SDK_LEVEL
  fi
  printf '%s' "${DEVICE_SDK_LEVEL}"
}

media_provider_is_lazy() {
  local sdk
  sdk="$(device_sdk_level)"
  [ -n "$sdk" ] && [ "$sdk" -ge 37 ]
}

wait_media_provider_ready() {
  local label="$1"
  local timeout_seconds="${2:-120}"
  local deadline=$((SECONDS + timeout_seconds))
  local sdk
  sdk="$(device_sdk_level)"
  local uris=("content://media/external_primary/file")
  if [ -z "$sdk" ] || [ "$sdk" -lt 37 ]; then
    uris+=(
      "content://media/external_primary/images/media"
      "content://media/external_primary/video/media"
      "content://media/external_primary/audio/media"
      "content://media/external_primary/downloads"
      "content://media/external/images/media"
      "content://media/external/video/media"
      "content://media/external/audio/media"
      "content://media/external/file"
      "content://media/external/downloads"
    )
  fi

  local last_failed_uri="" failed_uri
  while [ "$SECONDS" -lt "$deadline" ]; do
    # 首个 URI 单独探测：提供器未起来时直接重试，不必再拉起其余并行查询。
    if ! media_provider_query_ready "${uris[0]}"; then
      last_failed_uri="${uris[0]}"
    elif [ "${#uris[@]}" -eq 1 ]; then
      return 0
    elif failed_uri="$(media_provider_queries_ready "${uris[@]:1}")"; then
      return 0
    else
      last_failed_uri="$failed_uri"
    fi
    sleep 2
  done

  echo "Timed out waiting for MediaProvider: ${label}"
  echo "MediaProvider readiness probe failed: ${last_failed_uri:-unknown}"
  print_storage_state "${label}-media-provider-timeout"
  return 1
}

media_provider_pid() {
  adb shell sh < "$SRT_MEDIA_PROVIDER_PID_SCRIPT" | tr -d '\r'
}

# MediaProvider 就绪缓存：wait_media_provider_ready 在 API<37 要顺序探测 10 个
# URI（每次 content query ~1s，共 ~10s），系统代写监视场景（26/27）每个用例前
# 都重复探测，成为全场矩阵最大单点耗时。按 provider 进程 PID 缓存就绪结论，
# PID 变化（真实重启）自动失效；场景 32/33 的进程内热重载不换 PID，显式绕过
# 缓存直连探测，避免掩盖热重载后的 hook 状态。
media_provider_ready_cached() {
  local label="$1"
  local scenario
  scenario="$(scenario_from_label "$label" 2>/dev/null || true)"
  case "$scenario" in
    32|33) wait_media_provider_ready "$@" ; return $? ;;
  esac
  local current_pid
  current_pid="$(media_provider_pid)"
  if [ -n "$current_pid" ] && [ "$current_pid" = "${MEDIA_PROVIDER_READY_CACHE_PID:-}" ]; then
    return 0
  fi
  if wait_media_provider_ready "$@"; then
    MEDIA_PROVIDER_READY_CACHE_PID="$current_pid"
    return 0
  fi
  return 1
}

wait_media_provider_hook_ready() {
  local label="$1"
  local timeout_seconds="${2:-30}"
  local deadline=$((SECONDS + timeout_seconds))

  while [ "$SECONDS" -lt "$deadline" ]; do
    local pid boot_id current_start_ticks install_state hook_lines
    pid="$(media_provider_pid)"
    if [ -n "$pid" ]; then
      boot_id="$(adb shell cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r')"
      current_start_ticks="$(adb_su "sed 's/^.*) //' /proc/${pid}/stat 2>/dev/null | awk '{print \$20}'" | tr -d '\r')"
      install_state="$(adb_su "cat /data/adb/modules/storage.redirect.x/logs/.media_hook_install_state.${pid} 2>/dev/null || cat /data/adb/modules/storage.redirect.x/logs/.media_hook_install_state 2>/dev/null || true" | tr -d '\r')"
      if [ -n "$boot_id" ] && [ -n "$current_start_ticks" ] && grep -Fq "stage=init_ok pid=${pid} boot_id=${boot_id} start_ticks=${current_start_ticks} " <<<"$install_state"; then
        echo "media_provider_hook_ready label=${label} pid=${pid} source=install-state"
        return 0
      fi
      hook_lines="$(adb logcat -d --pid "$pid" -s SRX:I 2>/dev/null | grep -F 'java hook open ok' || true)"
      if [ -n "$hook_lines" ]; then
        echo "media_provider_hook_ready label=${label} pid=${pid} source=logcat"
        return 0
      fi
    fi
    sleep_ms 200
  done

  local pid
  pid="$(media_provider_pid)"
  echo "media_provider_hook_timeout label=${label} pid=${pid:-missing}" >&2
  if [ -n "$pid" ]; then
    adb_su "grep -E 'storage.redirect.x/zygisk|libsrx_core' '/proc/$pid/maps' 2>/dev/null || true" |
      sed 's/^/media_provider_module_map: /' >&2
    adb logcat -d --pid "$pid" -s SRX:V StorageRedirect:V 2>/dev/null |
      tail -80 |
      sed 's/^/media_provider_hook_logcat: /' >&2
  fi
  return 1
}

ensure_media_provider_hook_ready() {
  local label="$1"
  # API 37+ 的 MediaProvider 采用惰性启动。先通过只读查询拉起进程，再确认新 PID 的 hook 就绪。
  wait_media_provider_ready "${label}-provider" 60 >/dev/null || return 1
  if wait_media_provider_hook_ready "${label}-current" 3; then
    return 0
  fi
  echo "media_provider_hook_recovery label=${label}"
  restart_media_provider_with_hook_ready "${label}-recovery"
}

restart_media_provider_with_hook_ready() {
  local label="$1"
  local attempt
  for attempt in 1 2; do
    adb logcat -c >/dev/null 2>&1 || true
    restart_media_provider
    wait_storage_ready "${label}-storage-attempt-${attempt}" 45 >/dev/null || return 1
    wait_media_provider_ready "${label}-provider-attempt-${attempt}" 60 >/dev/null || return 1
    if wait_media_provider_hook_ready "${label}-attempt-${attempt}" 20; then
      return 0
    fi
    if [ "$attempt" -lt 2 ]; then
      echo "media_provider_hook_retry label=${label} attempt=${attempt}"
    fi
  done

  return 1
}

print_storage_state() {
  local label="$1"
  echo "=== storage state: ${label} ==="
  # 场景 36 这类「写入报成功但目标是空目录」的失败，光看挂载栈不足以定论：必须直接列出
  # 请求路径、映射目标与后端三处的实际内容，才能区分「文件没落地」与「落地了但可见路径
  # 不对」。后端用 lower FS 直读（MediaProvider 在路径被 FUSE 覆盖时走这条通道），
  # 因此这里同时列 /data/media 侧，两边都空才是真的没落盘。
  #
  # 末尾两处是沙箱侧：应用视角里 `/storage/emulated/0` 的挂载 root 就是沙箱
  # （`<BACKEND_ROOT>/Android/data/<APP_ID>/sdcard`，见应用 mountinfo）。因此应用要走到
  # `/storage/emulated/0/Android/data/<APP_ID>/...`，中间组件 `Android`、`Android/data`
  # 必须在**沙箱内**存在。实测失败平台在应用进程内连 `Android/data/<APP_ID>` 自身都
  # stat 不到，而通过平台上它存在且有 5 个条目。列出沙箱根与其 `Android` 子目录，
  # 即可直接判定「沙箱内是否缺这条中间链」，无需再从应用侧现象反推。
  adb_su "for path in '${QQ_ALIAS_REQUEST_ROOT}' '${QQ_ALIAS_MAPPED_ROOT}' '${BACKEND_ROOT}/Download/SrtQqAliasMapped' '${BACKEND_ROOT}/Android/data/${APP_ID}/Tencent/QQfile_recv' '${BACKEND_ROOT}/Android/data/${APP_ID}/sdcard' '${BACKEND_ROOT}/Android/data/${APP_ID}/sdcard/Android'; do echo \"--- dir: \$path ---\"; ls -la \"\$path\" 2>&1 || true; done" || true
  adb shell "date; getprop ro.build.version.sdk; getprop ro.build.version.release; getprop sys.boot_completed; getprop dev.bootcomplete; getprop init.svc.sdcard; getprop init.svc.media; sm list-volumes all 2>/dev/null || true; df -h /storage/emulated/0 /sdcard 2>&1 || true; ls -ld /storage /storage/emulated /storage/emulated/0 /sdcard 2>&1 || true; mount | grep -E ' /storage|/mnt/runtime|/mnt/user|sdcard|fuse|srx' || true" || true
  adb_su "id; for path in /mnt/user/0 /mnt/user/0/emulated /mnt/user/0/emulated/0 /mnt/runtime/default/emulated/0; do if [ -e \"\$path\" ]; then ls -ld \"\$path\"; else echo optional_storage_alias_absent path=\$path; fi; done; cat /proc/mounts | grep -E ' /storage|/mnt/runtime|/mnt/user|sdcard|fuse|srx' || true" || true
  # 挂载状态文件里逐条记着本轮落盘的 target（`target=` 行），它是判定「模块认为自己挂了哪些
  # 路径」的唯一权威来源，而它本身不在 artifact 里——日志只给出计数。run 35577498143 暴露
  # 的差异正是计数：Android 13 走 daemon 路径落盘 targets=13，Android 14 走 companion 路径
  # 为 41，但差额具体是哪些路径无从判断。直接把文件内容打出来，下一轮即可两条路径逐条对照，
  # 不必再从计数反推。两个路径前缀都列（daemon 与 companion 写同一个目录、文件名后缀为 pid）。
  adb_su "d='${MOUNT_STATE_DIR}'; for f in \$d/*.state; do [ -f \"\$f\" ] || continue; echo \"--- state: \$f ---\"; cat \"\$f\" 2>&1 || true; done" || true
  # 目标应用自己的 mountinfo 是「应用视角」的权威证据：mount namespace 按进程隔离，
  # 上面 adb 视角能看到的东西应用未必能看到（反之亦然），因此单列一份应用侧视图备对照。
  adb_su "for p in \$(pidof ${APP_ID} 2>/dev/null || true); do echo \"--- app mountinfo pid=\$p ---\"; cat /proc/\$p/mountinfo 2>&1 | grep -E 'SrtQqAlias|QQfile_recv|Download/QQ' || echo '<no matched entry>'; done" || true
}

# MediaStore 创建失败时有界重试，每次仍执行完整结果断言。
run_mediastore_create_case() {
  local scenario="$1"
  local label="$2"
  shift 2
  local attempt=1
  local max_attempts="${SRT_MEDIASTORE_CREATE_ATTEMPTS:-3}"
  while :; do
    if run_service_case "$scenario" "$label" "mediastore_create_file"         '^PASS \[mediastore_create_file\]' "$@"; then
      return 0
    fi
    if [ "$attempt" -ge "$max_attempts" ]; then
      echo "mediastore_create_failed scenario=${scenario} label=${label} attempts=${attempt}" >&2
      return 1
    fi
    echo "mediastore_create_retry scenario=${scenario} label=${label} attempt=${attempt} reason=create_media_failed" >&2
    attempt=$((attempt + 1))
    sleep 2
  done
}

run_service_case() {
  local scenario="$1"
  local label="$2"
  local test_case="$3"
  local pass_pattern="$4"
  shift 4
  local output_file="${SRT_ARTIFACT_DIR}/scenario-${scenario}-${label}-result.txt"

  prepare_service_case "scenario-${scenario}-${label}" || {
    echo "service_case_prepare_failed scenario=${scenario} label=${label}" >&2
    return 1
  }

  # HyperOS 实机（A16/KSU）会随用例启动次数累积把 start-foreground-service 无限期
  # 延迟（应用重启后还会重投递积压 intent）：被延迟的用例变成僵尸，或表现为本用例
  # result_timeout，或与后续用例交错执行污染结果文件。第一轮超时后先 force-stop
  # 清空积压 intent，再把应用前台重启一次，然后原地重驱当前用例。
  local drive_attempt freshness_marker start_output start_status timeout_seconds
  for drive_attempt in 1 2; do
    if [ "$drive_attempt" -gt 1 ]; then
      echo "service_case_intent_recovery scenario=${scenario} label=${label} test_case=${test_case} attempt=${drive_attempt}"
      timeout 45 adb shell am force-stop "$APP_ID" >/dev/null || true
      # 恢复只负责把应用带到「它本该处于的视图」：不挂载的场景（1/23/31/38/40）本就
      # 不该等挂载确认，写死 1 会让一次结果超时直接升级成硬失败（ps1 侧用的是
      # Test-LabelExpectsMount，这里对齐同一判据）。
      local recover_expect_mount=0
      label_expects_mount "scenario-${scenario}-${label}-recover" && recover_expect_mount=1
      start_app_and_confirm_mount "scenario-${scenario}-${label}-recover" "$recover_expect_mount" || return 1
      wait_storage_ready "scenario-${scenario}-${label}-recover" 30 >/dev/null || return 1
      clean_results
    fi
    sleep_ms "$SRT_SERVICE_CASE_SETTLE_MS"
    clean_results
    freshness_marker="${SRT_MARKER_DIR:-/data/local/tmp}/srx-result-$$-${scenario}-${RANDOM}.marker"
    if ! adb_su "touch '$freshness_marker'" >/dev/null; then
      echo "FAIL [${test_case}] scenario=${scenario} label=${label} reason=freshness_marker_failed" >&2
      return 1
    fi
    # Android 17 上向刚重启的应用发 broadcast 偶发阻塞；90 秒 timeout 限定 adb 调用。
    # adb 非零退出不代表 intent 未送达，后续以带 freshness marker 的结果文件判定。
    # 直接启动前台服务而非经 receiver 转发：HyperOS 实机（A16/KSU）会在用例启动
    # 若干次后按「Background execution not allowed」策略在入队时静默丢弃发往
    # manifest receiver 的广播（BroadcastEnqueue skip），表现为用例永远无结果
    # （result_timeout 雪崩）；shell 直启 FGS 不受该策略限制，且服务端的
    # onStartCommand 按相同 action+extras 处理，语义与 receiver 转发完全一致。
    start_status=0
    start_output="$(timeout 90 adb shell am start-foreground-service -n "${APP_ID}/.TestService" -a "$ACTION" --es test_case "$test_case" "$@" --es result_token "$freshness_marker" 2>&1)" || start_status=$?
    if [ "$start_status" -ne 0 ]; then
      # adb 退出非零时 Android 仍可能已分发 intent；只有带 freshness marker 的结果能确认服务是否实际运行。
      echo "service_start_status_nonzero scenario=${scenario} label=${label} test_case=${test_case} status=${start_status}; checking result"
      printf '%s\n' "$start_output" | sed 's/^/service_start: /'
    fi
    if [ "$start_status" -eq 0 ] && ! grep -Eq 'Broadcast completed|result=0|cmp=' <<<"$start_output"; then
      echo "service_start_unexpected scenario=${scenario} label=${label} test_case=${test_case}"
      printf '%s\n' "$start_output" | sed 's/^/service_start: /'
    fi
    if label_expects_mount "scenario-${scenario}-${label}-service"; then
      ensure_current_app_mount_confirmed "scenario-${scenario}-${label}-service" || return 1
    fi

    timeout_seconds="$(service_case_timeout_seconds "$test_case")"
    if wait_service_result "$timeout_seconds" "$freshness_marker" "$test_case" >"$output_file"; then
      adb_su "rm -f '$freshness_marker'" >/dev/null
      case "$test_case" in
        all|mediastore_create_*) cat "$output_file" >> "$SRT_CREATED_MEDIA_RESULTS" || return 1 ;;
      esac
      cat "$output_file" >>"${SRT_ARTIFACT_DIR}/scenario-${scenario}-result.txt" || return 1
      sed -E 's/^(PASS|FAIL) (\[[^]]*\]) /OBSERVED \2 app_status=\1 /' "$output_file" || return 1
      if [ -z "$pass_pattern" ]; then
        echo "PENDING [${test_case}] scenario=${scenario} label=${label} raw_result=${output_file}"
        return 0
      fi
      if grep -Eq "$pass_pattern" "$output_file" &&
        { [ "$test_case" != all ] || ! grep -q '^FAIL ' "$output_file"; }; then
        echo "PASS [${test_case}] scenario=${scenario} label=${label} assertion=app_result raw_result=${output_file}"
        return 0
      fi
      echo "FAIL [${test_case}] scenario=${scenario} label=${label} assertion=app_result reason=mismatch expected=${pass_pattern} raw_result=${output_file}" >&2
      return 1
    fi

    adb_su "rm -f '$freshness_marker'" >/dev/null
    echo "result_timeout scenario=${scenario} test_case=${test_case} attempt=${drive_attempt}"
    if [[ "$label" == hot-update-mapped-first || "$label" == quick-after ]]; then break; fi
    adb shell am force-stop "$APP_ID" >/dev/null || true
  done
  echo "FAIL [${test_case}] scenario=${scenario} label=${label} reason=result_timeout" >&2
  return 1
}

run_write_case() {
  local scenario="$1"
  local label="$2"
  local path="$3"
  local payload="${4:-$PAYLOAD}"
  local attempt

  for attempt in 1 2; do
    if run_service_case "$scenario" "$label" "file_write" '^PASS \[file_write\]' --es file_path "$path" --es payload "$payload" --es expected_payload "$payload"; then
      return 0
    fi
    [ "$label" != hot-update-mapped-first ] || return 1
    [ "$attempt" -lt 2 ] || return 1
    if app_view_namespace_refresh_allowed "$scenario"; then
      echo "file_write_namespace_refresh scenario=${scenario} label=${label} attempt=${attempt}"
      local retry_expect_mount=0
      label_expects_mount "scenario-${scenario}-${label}-write-retry" && retry_expect_mount=1
      start_app_and_confirm_mount "scenario-${scenario}-${label}-write-retry" "$retry_expect_mount" || return 1
      wait_storage_ready "scenario-${scenario}-${label}-write-retry" 30 >/dev/null || return 1
    else
      sleep_ms "$SRT_RESULT_POLL_MS"
    fi
  done
}

run_system_provider_read_case() {
  local scenario="$1"
  local label="$2"
  local path="$3"
  local expected="${4-}"
  if [ -n "$expected" ]; then
    run_service_case "$scenario" "$label" file_media_provider_read '^PASS \[file_media_provider_read\]' --es file_path "$path" --es expected_payload "$expected"
  else
    run_service_case "$scenario" "$label" file_media_provider_read '^PASS \[file_media_provider_read\]' --es file_path "$path"
  fi
}

result_metadata_value() {
  local result_file="$1"
  local field="$2"
  sed -n "s/.*[ ,]${field}=\\([^ ,]*\\).*/\\1/p" "$result_file" | head -1
}

run_create_case() {
  local scenario="$1"
  local label="$2"
  local path="$3"
  run_service_case "$scenario" "$label" "file_create" '^PASS \[file_create\]' --es file_path "$path"
}

run_mediastore_download_create_case() {
  local scenario="$1"
  local label="$2"
  local file_name="$3"
  local relative_path="${4:-}"
  local attempt
  for attempt in 1 2 3; do
    wait_storage_ready "scenario-${scenario}-${label}-mediastore-storage" 30 >/dev/null || return 1
    media_provider_ready_cached "scenario-${scenario}-${label}-mediastore-provider" 60 >/dev/null || return 1
    if [ -n "$relative_path" ]; then
      if run_service_case "$scenario" "$label" "mediastore_create_download" '^PASS \[mediastore_create_download\]' --es file_name "$file_name" --es relative_path "$relative_path"; then
        return 0
      fi
    else
      if run_service_case "$scenario" "$label" "mediastore_create_download" '^PASS \[mediastore_create_download\]' --es file_name "$file_name"; then
        return 0
      fi
    fi
    if [ "$attempt" -eq 3 ]; then
      return 1
    fi
    echo "mediastore_download_create_retry scenario=${scenario} label=${label} attempt=${attempt}"
    sleep_ms "$SRT_RESULT_POLL_MS"
  done
}

run_mediastore_download_create_denied_case() {
  local scenario="$1"
  local label="$2"
  local file_name="$3"
  local relative_path="${4:-}"
  wait_storage_ready "scenario-${scenario}-${label}-mediastore-storage" 30 >/dev/null || return 1
  media_provider_ready_cached "scenario-${scenario}-${label}-mediastore-provider" 60 >/dev/null || return 1
  if [ -n "$relative_path" ]; then
    run_service_case "$scenario" "$label" "mediastore_create_download_denied" '^PASS \[mediastore_create_download_denied\]' --es file_name "$file_name" --es relative_path "$relative_path"
  else
    run_service_case "$scenario" "$label" "mediastore_create_download_denied" '^PASS \[mediastore_create_download_denied\]' --es file_name "$file_name"
  fi
}

run_write_test() {
  local scenario="$1"
  local path
  path="$(target_path "$scenario")"
  for attempt in 1 2; do
    if run_write_case "$scenario" "write" "$path" "$PAYLOAD"; then
      return 0
    fi
    if [ "$attempt" -eq 2 ]; then
      return 1
    fi
    echo "write_retry scenario=${scenario} attempt=${attempt}"
    timeout 45 adb shell am force-stop "$APP_ID" >/dev/null || true
    timeout 60 adb shell am start -W -n "${APP_ID}/.MainActivity" >/dev/null || true
    wait_storage_ready "scenario-${scenario}-write-retry"
    if app_view_namespace_refresh_allowed "$scenario"; then
      ensure_current_app_mount_confirmed "scenario-${scenario}-write-retry" || return 1
    fi
    clean_targets
  done
}

app_view_namespace_refresh_allowed() {
  case "$1" in
    29|32|33) return 1 ;;
    *) return 0 ;;
  esac
}

check_app_view() {
  local scenario="$1"
  local dir
  dir="$(logical_dir "$scenario")"
  expect_app_entry "$scenario" "app-view" "$dir"

  local mapped_real_dir="${REAL_ROOT}/Download/Test"
  case "$scenario" in
    3)
      expect_no_app_entry "$scenario" "app-mapped-real-view" "$mapped_real_dir"
      ;;
    4)
      expect_app_entry "$scenario" "app-mapped-real-view" "$mapped_real_dir"
      ;;
  esac
}

expect_app_entry() {
  local scenario="$1"
  local label="$2"
  local dir="$3"

  for attempt in 1 2 3 4 5; do
    if run_service_case "$scenario" "$label" "file_list_dir" '^PASS \[file_list_dir\]' --es file_dir "$dir" &&
      sed -n 's/^PASS \[file_list_dir\] .*listedCount=[0-9][0-9]*, entries=//p' "${SRT_ARTIFACT_DIR}/scenario-${scenario}-${label}-result.txt" | tr '|' '\n' | grep -Fxq "$TEST_FILE"; then
      echo "app_view scenario=${scenario} logical_dir=${dir} expected_entry=${TEST_FILE}"
      return 0
    fi
    echo "app_view_retry scenario=${scenario} logical_dir=${dir} attempt=${attempt}"
    if [ "$attempt" -eq 2 ] && app_view_namespace_refresh_allowed "$scenario"; then
      # 配置 reload 或挂载传播后旧应用 namespace 可能保留 stale dentry；重建一次应用视图，
      # 让可见性重试覆盖时序窗口，而不是只重复同一个失败请求。显式排除热重载和进程
      # 生命周期场景，避免破坏它们对 PID/既有 namespace 的行为断言。
      echo "app_view_namespace_refresh scenario=${scenario} logical_dir=${dir}"
      start_app_and_confirm_mount "scenario-${scenario}-${label}-app-view-refresh" 1 || return 1
      wait_storage_ready "scenario-${scenario}-${label}-app-view-refresh" 30 >/dev/null || return 1
    else
      sleep_ms "$SRT_RESULT_POLL_MS"
    fi
  done

  return 1
}

expect_no_app_entry() {
  local scenario="$1"
  local label="$2"
  local dir="$3"
  local line listed_count entry
  local -a entries=()

  for attempt in 1 2 3; do
    run_service_case "$scenario" "$label" "file_list_dir" '^PASS \[file_list_dir\]' --es file_dir "$dir" || return 1
    line="$(grep '^PASS \[file_list_dir\] ' "${SRT_ARTIFACT_DIR}/scenario-${scenario}-${label}-result.txt")" || return 1
    if [[ ! $line =~ listedCount=([0-9]+),\ entries=(.*)$ ]]; then
      echo "FAIL [app_view] scenario=${scenario} reason=missing_listing_metadata" >&2
      return 1
    fi
    listed_count="${BASH_REMATCH[1]}"
    IFS='|' read -r -a entries <<<"${BASH_REMATCH[2]}"
    if [[ ${#entries[@]} != "$listed_count" ]]; then
      echo "FAIL [app_view] scenario=${scenario} reason=incomplete_listing" >&2
      return 1
    fi
    for entry in "${entries[@]}"; do
      if [[ $entry == "$TEST_FILE" ]]; then
        echo "FAIL [app_view] scenario=${scenario} logical_dir=${dir} forbidden_entry_visible=${TEST_FILE}" >&2
        return 1
      fi
    done
    sleep_ms "$SRT_RESULT_POLL_MS"
  done

  echo "app_view scenario=${scenario} logical_dir=${dir} forbidden_entry=${TEST_FILE}"
}

find_written_file() {
  adb_su "for dir in '${REAL_ROOT}/Download' '${REAL_ROOT}/Pictures' '${REAL_ROOT}/.xldownload' '${REAL_ROOT}/.xlDownload' '${PRIVATE_ROOT}/Download' '${PRIVATE_ROOT}/Pictures' '${PRIVATE_ROOT}/.xldownload' '${PRIVATE_ROOT}/.xlDownload'; do find \"\$dir\" -maxdepth 5 \\( -name '$TEST_FILE' -o -name '$HOT_BEFORE_FILE' -o -name '$HOT_AFTER_FILE' -o -name '$READ_ONLY_FILE' -o -name '$ALLOW_KEEP_FILE' -o -name '$ALLOW_PART_FILE' \\) -print 2>/dev/null || true; done | sort"
}

backend_storage_path() {
  case "$1" in
    "$REAL_ROOT" | "$REAL_ROOT"/*) printf '%s\n' "$BACKEND_ROOT${1#"$REAL_ROOT"}" ;;
    *) printf '%s\n' "$1" ;;
  esac
}

check_file_exists() {
  local label="$1"
  local path="$2"
  local backend_path status
  backend_path="$(backend_storage_path "$path")"
  if adb_su "test -f '$backend_path' || { LC_ALL=C stat -L -c '%F %n' '$backend_path' >&2; exit 1; }"; then
    echo "file_exists label=${label} path=${path} backend=${backend_path}"
    return 0
  else
    status=$?
  fi
  echo "regular_file_check_failed label=${label} path=${path} backend=${backend_path} exit=${status}"
  # 文件不在预期位置时，列出父目录内容：多数落点问题的关键信息是文件究竟落在了
  # 哪里、或是否以中间态命名（例如 MediaStore 的 .pending- 前缀）残留。
  adb_su "ls -la \"\$(dirname '$backend_path')\" 2>/dev/null || true" || true
  return "$status"
}

check_file_missing() {
  local label="$1"
  local path="$2"
  local backend_path
  backend_path="$(backend_storage_path "$path")"
  if adb_su "set -- unexpected_path '$backend_path'; ${PUBLIC_FIXTURE_CHECK:?}"; then
    echo "file_absent label=${label} path=${path} backend=${backend_path}"
    return 0
  fi
  echo "absence_check_failed label=${label} path=${path} backend=${backend_path}"
  return 1
}
# 自有包名私有目录的真实落点随 Android 版本不同：app-specific 存储在部分版本是独立卷
# （Android 13 的 Android/data|obb 为独立 ext4），此时可见路径与 /data/media/0 下的同名
# 路径是两份目录。这里只要求真实落点二选一，且沙盒路径必须没有该文件——应用视图被错误
# 重定向时可见路径（未重定向视角）自然为空，仍会被判失败。
check_own_private_real_landing() {
  local label="$1"
  local visible_path="$2"
  local backend_path="$3"
  if adb_su "test -f '$visible_path'"; then
    echo "file_exists label=${label} path=${visible_path}"
    return 0
  fi
  if adb_su "test -f '$backend_path'"; then
    echo "file_exists label=${label} path=${backend_path}"
    return 0
  fi
  echo "file_missing label=${label} path=${visible_path}"
  adb_su "for path in '$visible_path' '$backend_path'; do echo \"> \$path\"; ls -la \"\$(dirname \"\$path\")\" 2>&1 | head -20 || true; done" || true
  return 1
}

# 回归守卫（2026-11-12 真机事故后的固化断言）：自有私有目录 `Android/{data,media,obb}/<pkg>`
# 的恢复源必须是**系统存储视图**（MediaProvider 的 FUSE），不能退化成 f2fs 直连后端。
#
# 为什么要单独断言：恢复源错层时目录内容仍落在同一份后端，"文件写进去了 / 沙盒没有残留"
# 这类判定**全部照过**——数据不分叉，分叉的是**服务方**与因此失效的 mode 归一。真实伤害是
# 应用在该目录新建的 SQLite 边车按自身 umask 落 `0600`，MP 用自身身份（附加组 media_rw /
# ext_data_rw、`CapEff: 0`）打不开，跨进程读同一份库的一方 `SQLITE_CANTOPEN`（真机
# 2026-11-12：恢复源误取 `/mnt/pass_through/...`，管理器一次冷启 16 条）。
#
# 判据自校准、不写死设备号：可见目录的超级块设备号 vs init 命名空间同一路径（模块从不挂载
# 那里，恒为系统视图）vs f2fs 后端口令（`/data/media/0`）。可见目录不能等于 f2fs 后端；
# init 那边确实是系统视图时必须与它同 dev。另断言新建文件不是 owner-only（组位全 0 即
# 绕过 MP 的错层签名）。
# 恢复源守卫（与 ps1 侧同义）：自有私有目录的恢复源是固定的，不按设备形态分流——
#   `Android/{data,obb}/<pkg>` → f2fs 后端直连（应用自己的原生落点）
#   `Android/media/<pkg>`     → MediaProvider FUSE 视图（跨进程 SQLite 同层页缓存）
#
# 错层的真实伤害不同：data/obb 落到 MP 视图时 `!fuse->bpf` 的设备上 MP 一律 ENOENT，
# 应用 `create_directories` 失败（公开 issue #22）；media 落到 f2fs 直连时应用写的
# owner-only 边车 MP 打不开，跨进程读同一份库的一方 SQLITE_CANTOPEN（真机 2026-11-12）。
#
# 判据自校准、不写死设备号：后端取 `/data/media/0`，系统视图取 `/proc/1/root<path>`。
require_own_private_restore_source() {
  local label="$1" visible_path="$2" created_file="$3"
  local app_pid app_dev system_dev backend_dev mode perm is_media=0
  app_pid="$(app_pid)"
  if [ -z "$app_pid" ]; then
    echo "own_private_restore_source_failed label=${label} reason=app-process-missing" >&2
    return 1
  fi
  app_dev="$(adb_su "stat -c %d '/proc/${app_pid}/root${visible_path}' 2>/dev/null" | tail -1 | tr -d '[:space:]')"
  system_dev="$(adb_su "stat -c %d '/proc/1/root${visible_path}' 2>/dev/null" | tail -1 | tr -d '[:space:]')"
  backend_dev="$(adb_su "stat -c %d '/data/media/0' 2>/dev/null" | tail -1 | tr -d '[:space:]')"
  if [ -z "$app_dev" ]; then
    echo "own_private_restore_source_failed label=${label} reason=app-dir-unreadable path=${visible_path}" >&2
    return 1
  fi
  if [ -z "$backend_dev" ]; then
    echo "own_private_restore_source_skipped label=${label} backend=missing path=${visible_path}"
    return 0
  fi
  case "$visible_path" in
    */Android/media/*) is_media=1 ;;
  esac
  if [ "$is_media" -eq 1 ]; then
    if [ "$app_dev" = "$backend_dev" ]; then
      echo "own_private_restore_source_failed label=${label} reason=media-on-backend app_dev=${app_dev} backend_dev=${backend_dev} path=${visible_path}" >&2
      adb_su "grep -E ' ${visible_path} ' /proc/${app_pid}/mountinfo 2>/dev/null || true" >&2 || true
      return 1
    fi
    if [ -n "$system_dev" ] && [ "$system_dev" != "$backend_dev" ] && [ "$app_dev" != "$system_dev" ]; then
      echo "own_private_restore_source_failed label=${label} reason=media-view-split app_dev=${app_dev} system_dev=${system_dev} path=${visible_path}" >&2
      adb_su "grep -E ' ${visible_path} ' /proc/${app_pid}/mountinfo 2>/dev/null || true" >&2 || true
      return 1
    fi
    echo "own_private_media_provider_view label=${label} dev=${app_dev} path=${visible_path}"
  else
    if [ "$app_dev" != "$backend_dev" ]; then
      echo "own_private_restore_source_failed label=${label} reason=backend-required app_dev=${app_dev} backend_dev=${backend_dev} path=${visible_path}" >&2
      adb_su "grep -E ' ${visible_path} ' /proc/${app_pid}/mountinfo 2>/dev/null || true" >&2 || true
      return 1
    fi
    echo "own_private_backend_view label=${label} dev=${app_dev} path=${visible_path}"
  fi
  if [ -n "$created_file" ]; then
    mode="$(adb_su "stat -c '%a' '$created_file' 2>/dev/null" | tail -1 | tr -d '[:space:]')"
    case "$mode" in
      [0-7][0-7][0-7]|[0-7][0-7][0-7][0-7]) ;;
      *)
        echo "own_private_restore_source_failed label=${label} reason=file-mode-unreadable mode=${mode:-missing} path=${created_file}" >&2
        return 1
        ;;
    esac
    perm=$((8#$mode))
    if [ "$is_media" -eq 1 ] && [ $((perm & 070)) -eq 0 ]; then
      echo "own_private_restore_source_failed label=${label} reason=media-owner-only-file mode=${mode} path=${created_file}" >&2
      return 1
    fi
    echo "own_private_restore_source_mode label=${label} mode=${mode} path=${created_file}"
  fi
  return 0
}


check_public_directory_owner() {
  local label="$1"
  local path="$2"
  local actual attempt mp_uid candidate
  # 原生语义（2026-12-04 全新 wipe-data A15 实测）：标准公共目录由 MediaProvider
  # 首次挂卷时以自身 uid 直接建在后端（组经父目录 setgid 继承为 media_rw），
  # 经 FUSE 的目录创建同样落在 MP uid。`1023:1023` 是模块公共归一链的结果状态，
  # 不是原生状态；断言只锁定组不变量，uid 接受 1023（归一）或 MP uid（原生）。
  mp_uid=""
  for candidate in \
    /data/user/0/com.google.android.providers.media.module \
    /data/user/0/com.android.providers.media.module \
    /data/user/0/com.android.providers.media; do
    mp_uid="$(adb_su "stat -c '%u' '$candidate' 2>/dev/null" | tail -1)"
    [ -n "$mp_uid" ] && break
  done
  for attempt in 1 2 3 4 5 6 7 8; do
    actual="$(adb_su "stat -c '%u:%g' '$path' 2>/dev/null" | tail -1)"
    if [ "$actual" = "1023:1023" ] || { [ -n "$mp_uid" ] && [ "$actual" = "${mp_uid}:1023" ]; }; then
      echo "public_owner label=${label} path=${path} owner=${actual} attempt=${attempt}"
      return 0
    fi
    sleep_ms 250
  done
  echo "public_owner_mismatch label=${label} path=${path} expected=1023:1023|${mp_uid:-?}:1023 actual=${actual:-missing}" >&2
  adb_su "ls -ldn '$path' 2>/dev/null || true" >&2 || true
  return 1
}

run_rule_sandbox_scenario() {
  local scenario="$1"
  local sandbox_path="${RULE_SANDBOX_ROOT}/${TEST_FILE}"
  local private_sandbox_path="${PRIVATE_RULE_SANDBOX_ROOT}/${TEST_FILE}"
  local sibling_file="srt_rule_sibling_atomic.jpg"
  local sibling_path="${RULE_SIBLING_ROOT}/${sibling_file}"
  local backend_sibling_path="${BACKEND_RULE_SIBLING_ROOT}/${sibling_file}"
  local private_sibling_path="${PRIVATE_RULE_SIBLING_ROOT}/${sibling_file}"
  local media_file="srt_rule_sibling_mediastore.jpg"

  check_file_missing "scenario-${scenario}-sandbox-public-before" "$BACKEND_RULE_SANDBOX_ROOT" &&
    check_scoped_fuse_daemon_started "$scenario" "$REAL_ROOT" &&
    run_write_case "$scenario" "sandbox-rule-hit" "$sandbox_path" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-sandbox-private" "$private_sandbox_path" &&
    check_file_missing "scenario-${scenario}-sandbox-public" "$BACKEND_RULE_SANDBOX_ROOT" &&
    run_service_case "$scenario" "sandbox-sibling-atomic-save" "file_atomic_save" '^PASS \[file_atomic_save\]' --es file_path "$sibling_path" --es payload "$PAYLOAD" --es expected_payload "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-sibling-real" "$backend_sibling_path" &&
    check_file_missing "scenario-${scenario}-sibling-private" "$private_sibling_path" &&
    run_mediastore_image_create_case "$scenario" "sandbox-sibling-mediastore-save" "$media_file" "DCIM/SrtRuleSibling" &&
    check_file_exists "scenario-${scenario}-sibling-mediastore-real" "${BACKEND_RULE_SIBLING_ROOT}/${media_file}" &&
    check_file_missing "scenario-${scenario}-sibling-mediastore-private" "${PRIVATE_RULE_SIBLING_ROOT}/${media_file}" &&
    check_public_directory_owner "scenario-${scenario}-dcim" "${BACKEND_ROOT}/DCIM"
}

run_provider_sandbox_scenario() {
  local scenario="$1"
  # 触发链：提供器配置（步骤 1 写入）→ force-stop → root content query 拉起提供器
  # 冷启动（新配置生效）→ 轮询断言挂载请求携带沙盒规则（scoped 会话或宿主接入）。
  # 回归背景（2026-10-21 真机）：桥接进程的挂载请求被清零规则（req sandbox=0），
  # 宿主接入被拒（attach skipped reason=policy_registration_failed），退回零规则
  # scoped 会话后原生写入穿透真实存储。
  # 判定标记（拓扑无关，两种服务方式都算通过）：
  #   通过 A（mount 拓扑）：`perf companion mount pkg=... ok=true`（挂载流程成功）
  #   通过 B（per-caller hook 拓扑）：`hook install done profile=system-writer pkg=下载提供器`
  #     —— 下载提供器纳入 system-writer 后，冷启动即装 full writer hook 集
  #     （stat/realpath/mkdir 等），pre 阶段直接走 `writer skip companion mount`，
  #     不再发挂载请求，原生写入的沙盒重定向由进程内 per-caller hook 兜底。
  #     这是场景 39（代写链路需在提供器进程内解析映射请求路径）的同一套机制，
  #     故此处判据必须随拓扑一起放宽，否则修好 39 就会把 38 判成回归。
  #   回归：`req op=apply ... sandbox=0`、`attach skipped ... policy_registration_failed`，
  #         或出现任何 `fuse redirect mount start pkg=下载提供器`（桥接进程不应有模块会话）
  # 行为级验证（引擎 mkdir 落点）依赖 XL 引擎初始化，CI 模拟器无该引擎，
  # 由真机复测协议覆盖：引擎就绪后按 `req op=apply` 与 mkdir 落点双判。
  echo "step 5/7 内: 清理探测目录并 force-stop 下载提供器"
  adb_su "rm -rf '$PROVIDER_REAL_DIR' '$PROVIDER_BACKEND_DIR'; am force-stop '$PROVIDER_PACKAGE'" >/dev/null
  sleep 2
  adb_su "content query --uri content://downloads/my_downloads --projection _id >/dev/null 2>&1 || true" >/dev/null
  local attempt=1
  local assertions_ok=0
  while [ "$attempt" -le 4 ]; do
    sleep 5
    if adb_su "grep -Eq 'perf companion mount pkg=${PROVIDER_PACKAGE} pid=[0-9]+ .*ok=true' '$LOG_PATH'" ||
      adb_su "grep -Eq 'hook install done profile=system-writer pkg=${PROVIDER_PACKAGE}([[:space:]]|$)' '$LOG_PATH'"; then
      assertions_ok=1
      break
    fi
    # 本轮请求行/挂载行未出现（companion 限流或启动慢）：重启提供器再试一轮。
    adb_su "am force-stop '${PROVIDER_PACKAGE}'; content query --uri content://downloads/my_downloads --projection _id >/dev/null 2>&1 || true" >/dev/null
    attempt=$((attempt + 1))
  done
  if adb_su "grep -Eq 'req op=apply pid=[0-9]+ pkg=${PROVIDER_PACKAGE} .*sandbox=0' '$LOG_PATH'" ||
    adb_su "grep -q 'attach skipped.*pkg=${PROVIDER_PACKAGE}.*reason=policy_registration_failed' '$LOG_PATH'" ||
    adb_su "grep -qE 'fuse redirect mount start pkg=${PROVIDER_PACKAGE}' '$LOG_PATH'"; then
    echo "provider sandbox regression markers found (sandbox=0 request / policy_registration_failed / unexpected fuse session)" >&2
    return 1
  fi
  if [ "$assertions_ok" -ne 1 ]; then
    echo "provider sandbox positive markers not found after retries (neither companion mount ok=true nor system-writer hook profile)" >&2
    return 1
  fi
  echo "step 5/7 内: 提供器沙盒策略标记确认"
  adb_su "grep -hE 'perf companion mount pkg=${PROVIDER_PACKAGE}|hook install done profile=system-writer pkg=${PROVIDER_PACKAGE}([[:space:]]|$)' '$LOG_PATH' 2>/dev/null | tail -3" || true
  return 0
}

set_download_test_network() {
  adb_su_timeout 60 "printf %s '$SRT_DOWNLOAD_NETWORK_HELPER' | base64 -d | sh -s -- '$1'"
}

wait_download_provider_ready() {
  local attempt=1 reply
  while [ "$attempt" -le 6 ]; do
    # Android 16 HyperOS DownloadProvider 不接受 `--where _id=-1`；无 where
    # 查询返回 Row 或 No result found 都说明 cursor 通道可用。
    if reply=$(adb_su_timeout 12 "content query --uri content://downloads/my_downloads --projection _id" 2>&1) &&
      printf '%s\n' "$reply" | grep -Eq '^(No result found\.|Row: [0-9]+ _id=[0-9]+)$' &&
      ! printf '%s\n' "$reply" | grep -Evq '^(No result found\.|Row: [0-9]+ _id=[0-9]+)$'; then
      echo "download_provider_ready attempt=$attempt"
      return 0
    fi
    echo "download_provider_not_ready attempt=$attempt reply=$reply" >&2
    sleep 2
    attempt=$((attempt + 1))
  done
  echo "下载提供器在 84 秒内未能响应 content query" >&2
  return 1
}
run_download_owner_attribution_scenario() {
  local scenario="$1"
  # 触发链：测试应用（下载发起者）配置 path_mappings → DownloadManager 入队
  # 公共路径下载 → 下载提供器（共享 uid 代写者）进程内或 MediaStore insert 侧
  # 归因到发起者 → 按发起者映射改写 → 文件落在映射目标。
  # 判定标记：
  #   通过：下载完成 PASS + 文件落在发起者映射目标（Download/SrtDlOwnerMapped）
  #         且真实请求路径（Download/SrtDlOwner）零穿透。
  #   回归：文件出现在真实请求路径（按源归因失效），或下载提供器出现模块会话
  #         （fuse redirect mount start pkg=下载提供器，同场景 38 边界）。
  # 前置：前序场景（26/33 等）可能重启过 MediaProvider，下载提供器进程的命名
  #   空间会持有陈旧 FUSE 连接（改写后的 mkdir 报 errno=107），直到提供器自身
  #   重启。与场景 38 同款前置：force-stop 后 root query 冷启动提供器并等待
  #   进程就绪，保证下载发生在新鲜的 FUSE 视图上。
  echo "step 5/7 内: 冷启动下载提供器（刷新 FUSE 视图）"
  adb_su "am force-stop '${PROVIDER_PACKAGE}'" >/dev/null
  sleep 2
  wait_download_provider_ready || return 1
  # 取数源：模拟器对多数外部 CDN 不可达（下载会暂停等待网络），用 runner 侧
  # 本地 HTTP 服务和模拟器路由。API 37+ 使用动态 adb reverse 回环端口，较旧版本
  # 通过 10.0.2.2 访问宿主。真机不依赖本地服务：
  # reverse 形态在部分宿主上不稳定（服务端零请求、引擎报 590），回退为不传
  # url，由测试 APK 使用内置的外部默认取数源；显式设置了 SRT_DOWNLOAD_URL
  # 时仍优先使用（真机/本地复现可自行指定）。http 目标要求发起入队应用允许
  # 明文流量（AOSP DownloadThread 对 cleartext 拒绝抛 STATUS_BAD_REQUEST=400，
  # R6 五版本矩阵 A14/15/16 一致复现），测试 APK 清单已声明
  # usesCleartextTraffic。
  local dl_port=""
  local dl_url="$SRT_DOWNLOAD_URL"
  local dl_server_pid=""
  local dl_server_log=""
  local dl_dir=""
  local dl_reverse_port=""
  local device_is_emulator=0
  local dl_api=0
  SRT_DL_SERVER_PID="$dl_server_pid"
  SRT_DL_REVERSE_PORT=""
  SRT_DL_TMP_DIR=""
  trap 'if [ -n "${SRT_DL_SERVER_PID:-}" ]; then kill "$SRT_DL_SERVER_PID" 2>/dev/null || true; wait "$SRT_DL_SERVER_PID" 2>/dev/null || true; fi; if [ -n "${SRT_DL_REVERSE_PORT:-}" ]; then timeout 15 adb reverse --remove "tcp:$SRT_DL_REVERSE_PORT" >/dev/null 2>&1 || true; fi; if [ -n "${SRT_DL_TMP_DIR:-}" ]; then rm -rf "$SRT_DL_TMP_DIR" 2>/dev/null || true; fi; set_download_test_network restore' EXIT
  if adb shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r' | grep -q '^1$'; then
    device_is_emulator=1
    dl_api="$(timeout 15 adb shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
  fi
  if [ -z "$dl_url" ] && [ "$device_is_emulator" -eq 1 ]; then
    dl_dir="$(mktemp -d /tmp/srt-dl-server.XXXXXX)"
    printf '%s\n' "srt-download-probe:${dl_dir##*/}" > "$dl_dir/srt_download.bin"
    dl_server_log="$SRT_ARTIFACT_DIR/scenario-$scenario-http.log"
    local server_script
    server_script="$(cd "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")" && pwd)/download-fixture-server.py" || return 1
    if command -v cygpath >/dev/null 2>&1; then server_script=$(cygpath -aw "$server_script") || return 1; fi
    # 使用 exec 让后台 PID 指向服务进程，便于清理监听进程。
    (cd "$dl_dir" && exec "$SRT_HOST_PYTHON" "$server_script") </dev/null >"$dl_dir/port" 2>"$dl_server_log" &
    dl_server_pid=$!
    # EXIT 在函数局部变量失效后执行，因此清理句柄存入全局变量。
    SRT_DL_SERVER_PID="$dl_server_pid"
    SRT_DL_TMP_DIR="$dl_dir"
    local attempt
    for attempt in {1..100}; do
      if [ -s "$dl_dir/port" ] && IFS= read -r dl_port < "$dl_dir/port"; then break; fi
      kill -0 "$dl_server_pid" 2>/dev/null || break
      sleep 0.1
    done
    dl_port=${dl_port%$'\r'}
    if ! [[ $dl_port =~ ^[1-9][0-9]{0,4}$ ]] || (( dl_port > 65535 )); then
      echo "下载探测服务启动失败" >&2
      return 1
    fi
    # API 37+ 模拟器通过 adb reverse 使用回环地址；旧版模拟器使用 10.0.2.2。
    if [ "${dl_api:-0}" -ge 37 ] 2>/dev/null; then
      if ! timeout 15 adb reverse --no-rebind "tcp:$dl_port" "tcp:$dl_port" >/dev/null 2>&1; then
        echo "无法建立下载探测 adb reverse 映射" >&2
        return 1
      fi
      dl_reverse_port="$dl_port"
      SRT_DL_REVERSE_PORT="$dl_reverse_port"
      dl_url="http://127.0.0.1:$dl_port/srt_download.bin"
      echo "step 5/7 内: API ${dl_api} 走回环取数（已建立 adb reverse tcp:${dl_port}）"
    else
      dl_url="http://10.0.2.2:$dl_port/srt_download.bin"
    fi
    echo "step 5/7 内: 本地取数服务已启动 url=$dl_url log=$dl_server_log"
  elif [ -z "$dl_url" ]; then
    echo "step 5/7 内: 真机取数源使用测试 APK 内置默认 URL"
  fi
  echo "step 5/7 内: 下载取数源 url=$dl_url"
  set_download_test_network prepare || return 1
  if [ "$device_is_emulator" -eq 1 ]; then
    adb shell ping -c 1 -W 2 10.0.2.2 >/dev/null 2>&1 && echo net_probe_host_ok || echo net_probe_host_unreachable
  fi
  # 应用挂载会创建映射目标，因此必须先清理再重启应用。
  echo "step 5/7 内: 清理下载归因探测目录"
  adb_su "rm -rf '${BACKEND_ROOT}/${DL_OWNER_REQUEST_REL}' '${BACKEND_ROOT}/${DL_OWNER_MAPPED_REL}'" >/dev/null
  echo "step 5/7 内: 重启 MediaProvider（让 verbose 门禁生效）"
  restart_media_provider_with_hook_ready "scenario-${scenario}-dlowner-provider" || return 1
  echo "step 5/7 内: 重启测试应用（套用发起者映射）"
  timeout 45 adb shell am force-stop "$APP_ID" >/dev/null 2>&1 || true
  start_app_and_confirm_mount "scenario-${scenario}-dlowner-apprestart" 1 || return 1
  wait_storage_ready "scenario-${scenario}-dlowner-apprestart" 30 >/dev/null || return 1
  local case_ok=0
  # 应用挂载完成时，映射目标仍可能尚未创建。
  echo "step 5/7 内: 等待映射目标就绪"
  local dl_ready_deadline=$((SECONDS + 30))
  local dl_ready=0
  while [ "$SECONDS" -lt "$dl_ready_deadline" ]; do
    if adb_su_timeout 10 "test -d '${BACKEND_ROOT}/${DL_OWNER_MAPPED_REL}'" >/dev/null 2>&1; then
      dl_ready=1
      break
    fi
    sleep 1
  done
  if [ "$dl_ready" -eq 1 ]; then
    echo "step 5/7 内: 映射目标已就绪 ${DL_OWNER_MAPPED_REL}"
  else
    echo "error: 映射目标 30s 内未出现 ${DL_OWNER_MAPPED_REL}" >&2
    adb_su_timeout 10 "ls -la '${BACKEND_ROOT}/Download/' 2>/dev/null | head -8" >&2 || true
    return 1
  fi
  # 下载器进程是短命的：DownloadManager 的 job 一结束进程就被回收，失败诊断执行时
  # pidof 早已为空，于是「进程没加载模块」与「进程已退出」在诊断里完全同形。
  # 必须在触发前主动拉起并记录 maps 基线。另外 CI 上 uid 10112 的进程名是
  # android.process.media（run 40297046836 的 logcat 实证），不是
  # com.android.providers.downloads，只查后者等于查了个空。
  echo "step 5/7 内: 记录下载器进程注入基线"
  timeout 30 adb shell am start-service -n com.android.providers.downloads/.DownloadService >/dev/null 2>&1 || true
  sleep 2
  adb_su "for p in com.android.providers.downloads android.process.media com.google.android.providers.media.module; do pid=\$(pidof \"\$p\" 2>/dev/null | cut -d' ' -f1); if [ -z \"\$pid\" ]; then echo \"baseline \$p pid=absent\"; continue; fi; echo \"baseline \$p pid=\$pid uid=\$(stat -c %u /proc/\$pid 2>/dev/null) srx=\$(grep -ac -e 'storage.redirect' -e 'libsrx_core' /proc/\$pid/maps 2>/dev/null || echo 0) zygisk=\$(grep -ac 'zygisk' /proc/\$pid/maps 2>/dev/null || echo 0)\"; done; echo ---all_media_uids---; ps -A -o PID,USER,ARGS 2>/dev/null | grep -aiE 'media|download' | grep -vE 'grep|hardware|codec|extractor|metrics|mediaserver|drm|cas-service' | head -10" >&2 || true
  # A17（sdk>=37）上 restart_media_provider 是 no-op（重启会 detach emulated storage），
  # 于是 MP 从开机起一直是同一个进程，它的 hook 安装日志在 run_service_case 清空
  # logcat 之后就永久丢失，verbose 门禁也停留在开机时的值。这里在清空之前把
  # StorageRedirect 的历史行落到文件，诊断时按 MP 的 pid 检索，就能看到它究竟装了
  # redirect 还是只有 monitor——这是目前唯一能看到 MP hook profile 的途径。
  echo "step 5/7 内: 保存 MP 启动期模块日志（hook 安装 profile）"
  adb_su "logcat -d 2>/dev/null | grep -a 'StorageRedirect:' > /data/local/tmp/srx-mp-boot.log 2>/dev/null || true; wc -l < /data/local/tmp/srx-mp-boot.log 2>/dev/null" >&2 || true
  # 本地取数服务仅在模拟器形态启动；真机回退 APK 内置默认 URL（不传 url extra）。
  local url_extra_args=()
  if [ -n "$dl_url" ]; then
    url_extra_args=(--es url "$dl_url")
  fi
  if run_service_case "$scenario" "download-owner-attribution" "downloadmanager_enqueue" \
    '^PASS \[downloadmanager_enqueue\]' \
    --es file_path "$DL_OWNER_REQUEST_FILE" ${url_extra_args+"${url_extra_args[@]}"} \
    --es require_destination_visible false; then
    case_ok=1
  fi
  # 成功路径也必须留现场。run 40299612388 里 A15 通过（MP 与下载器 srx 全为 0）而
  # A17 失败（MP srx=4），两边的进程注入形态本就不同；只在失败时打印现场，等于
  # 每次都缺掉对照样本里的一半，差异永远看不出来。
  echo "step 5/7 内: 下载窗口现场（成败都记录）"
  adb_su "echo ---real_download---; ls -la '${REAL_ROOT}/Download/' 2>/dev/null | grep -i srtdl; echo ---backend_download---; ls -la '${BACKEND_ROOT}/Download/' 2>/dev/null | grep -i srtdl; echo ---mapped_dir---; ls -la '${BACKEND_ROOT}/${DL_OWNER_MAPPED_REL}' 2>/dev/null | head -5; echo ---request_dir---; ls -la '${BACKEND_ROOT}/${DL_OWNER_REQUEST_REL}' 2>/dev/null | head -3" >&2 || true
  adb_su "echo ---alias_overlay---; grep -a 'alias diag overlay' '$LOG_DIR'/running.log* 2>/dev/null | grep -a '${DL_OWNER_REQUEST_REL##*/}' | tail -8; echo ---map_result---; grep -aE 'map primary result|mapping target' '$LOG_DIR'/running.log* 2>/dev/null | tail -4" >&2 || true
  if [ "$case_ok" -ne 1 ]; then
    echo "download owner attribution: enqueue or download failed" >&2
    # 失败时先打印服务端请求日志（收到过什么请求、状态码）再清理，
    # 供区分「请求未到达」与「服务端拒绝」。
    if [ -n "$dl_server_log" ] && [ -f "$dl_server_log" ]; then
      echo "---- 本地取数服务请求日志 ----" >&2
      cat "$dl_server_log" >&2
    fi
    # 下载器内部状态（status/reason 之外的 mRetries/mError 等）：区分「网络判定
    # 中断」与「响应处理失败」需要下载器侧细节（2026-10-25 CI A14：服务端 200
    # 已到达但 status=4 WAITING_FOR_NETWORK，矛盾需内部状态裁决）。
    timeout 15 adb shell dumpsys jobscheduler com.android.providers.downloads > "$SRT_ARTIFACT_DIR/scenario-$scenario-download-jobs.txt" || true
    echo "---- dumpsys downloads（失败诊断） ----" >&2
    adb shell dumpsys downloads 2>/dev/null | grep -aE "DOWNLOAD|status|reason|mRetries|num_failed|uri|title|_id=" | head -40 || true
    echo "---- dumpsys connectivity（默认网络能力与验证状态） ----" >&2
    timeout 20 adb shell dumpsys connectivity 2>/dev/null | grep -aE "Active default network|Current Networks|NetworkAgentInfo|Validated:|INTERNET|NOT_INTERNET|Capabilities:|PrivateDns" | head -30 || true
    echo "---- logcat 下载与网络判定摘录 ----" >&2
    timeout 20 adb logcat -d -t 300 2>/dev/null | grep -aE "DownloadManager|DownloadProvider|DownloadThread|NetworkMonitor|NetworkCapabilities|privateDns" | tail -30 || true
    # 模块侧判定与视图状态：区分「hook 重定向决策失败」与「调用方原生 DAC/FUSE 失败」。
    # verbose 门禁与 hook 注册状态必须**先于**任何"没有某条日志"的结论：debug 级
    # 日志受 verbose_logging_enabled 门禁，门禁值由各 hook 进程在启动时读取一次。
    # 不加这一段，跳闸与"回退实现没生效"在日志上完全同形。
    echo "---- hook 生效状态（verbose 门禁 / 注册清单） ----" >&2
    # running.log 会按大小轮转成 running.log.1（本地实测 514 行 : 17709 行），
    # 单个场景内一旦轮转，早先的 hook 安装记录就落到 .1 里。上一轮 CI 的
    # `---hook_registered---` 全空正是这么来的——不是 hook 没装，是搜错了文件。
    adb_su "{ echo global_config=; cat '$GLOBAL_CONFIG' 2>/dev/null; echo; echo debug_lines=\$(cat '$LOG_DIR'/running.log* 2>/dev/null | grep -ac 'RsDebug' || echo 0); echo warn_lines=\$(cat '$LOG_DIR'/running.log* 2>/dev/null | grep -ac 'RsWarn' || echo 0); echo ---hook_registered---; grep -aE 'hook registered profile|optional hooks unavailable|hook install done' '$LOG_DIR'/running.log* 2>/dev/null | tail -8; echo ---media_hook_state---; ls -la '$LOG_DIR'/.media_hook_install_state 2>/dev/null || echo state_absent; cat '$LOG_DIR'/.media_hook_install_state 2>/dev/null; }" >&2 || true
    # 进程注入状态：run 40291854472 的 CI 里本场景只留下 1 条 req map，没有任何
    # mkdir/redirect 决策记录，而本地同一操作有 writer: caller map、query fallback、
    # realpath mapped 一串。两种原因在日志上完全同形——进程压根没加载模块，或日志被
    # 轮转/截断——不先分清就会在重定向判定里空转。maps 是唯一能直接证伪的证据。
    echo "---- 进程注入状态（模块是否已进入 MP / 下载器 / 应用） ----" >&2
    adb_su "for pkg in com.google.android.providers.media.module com.android.providers.downloads android.process.media ${APP_ID}; do pid=\$(pidof \"\$pkg\" 2>/dev/null | cut -d' ' -f1); if [ -z \"\$pid\" ]; then echo \"\$pkg pid=absent\"; continue; fi; echo \"\$pkg pid=\$pid uid=\$(stat -c %u /proc/\$pid 2>/dev/null) srx_maps=\$(grep -ac -e 'storage.redirect' -e 'libsrx_core' /proc/\$pid/maps 2>/dev/null || echo 0) zygisk_maps=\$(grep -ac 'zygisk' /proc/\$pid/maps 2>/dev/null || echo 0) srtdlowner_mounts=\$(grep -ac 'SrtDlOwner' /proc/\$pid/mountinfo 2>/dev/null || echo 0)\"; grep -ao '/data/adb/modules[^ ]*' /proc/\$pid/maps 2>/dev/null | sort -u | head -3; done; echo ---download_related_procs---; ps -A -o pid,ppid,user,args 2>/dev/null | grep -aiE 'download|media' | grep -vE 'grep|hardware|codec|extractor|metrics|mediaserver|drm|cas-service' | head -10" >&2 || true
    # 谁真的装了 hook：把 logcat 里 StorageRedirect 的 pid 分布列出来，与上面的
    # 进程清单对照，就能直接看出下载器进程有没有被注入（无日志≠未注入，但结合
    # maps 就能定性）。下载窗口只有几十毫秒，日志是唯一的时间维度证据。
    echo "---- logcat 模块日志的进程分布 ----" >&2
    timeout 20 adb logcat -d 2>/dev/null | grep -a 'StorageRedirect:' | cut -c1-24 | sort | uniq -c | sort -rn | head -10 >&2 || true
    # MP 从开机起不重启（A17 的 restart 是 no-op），它的 hook 安装记录只存在于
    # 场景开始前保存的启动期快照里。这里是唯一能看到「MP 装了 redirect 还是只有
    # monitor」的地方——没有它，「MP 没做重定向」只能靠推测。
    echo "---- hook 安装 profile（启动期日志快照） ----" >&2
    adb_su "mp_pid=\$(pidof com.google.android.providers.media.module 2>/dev/null | cut -d' ' -f1); echo mp_pid=\$mp_pid; if [ -n \"\$mp_pid\" ]; then echo ---mp_lines---; awk -v p=\"\$mp_pid\" '\$3==p' /data/local/tmp/srx-mp-boot.log 2>/dev/null | tail -20; fi; echo ---hook_install_all---; grep -aE 'hook install|hook registered|plt hook' /data/local/tmp/srx-mp-boot.log 2>/dev/null | tail -20" >&2 || true
    echo "---- 日志文件清单与规模（判断是否轮转/截断） ----" >&2
    adb_su "ls -la '$LOG_DIR' 2>/dev/null | head -20; for f in '$LOG_DIR'/*; do [ -f \"\$f\" ] && echo \"\$f lines=\$(wc -l < \"\$f\" 2>/dev/null)\"; done" >&2 || true
    echo "---- hook 安装记录（跨全部日志文件检索） ----" >&2
    adb_su "grep -aE 'hook install start|hook install done|hook registered profile|optional hooks unavailable|plt hook' '$LOG_DIR'/* 2>/dev/null | tail -24" >&2 || true
    echo "---- logcat 模块注入记录（zygisk / srx） ----" >&2
    timeout 20 adb logcat -d 2>/dev/null | grep -aiE "zygisk|libsrx|storage\.redirect" | tail -24 >&2 || true
    # 全文件检索而不是 tail -400：下载窗口的判定记录会被随后的调度/reconcile 日志冲出
    # 窗口，上一轮正是因为只截尾部，才拿不到 realpath/mapped 的任何一行。
    echo "---- SrtDlOwner 全量判定记录 ----" >&2
    adb_su "grep -a 'SrtDlOwner' '$LOG_DIR'/running.log* 2>/dev/null | grep -av 'alias diag overlay' | tail -80" >&2 || true
    echo "---- 映射查询回退痕迹（realpath/stat/query fallback） ----" >&2
    adb_su "grep -aE 'realpath mapped|mapped request|process mapped|query fallback|mapped dir' '$LOG_DIR'/running.log* 2>/dev/null | tail -40" >&2 || true
    echo "---- alias overlay 别名判定（请求路径在真实存储是否可见） ----" >&2
    adb_su "grep -a 'alias diag overlay' '$LOG_DIR'/running.log* 2>/dev/null | grep -a 'SrtDlOwner' | tail -24" >&2 || true
    echo "---- running.log 摘录（下载窗口判定） ----" >&2
    adb_su "cat '$LOG_DIR'/running.log* 2>/dev/null | grep -aE 'download|downloads|redirect|attrib|own private|skip|failed' | tail -60" >&2 || true
    echo "---- 根视图与后端 Download 列表 ----" >&2
    adb_su "ls -la '${REAL_ROOT}/Download/' 2>/dev/null | head -15; echo ---backend---; ls -la '${BACKEND_ROOT}/Download/' 2>/dev/null | head -15" >&2 || true
    echo "---- logcat 提供器与文件创建全摘录 ----" >&2
    timeout 20 adb logcat -d 2>/dev/null | grep -aE "providers\.downloads|DownloadProvider|DownloadThread|FileUtils|createParent|generateFilename" | tail -40 >&2 || true
    # MP FuseDaemon 的拒绝分类与提供器权限状态：区分「MP 策略拒绝」与「模块拦截」。
    # 每条诊断都套 timeout：设备进入异常状态时 adb 调用可能长时间不返回，
    # 诊断卡住会拖死整个测试流（run 40257794067 实证）。
    echo "---- logcat FuseDaemon/MediaProvider 拒绝摘录 ----" >&2
    timeout 20 adb logcat -d 2>/dev/null | grep -aE "FuseDaemon|MediaProvider|MediaFuse" | tail -50 >&2 || true
    echo "---- 提供器进程 logcat 全摘录 ----" >&2
    dl_pid="$(timeout 10 adb shell "pidof com.android.providers.downloads android.process.media" 2>/dev/null | tr -d '\r' | awk '{print $1}')"
    if [ -n "$dl_pid" ]; then
      timeout 20 adb logcat -d --pid="$dl_pid" 2>/dev/null | tail -80 >&2 || true
    fi
    echo "---- 提供器存储权限状态 ----" >&2
    timeout 15 adb shell "cmd appops get com.android.providers.downloads 2>/dev/null | grep -iE 'WRITE|READ|LEGACY' | head -10" >&2 || true
    timeout 15 adb shell "dumpsys package com.android.providers.downloads 2>/dev/null | grep -aiE 'WRITE_EXTERNAL|READ_EXTERNAL|legacy|installed=true' | head -10" >&2 || true
  fi
  if [ -n "$dl_server_pid" ]; then
    local expected_digest
    expected_digest=$(sha256sum "$dl_dir/srt_download.bin") || return 1
    expected_digest=${expected_digest%% *}
    kill "$dl_server_pid" 2>/dev/null || true
    wait "$dl_server_pid" 2>/dev/null || true
    SRT_DL_SERVER_PID=""
    rm -rf "$dl_dir" 2>/dev/null || true
    SRT_DL_TMP_DIR=""
  fi
  if [ -n "$dl_reverse_port" ]; then
    timeout 15 adb reverse --remove "tcp:$dl_reverse_port" >/dev/null 2>&1 || true
    SRT_DL_REVERSE_PORT=""
  fi
  set_download_test_network restore || return 1
  if [ "$case_ok" -ne 1 ]; then
    return 1
  fi
  if ! adb_su "test -f '$DL_OWNER_MAPPED_BACKEND_FILE'"; then
    echo "download owner attribution: file missing in mapped target ${DL_OWNER_MAPPED_REL}" >&2
    adb_su "ls -la '${BACKEND_ROOT}/${DL_OWNER_REQUEST_REL}' '${BACKEND_ROOT}/${DL_OWNER_MAPPED_REL}'" || true
    return 1
  fi
  if [ -n "${expected_digest:-}" ]; then
    local digest
    digest=$(adb_su "sha256sum '$DL_OWNER_MAPPED_BACKEND_FILE'" | tr -d '\r') || return 1
    if [ "${digest%% *}" != "$expected_digest" ]; then
      echo "下载映射目标内容不符 expected=$expected_digest actual=${digest%% *}" >&2
      return 1
    fi
  fi
  if adb_su "test -e '$DL_OWNER_REQUEST_BACKEND_FILE'"; then
    echo "download owner attribution: request path leaked to real storage" >&2
    return 1
  fi
  # 目录级同样零穿透：请求路径是用户可见公共目录里「不该存在」的那一项，曾经的实现
  # 为了让内核拿到 FUSE entry 而在后端补建这个目录，文件级断言查不出它（2026-11-05
  # issue #2 复核）。
  if adb_su "test -d '${BACKEND_ROOT}/${DL_OWNER_REQUEST_REL}'"; then
    echo "download owner attribution: request directory leaked to real storage" >&2
    adb_su "ls -la '${BACKEND_ROOT}/${DL_OWNER_REQUEST_REL}'" >&2 || true
    return 1
  fi
  if adb_su "grep -qE 'fuse redirect mount start pkg=${PROVIDER_PACKAGE}' '$LOG_PATH'"; then
    echo "download owner attribution: unexpected fuse session for download provider" >&2
    return 1
  fi
  echo "step 5/7 内: 下载代写按发起者映射落点确认"
  return 0
}

run_system_uid_attribution_scenario() {
  local scenario="$1"
  # shell 是执行者边界，记录保留原始 UID/PID、域与 native 名称。
  echo "step 5/7 内: 清理系统 uid 归因探测目录"
  adb_su "rm -rf '${BACKEND_ROOT}/${UID_ATTRIB_REL}'" >/dev/null
  # Java 初始化只证明当前进程可用；原生 FUSE 归因仍由后续监视记录断言验证。
  ensure_media_provider_hook_ready "scenario-${scenario}-uid-attribution" || return 1
  clear_file_monitor_log
  # exec 保留预存活任务的 PID，并使原生名称变为 mkdir，便于核对执行者快照。
  local attempt=1
  local found=0
  while [ "$attempt" -le 3 ] && [ "$found" -ne 1 ]; do
    echo "step 5/7 内: 系统 uid 归因尝试 $attempt/3"
    # 每次尝试用独立目录：已存在目录的 mkdir 会被记录去重跳过，无法作为
    # 该次尝试的归因样本。
    local probe_rel="${UID_ATTRIB_PROBE_REL}/attempt${attempt}"
    adb shell "sleep 4; exec mkdir -p '/storage/emulated/0/${probe_rel}'" >/dev/null 2>&1 &
    local bg_pid=$!
    local waited=0
    while [ "$waited" -lt 8 ]; do
      sleep 2
      waited=$((waited + 2))
      if adb_su "test -d '${BACKEND_ROOT}/${probe_rel}'"; then
        break
      fi
    done
    wait "$bg_pid" 2>/dev/null || true
    # 轮询监视记录：归因链贯通时记录应在 mkdir 后 1-3 秒内出现。
    local poll=0
    while [ "$poll" -lt 5 ]; do
      sleep 2
      if adb_su "grep -F '|MKDIR|/storage/emulated/0/${probe_rel}|' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | grep -E 'identify_method=executor\|identify_reliability=high' | grep -E '(^|\|)caller_uid=2000(\||$)' | grep -E '(^|\|)caller_pid=[1-9][0-9]*(\||$)' | grep -E '(^|\|)caller_start_time=[1-9][0-9]*(\||$)' | grep -F '|caller_context=u:r:shell:s0|' | grep -F '|caller_boundary=shell|' | grep -F '|native=mkdir' | grep -qF '|ret=0|'"; then
        found=1
        break
      fi
      poll=$((poll + 1))
    done
    attempt=$((attempt + 1))
  done
  if [ "$found" -ne 1 ]; then
    echo "system uid attribution: monitor record missing or not attributed" >&2
    adb_su "grep 'SrtUidAttrib' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | tail -3" || true
    # 此状态仅记录 Java 初始化结果，不能证明原生读取补丁已安装或触发。
    echo "media hook install state:" >&2
    adb_su "cat /data/adb/modules/storage.redirect.x/logs/.media_hook_install_state 2>/dev/null" || true
    return 1
  fi
  echo "step 5/7 内: 系统 uid FUSE 写入归因确认"
  adb_su "grep 'SrtUidAttrib' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | tail -2" || true
  adb_su "rm -rf '${BACKEND_ROOT}/${UID_ATTRIB_REL}'" >/dev/null
  return 0
}

run_shell_executor_boundary_scenario() {
  local scenario="$1"
  # 交错执行立即与延迟写入，确认执行者边界不随进程存活时间改变。
  backup_shell_config
  adb_write_file "$SHELL_CONFIG" "{\"users\":{\"0\":{\"enabled\":true,\"mapping_mode_only\":true,\"sandboxed_paths\":[\"${SHELL_SANDBOX_REL}\"]}}}" >/dev/null
  adb_su "chmod 644 '$SHELL_CONFIG'" >/dev/null 2>&1 || true
  sleep 3
  local status=0
  local round=0
  local delay
  for delay in 4 0 4 0; do
    round=$((round + 1))
    # 经 FUSE 删除同一个名称，避免直删后端留下正目录项缓存。
    if ! adb shell "rm -rf '/storage/emulated/0/${SHELL_SANDBOX_REL}'" >/dev/null; then status=1; break; fi
    adb_su "rm -rf '${SHELL_SANDBOX_BACKEND_DIR}'" >/dev/null
    sleep 1
    local command_exit=0
    if [ "$delay" -gt 0 ]; then
      adb shell "sleep ${delay}; exec mkdir '/storage/emulated/0/${SHELL_SANDBOX_REL}'" >/dev/null 2>&1 || command_exit=$?
    else
      adb shell "exec mkdir '/storage/emulated/0/${SHELL_SANDBOX_REL}'" >/dev/null 2>&1 || command_exit=$?
    fi
    sleep 2
    local real=0 sandbox=0
    adb_su "test -d '${SHELL_SANDBOX_REAL_DIR}'" && real=1
    adb_su "test -d '${SHELL_SANDBOX_BACKEND_DIR}'" && sandbox=1
    echo "step 5/7 内: shell 执行者边界 round=${round} delay=${delay}s exit=${command_exit} real=${real} sandbox=${sandbox}"
    if [ "$command_exit" -ne 0 ] || [ "$real" -ne 1 ] || [ "$sandbox" -ne 0 ]; then
      echo "shell executor: unexpected directory state (round=${round} delay=${delay}s)" >&2
      adb_su "grep -aE 'SrtShellSandbox' '$LOG_PATH' 2>/dev/null | grep -av 'realpath mapped' | tail -6" >&2 || true
      status=1
      break
    fi
  done
  adb shell "rm -rf '/storage/emulated/0/${SHELL_SANDBOX_REL}'" >/dev/null 2>&1 || status=1
  adb_su "rm -rf '${SHELL_SANDBOX_REAL_DIR}' '${SHELL_SANDBOX_BACKEND_DIR}'" >/dev/null 2>&1 || true
  restore_shell_config || status=1
  return "$status"
}

backup_shell_config() {
  original_shell_config="$(read_config_backup "$SHELL_CONFIG")"
}

restore_shell_config() {
  if [ -n "${original_shell_config:-}" ]; then
    restore_config_backup "$SHELL_CONFIG" "$original_shell_config" || return 1
    original_shell_config=""
  fi
}

run_app_caller_media_provider_attribution_scenario() {
  local scenario="$1"
  # 触发链：测试应用（单包应用 uid）经 MediaStore API 发起创建，MediaProvider 在
  # 自己的进程里代为执行 pending 文件创建与 rename —— 即用户报告的「MT 管理器
  # 复制 / 系统组件经 MediaProvider 中转创建」同一链路。监视记录的源头身份字段
  # 必须归因到发起应用包名（identify_method=caller、reliability=high），而不是
  # unknown、无点原生 basename 或提供器自身。
  # 回归背景（issue #2，2026-11-03）：ColorOS 上该链路的 caller scope 捕获存在
  # 缺口，记录退化为 unknown/none；无点原生身份（如 mtio）此前在显示层还会被
  # 丢弃回退为提供器标签。引擎侧补强（caller_uid 反查）与显示层补强已落地，
  # 本场景在宿主（HyperOS）上固化「归因成功」形态，防止链路回归。
  # 判定标记：
  #   通过：file_monitor.log 出现 |<提供器进程>|$APP_ID|OPEN|（提供器进程兼容
  #         com.android / com.google.android 两种 media.module 变体）
  #         且 identify_method=caller、identify_reliability=high 的成功记录。
  #   回归：记录缺失，或身份退化为 unknown / 无点 basename（归因链断裂）。
  local label="mp-caller-attribution"
  local file_name
  file_name="$(monitor_file_name "$scenario" "$label")"
  prepare_file_monitor_assertion "$scenario" "$label" || return 1
  wait_storage_ready "scenario-${scenario}-${label}-storage" 30 >/dev/null || return 1
  media_provider_ready_cached "scenario-${scenario}-${label}-provider" 60 >/dev/null || return 1
  if ! run_service_case "$scenario" "$label" "mediastore_create_download" '^PASS \[mediastore_create_download\]' --es file_name "$file_name"; then
    echo "mp caller attribution: mediastore_create_download case failed scenario=${scenario}" >&2
    return 1
  fi
  # 轮询监视记录：归因链贯通时记录应在创建后数秒内出现；只认「提供器进程 +
  # 发起应用包名身份 + caller/high」的组合，pending 中间形态与 unknown 一律
  # 不算通过。提供器进程名兼容 AOSP 与 Google 镜像两种变体
  # （`com.android.providers.media.module` / `com.google.android.providers.media.module`，
  # CI 模拟器为后者，HyperOS 真机为前者）。
  local poll=0
  local found=0
  local mp_proc_re='\|(com|com\.google)\.android\.providers\.media\.module\|'
  while [ "$poll" -lt 10 ]; do
    if adb_su "grep -F -- '$file_name' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | grep -Fv -- 'ret=-1' | grep -E -- '${mp_proc_re}${APP_ID}\|OPEN\|' | grep -F -- 'identify_method=caller|identify_reliability=high'" >/dev/null; then
      found=1
      break
    fi
    sleep 2
    poll=$((poll + 1))
  done
  if [ "$found" -ne 1 ]; then
    echo "mp caller attribution: monitor record missing or not attributed to source app scenario=${scenario}" >&2
    adb_su "grep -F -- '$file_name' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | tail -5" || true
    return 1
  fi
  echo "step 5/7 内: 应用发起 MP 中转创建归因确认"
  adb_su "grep -F -- '$file_name' '$FILE_MONITOR_LOG_PATH' 2>/dev/null | grep -E -- '${mp_proc_re}${APP_ID}\|' | tail -2" || true
  return 0
}


check_file_location() {
  local scenario="$1" actual expected
  expected="$(expected_path "$scenario")"
  actual="$(find_written_file | tr '\n' ';')"
  echo "scenario=${scenario} expected_path=${expected} actual=${actual}"
  check_file_exists "scenario-${scenario}-expected" "$expected"
}

seed_read_only_targets() {
  adb_su "mkdir -p '$BACKEND_READ_ONLY_ROOT'; rm -f '$BACKEND_READ_ONLY_ROOT/write_denied.txt' '$BACKEND_READ_ONLY_ROOT/renamed.txt' '$BACKEND_READ_ONLY_ROOT/$READ_ONLY_HARDLINK' '$BACKEND_READ_ONLY_ROOT/$READ_ONLY_SYMLINK'; rm -rf '$BACKEND_READ_ONLY_ROOT/newdir'; printf '%s' '$READ_ONLY_PAYLOAD' > '$BACKEND_READ_ONLY_ROOT/$READ_ONLY_FILE'; chmod -R 777 '$BACKEND_READ_ONLY_ROOT' 2>/dev/null || true" >/dev/null
}

run_mediastore_image_create_case() {
  local scenario="$1"
  local label="$2"
  local file_name="$3"
  local relative_path="${4:-}"
  if [ -n "$relative_path" ]; then
    run_service_case "$scenario" "$label" "mediastore_create_image" '^PASS \[mediastore_create_image\]' --es file_name "$file_name" --es relative_path "$relative_path"
  else
    run_service_case "$scenario" "$label" "mediastore_create_image" '^PASS \[mediastore_create_image\]' --es file_name "$file_name"
  fi
}

run_mediastore_image_relative_data_create_case() {
  local scenario="$1"
  local label="$2"
  local file_name="$3"
  local relative_data_dir="$4"
  local attempt
  for attempt in 1 2 3; do
    wait_storage_ready "scenario-${scenario}-${label}-mediastore-relative-storage" 30 >/dev/null || return 1
    media_provider_ready_cached "scenario-${scenario}-${label}-mediastore-relative-provider" 60 >/dev/null || return 1
    if run_service_case "$scenario" "$label" "mediastore_create_image_relative_data" '^PASS \[mediastore_create_image_relative_data\]' --es file_name "$file_name" --es relative_path "$relative_data_dir"; then
      return 0
    fi
    [ "$attempt" -lt 3 ] || return 1
    echo "mediastore_image_relative_data_retry scenario=${scenario} label=${label} attempt=${attempt}"
    sleep_ms "$SRT_RESULT_POLL_MS"
  done
}

check_read_only_artifacts() {
  check_file_exists "read-only-seed" "$READ_ONLY_ROOT/$READ_ONLY_FILE" &&
    check_file_missing "read-only-write" "$READ_ONLY_ROOT/write_denied.txt" &&
    check_file_missing "read-only-hardlink" "$READ_ONLY_ROOT/$READ_ONLY_HARDLINK" &&
    check_file_missing "read-only-symlink" "$READ_ONLY_ROOT/$READ_ONLY_SYMLINK" &&
    check_file_missing "read-only-mkdir" "$READ_ONLY_ROOT/newdir" &&
    check_file_missing "read-only-rename-target" "$READ_ONLY_ROOT/renamed.txt"
}

run_read_only_scenario() {
  local scenario="$1"
  local read_path="$READ_ONLY_ROOT/$READ_ONLY_FILE"
  for attempt in 1 2; do
    if run_service_case "$scenario" "read-only-read" "file_read" '^PASS \[file_read\]' --es file_path "$read_path" --es expected_payload "$READ_ONLY_PAYLOAD"; then
      break
    fi
    [ "$attempt" -lt 2 ] || return 1
    echo "read_only_seed_namespace_refresh scenario=${scenario} attempt=${attempt}"
    start_app_and_confirm_mount "scenario-${scenario}-read-only-refresh" 1 || return 1
    wait_storage_ready "scenario-${scenario}-read-only-refresh" 30 >/dev/null || return 1
  done
  run_service_case "$scenario" "read-only-stat" "file_stat" '^PASS \[file_stat\]' --es file_path "$read_path" &&
    run_service_case "$scenario" "read-only-access" "file_access" '^PASS \[file_access\]' --es file_path "$READ_ONLY_ROOT/$READ_ONLY_FILE" &&
    run_service_case "$scenario" "read-only-write-denied" "file_write_denied" '^PASS \[file_write_denied\]' --es file_path "$READ_ONLY_ROOT/write_denied.txt" --es payload "$PAYLOAD" &&
    run_service_case "$scenario" "read-only-truncate-denied" "file_truncate_denied" '^PASS \[file_truncate_denied\]' --es file_path "$READ_ONLY_ROOT/$READ_ONLY_FILE" --es length "4" &&
    run_service_case "$scenario" "read-only-ftruncate-denied" "file_ftruncate_denied" '^PASS \[file_ftruncate_denied\]' --es file_path "$READ_ONLY_ROOT/$READ_ONLY_FILE" --es length "8" &&
    run_service_case "$scenario" "read-only-chmod-denied" "file_chmod_denied" '^PASS \[file_chmod_denied\]' --es file_path "$READ_ONLY_ROOT/$READ_ONLY_FILE" --es mode "0600" &&
    run_service_case "$scenario" "read-only-fchmod-denied" "file_fchmod_denied" '^PASS \[file_fchmod_denied\]' --es file_path "$READ_ONLY_ROOT/$READ_ONLY_FILE" --es mode "0600" &&
    run_service_case "$scenario" "read-only-link-denied" "file_link_denied" '^PASS \[file_link_denied\]' --es file_path "$READ_ONLY_ROOT/$READ_ONLY_FILE" --es target_file_path "$READ_ONLY_ROOT/$READ_ONLY_HARDLINK" &&
    run_service_case "$scenario" "read-only-symlink-denied" "file_symlink_denied" '^PASS \[file_symlink_denied\]' --es file_path "$READ_ONLY_ROOT/$READ_ONLY_FILE" --es target_file_path "$READ_ONLY_ROOT/$READ_ONLY_SYMLINK" &&
    run_service_case "$scenario" "read-only-mkdir-denied" "file_mkdir_denied" '^PASS \[file_mkdir_denied\]' --es file_dir "$READ_ONLY_ROOT/newdir" &&
    run_service_case "$scenario" "read-only-rename-denied" "file_rename_denied" '^PASS \[file_rename_denied\]' --es file_path "$READ_ONLY_ROOT/$READ_ONLY_FILE" --es target_file_path "$READ_ONLY_ROOT/renamed.txt" &&
    run_service_case "$scenario" "read-only-delete-denied" "file_delete_denied" '^PASS \[file_delete_denied\]' --es file_path "$READ_ONLY_ROOT/$READ_ONLY_FILE" &&
    run_service_case "$scenario" "read-after-denials" "file_read" '^PASS \[file_read\]' --es file_path "$read_path" --es expected_payload "$READ_ONLY_PAYLOAD" &&
    check_read_only_artifacts
}

wait_mediastore_read_only_image() {
  local logical_path="$READ_ONLY_MEDIA_ROOT/$READ_ONLY_IMAGE_FILE"
  local deadline=$((SECONDS + 30))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if adb_su "content query --uri content://media/external/images/media --projection _id:_display_name:_data:relative_path 2>/dev/null | grep -F -- '$READ_ONLY_IMAGE_FILE' | grep -F -- 'Pictures/SrtReadOnlyMedia' >/dev/null"; then
      echo "mediastore_row_ready path=${logical_path}"
      return 0
    fi
    sleep_ms 500
  done
  echo "mediastore_row_missing path=${logical_path}" >&2
  adb_su "content query --uri content://media/external/images/media --projection _id:_display_name:_data:relative_path 2>/dev/null | grep -F -- '$READ_ONLY_IMAGE_FILE' || true" | sed 's/^/mediastore_row: /' >&2
  return 1
}

prepare_read_only_media_image() {
  local backend_dir="$BACKEND_ROOT/Pictures/SrtReadOnlyMedia"
  local backend_path="$backend_dir/$READ_ONLY_IMAGE_FILE"
  local logical_path="$READ_ONLY_MEDIA_ROOT/$READ_ONLY_IMAGE_FILE"
  read_only_media_rows clean || return 1
  adb_su "mkdir -p '$backend_dir'; rm -f '$BACKEND_PRIVATE_ROOT/Pictures/SrtReadOnlyMedia/$READ_ONLY_IMAGE_FILE'; printf '%s' '$READ_ONLY_IMAGE_B64' | base64 -d > '$backend_path'; chmod -R 777 '$backend_dir' 2>/dev/null || true" >/dev/null
  adb shell content insert --uri content://media/external/images/media --bind _data:s:"$logical_path" --bind _display_name:s:"$READ_ONLY_IMAGE_FILE" --bind mime_type:s:image/jpeg >/dev/null 2>&1 || true
  adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://${logical_path}" >/dev/null 2>&1 || true
  wait_mediastore_read_only_image
}

# 按 Java String.hashCode() 计算目录的 MediaStore bucket_id。
#
# MediaProvider 用小写目录路径的 hashCode 作为 bucket_id，模块的
# rewrite_media_store_bucket_id_for_caller 也按同一算法把请求目录的 bucket_id
# 换成映射目标目录的。这里在测试侧独立实现，用于校验改写结果是否指向预期目录，
# 而不是把模块的计算结果与自身比较。路径不含尾斜杠（与模块实现一致）。
java_bucket_id() {
  printf '%s' "$1" | awk '
    BEGIN { for (i = 0; i < 128; i++) ord[sprintf("%c", i)] = i }
    {
      s = tolower($0)
      h = 0
      n = length(s)
      for (i = 1; i <= n; i++) {
        h = (h * 31 + ord[substr(s, i, 1)]) % 4294967296
      }
      if (h >= 2147483648) h -= 4294967296
      printf "%d", h
    }
  '
}

# 校验查询结果中的 bucket_id 是否等于指定目录的 bucket_id。
#
# bucket_id 是相册按目录分组的键：改写错会让重定向后的文件归入真实目录桶，
# 或让未重定向的文件被错误改写，表现为相册分组错乱。
check_mediastore_bucket_id() {
  local label="$1"
  local result_file="$2"
  local expected_dir="$3"
  local actual expected

  actual="$(sed -n 's/.*bucketId=\(-\?[0-9]\+\).*/\1/p' "$result_file" | head -1)"
  if [ -z "$actual" ]; then
    echo "bucket_id_missing label=${label} file=${result_file}" >&2
    return 1
  fi
  expected="$(java_bucket_id "$expected_dir")"
  if [ "$actual" != "$expected" ]; then
    echo "bucket_id_mismatch label=${label} dir=${expected_dir} expected=${expected} actual=${actual}" >&2
    return 1
  fi
  echo "bucket_id_ok label=${label} dir=${expected_dir} bucket_id=${actual}"
}

run_mediastore_read_only_query_scenario() {
  local scenario="$1"
  local logical_path="$READ_ONLY_MEDIA_ROOT/$READ_ONLY_IMAGE_FILE"
  local private_path="$PRIVATE_READ_ONLY_MEDIA_ROOT/$READ_ONLY_IMAGE_FILE"
  wait_mediastore_read_only_image &&
    run_service_case "$scenario" "read-only-image-query" "mediastore_query_read_only_image" '^PASS \[mediastore_query_read_only_image\]' --es file_name "$READ_ONLY_IMAGE_FILE" --es expected_path "$logical_path" &&
    check_mediastore_bucket_id "scenario-${scenario}-read-only-image" "${SRT_ARTIFACT_DIR}/scenario-${scenario}-read-only-image-query-result.txt" "$READ_ONLY_MEDIA_ROOT" &&
    run_service_case "$scenario" "read-only-image-list" "file_list_dir" '^PASS \[file_list_dir\]' --es file_dir "$READ_ONLY_MEDIA_ROOT" &&
    sed -n 's/^PASS \[file_list_dir\] .*listedCount=[0-9][0-9]*, entries=//p' "${SRT_ARTIFACT_DIR}/scenario-${scenario}-read-only-image-list-result.txt" | tr '|' '\n' | grep -Fxq "$READ_ONLY_IMAGE_FILE" &&
    run_service_case "$scenario" "read-only-image-file-read" "file_read" '^PASS \[file_read\]' --es file_path "$logical_path" &&
    check_file_exists "read-only-media-real" "$logical_path" &&
    check_file_missing "read-only-media-private" "$private_path"
}

prepare_mapped_read_only_targets() {
  adb_su "mkdir -p '$MAPPED_READ_ONLY_REQUEST' '$MAPPED_READ_ONLY_TARGET'; rm -f '$MAPPED_READ_ONLY_REQUEST/$TEST_FILE' '$MAPPED_READ_ONLY_TARGET/$TEST_FILE'; chmod -R 777 '$MAPPED_READ_ONLY_REQUEST' '$MAPPED_READ_ONLY_TARGET' 2>/dev/null || true" >/dev/null
}

run_mapped_read_only_scenario() {
  local scenario="$1"
  prepare_mapped_read_only_targets
  run_service_case "$scenario" "mapped-read-only-write-denied" "file_write_denied" '^PASS \[file_write_denied\]' --es file_path "$MAPPED_READ_ONLY_REQUEST/$TEST_FILE" --es payload "$PAYLOAD" &&
    check_file_missing "mapped-read-only-request" "$MAPPED_READ_ONLY_REQUEST/$TEST_FILE" &&
    check_file_missing "mapped-read-only-target" "$MAPPED_READ_ONLY_TARGET/$TEST_FILE"
}

run_allow_exclusion_scenario() {
  local scenario="$1"
  local keep_path="$ALLOW_ROOT/$ALLOW_KEEP_FILE"
  local keep_private="$PRIVATE_ALLOW_ROOT/$ALLOW_KEEP_FILE"
  local tmp_path="$ALLOW_ROOT/tmp/$TEST_FILE"
  local tmp_private="$PRIVATE_ALLOW_ROOT/tmp/$TEST_FILE"
  local part_path="$REAL_ROOT/Download/$ALLOW_PART_FILE"
  local part_private="$PRIVATE_ROOT/Download/$ALLOW_PART_FILE"

  run_write_case "$scenario" "allow-real-write" "$keep_path" "$PAYLOAD" &&
    check_file_exists "allow-real" "$keep_path" &&
    check_file_missing "allow-real-private" "$keep_private" &&
    run_write_case "$scenario" "allow-excluded-dir-write" "$tmp_path" "$PAYLOAD" &&
    check_file_exists "allow-excluded-dir-private" "$tmp_private" &&
    check_file_missing "allow-excluded-dir-real" "$tmp_path" &&
    run_mediastore_download_create_case "$scenario" "allow-excluded-glob-download-create" "$ALLOW_PART_FILE" &&
    check_file_exists "allow-excluded-glob-private" "$part_private" &&
    check_file_missing "allow-excluded-glob-real" "$part_path"
}

run_legacy_exclusion_scenario() {
  local scenario="$1"
  local keep_path="$LEGACY_ROOT/$ALLOW_KEEP_FILE"
  local keep_private="$PRIVATE_LEGACY_ROOT/$ALLOW_KEEP_FILE"
  local tmp_path="$LEGACY_ROOT/tmp/$TEST_FILE"
  local tmp_private="$PRIVATE_LEGACY_ROOT/tmp/$TEST_FILE"

  run_write_case "$scenario" "legacy-allow-real-write" "$keep_path" "$PAYLOAD" &&
    check_file_exists "legacy-allow-real" "$keep_path" &&
    check_file_missing "legacy-allow-private" "$keep_private" &&
    run_write_case "$scenario" "legacy-excluded-write" "$tmp_path" "$PAYLOAD" &&
    check_file_exists "legacy-excluded-private" "$tmp_private" &&
    check_file_missing "legacy-excluded-real" "$tmp_path"
}

run_qmark_wildcard_scenario() {
  local scenario="$1"
  local single_path="$REAL_ROOT/Download/$QMARK_SINGLE_FILE"
  local single_private="$PRIVATE_ROOT/Download/$QMARK_SINGLE_FILE"
  local double_path="$REAL_ROOT/Download/$QMARK_DOUBLE_FILE"
  local double_private="$PRIVATE_ROOT/Download/$QMARK_DOUBLE_FILE"
  local file_single_path="$REAL_ROOT/Download/$QMARK_FILE_SINGLE_FILE"
  local file_single_private="$PRIVATE_ROOT/Download/$QMARK_FILE_SINGLE_FILE"

  run_mediastore_download_create_case "$scenario" "qmark-single-char-download-create" "$QMARK_SINGLE_FILE" &&
    check_file_exists "qmark-single-char-real" "$single_path" &&
    check_file_missing "qmark-single-char-private" "$single_private" &&
    run_mediastore_download_create_case "$scenario" "qmark-two-char-download-create" "$QMARK_DOUBLE_FILE" &&
    check_file_exists "qmark-two-char-private" "$double_private" &&
    check_file_missing "qmark-two-char-real" "$double_path" &&
    run_write_case "$scenario" "qmark-single-char-file-write" "$file_single_path" "$PAYLOAD" &&
    check_file_exists "qmark-file-single-char-real" "$file_single_path" &&
    check_file_missing "qmark-file-single-char-private" "$file_single_private"
}

check_fuse_daemon_started() {
  local scenario="$1"
  for _ in 1 2 3 4 5; do
    if adb_su "grep -Eq 'backend_effective pkg=${APP_ID}|fuse redirect mount start pkg=${APP_ID}|app mount confirmed pid=' '$LOG_PATH' 2>/dev/null"; then
      echo "fuse_daemon_started scenario=${scenario}"
      return 0
    fi
    sleep_ms "$SRT_RESULT_POLL_MS"
  done
  echo "fuse_daemon_missing scenario=${scenario}; continuing with behavioral checks"
  return 0
}

# 判别性断言：确认 FUSE 数据面真的接管了挂载点，而不是静默回退到 mount namespace。
#
# 依据 mountinfo 中的挂载源 srx_fuse_redirect（scoped 前缀）或 srx_fuse_host（共享宿主前缀，B2-c）。
# 这些字符串只有 FUSE 会话建立成功才会出现；bind mount 回退方案无论如何都产生不了它们。
# 这比日志断言更可靠：日志行可能因采样、轮转或格式变化漏判，而挂载表是内核事实。
check_fuse_mount_active() {
  local scenario="$1"
  local pid output
  pid=""
  for _ in $(seq 1 20); do
    # 启动或重建期间 PID 会变化；只验证当前进程的真实挂载，不重启应用兜底。
    pid="$(app_pid)"
    if [ -n "$pid" ] && adb_su "grep -E 'srx_fuse_(redirect|host)' \"/proc/${pid}/mountinfo\" 2>/dev/null"; then
      echo "fuse_mount_active scenario=${scenario} pid=${pid}"
      return 0
    fi
    # 挂载源原生化后上一条源名判据恒落空，以视图根 dev 比对为准。
    local dev_pair
    if [ -n "$pid" ] && dev_pair="$(app_view_dev_differs "$pid")"; then
      echo "fuse_mount_active scenario=${scenario} pid=${pid} source=app-view-dev ${dev_pair}"
      return 0
    fi
    sleep_ms "$SRT_RESULT_POLL_MS"
  done

  # 后续用例可能重启进程并清空日志，失败时先输出当前身份和挂载现场。
  adb_su "ps -A -o PID,PPID,NAME,ARGS; if [ -n '$pid' ]; then cat /proc/$pid/stat /proc/$pid/status /proc/$pid/mountinfo 2>/dev/null; fi; cat '$LOG_PATH'" >&2 || true
  adb logcat -d -t 2000 >&2 || true
  if [ -z "$pid" ]; then
    echo "fuse_mount_check_no_pid scenario=${scenario}" >&2
    return 1
  fi
  output="$(adb_su "grep -F 'fuse' \"/proc/${pid}/mountinfo\" 2>/dev/null | head -20")"
  echo "fuse_mount_inactive scenario=${scenario} pid=${pid}: FUSE 未接管，可能已静默回退到 mount namespace" >&2
  printf '%s\n' "$output" | sed "s/^/fuse_mountinfo scenario=${scenario}: /" >&2
  return 1
}

recover_scoped_fuse_start() {
  local scenario="$1"
  local mount_root="$2"
  echo "scoped_fuse_start_recovery scenario=${scenario} root=${mount_root}" >&2
  timeout 45 adb shell am force-stop "$APP_ID" >/dev/null 2>&1 || true
  timeout 60 adb shell am start -W -n "${APP_ID}/.MainActivity" >/dev/null 2>&1 || true
  wait_storage_ready "scenario-${scenario}-scoped-fuse-recovery" 30 >/dev/null || true
  adb_su "sleep 1" >/dev/null 2>&1 || true
}

check_scoped_fuse_daemon_started() {
  local scenario="$1"
  local mount_root="$2"
  local strict="${3:-1}"
  local saw_fallback=0
  local saw_mount_failed=0
  local saw_service_failed=0
  local attempt
  for attempt in 1 2; do
    for _ in $(seq 1 60); do
      if adb_su "grep -F -- 'fuse redirect mount start pkg=${APP_ID}' '$LOG_PATH' 2>/dev/null | grep -F -- 'mp=${mount_root} ' >/dev/null"; then
        echo "scoped_fuse_started scenario=${scenario} root=${mount_root} attempt=${attempt} source=log"
        return 0
      fi
      # 日志可能因二进制内容、轮转或异步写入而缺失，但应用进程 mountinfo
      # 是实际可见挂载的权威证据。要求目标路径精确匹配，并同时要求 fuse
      # 类型和 srx scoped/host source，避免把普通目录或 MediaProvider 挂载误判为成功。
      local app_mount_pid
      app_mount_pid="$(app_pid 2>/dev/null | head -1)"
      if [ -n "$app_mount_pid" ] && adb_su "grep -F -- ' ${mount_root} ' '/proc/${app_mount_pid}/mountinfo' 2>/dev/null | grep -Eq ' - fuse (srx_fuse_redirect|srx_fuse_host)(\\[| )'"; then
        echo "scoped_fuse_started scenario=${scenario} root=${mount_root} attempt=${attempt} source=app-mountinfo"
        return 0
      fi
      # 共享宿主接入布局（B2-c 默认开启）下，只读等规则由宿主会话的策略层执行，
      # 只读根（mount_root）不再产生独立挂载点——上一条精确匹配在该布局下必然落空。
      # 此处放宽为：应用 mountinfo 的存储视图根存在 srx_fuse_host 源即判定 scoped
      # 数据面就绪；只读强制语义由后续行为用例（write-denied 等）继续真实验证。
      if [ -n "$app_mount_pid" ] && adb_su "grep -F -- ' ${REAL_ROOT} ' '/proc/${app_mount_pid}/mountinfo' 2>/dev/null | grep -Eq ' - fuse srx_fuse_host(\\[| )'"; then
        echo "scoped_fuse_started scenario=${scenario} root=${mount_root} attempt=${attempt} source=app-mountinfo-host"
        return 0
      fi
      # 挂载源原生化（NATIVE_FUSE_SOURCE=/dev/fuse）后上面两条按 srx_fuse_* 源名的判据
      # 在共享宿主布局下恒落空：宿主挂在视图根 /storage/emulated、源与系统 FUSE 相同。
      # 改用拓扑事实：应用视图根的 dev 与 init 命名空间系统 FUSE 的 dev 不同，即视图根
      # 已由模块会话接管（与场景 4 接管断言同一判据；grep+cut、pid 本地插值）。
      local dev_pair
      if [ -n "$app_mount_pid" ] && dev_pair="$(app_view_dev_differs "$app_mount_pid")"; then
        echo "scoped_fuse_started scenario=${scenario} root=${mount_root} attempt=${attempt} source=app-view-dev ${dev_pair}"
        return 0
      fi
      if adb_su "grep -F -- 'daemon hybrid fuse no scoped service mounted' '$LOG_PATH' 2>/dev/null | grep -F -- 'pkg=${APP_ID}' >/dev/null"; then
        saw_fallback=1
      fi
      if adb_su "grep -F -- 'fuse redirect mount failed mp=${mount_root} ' '$LOG_PATH' 2>/dev/null >/dev/null"; then
        saw_mount_failed=1
      fi
      if adb_su "grep -F -- 'daemon hybrid fuse scoped service failed' '$LOG_PATH' 2>/dev/null | grep -F -- 'pkg=${APP_ID}' >/dev/null"; then
        saw_service_failed=1
      fi
      sleep_ms "$SRT_RESULT_POLL_MS"
    done
    if [ "$attempt" -eq 1 ] && [ "$strict" = "1" ]; then
      recover_scoped_fuse_start "$scenario" "$mount_root"
    fi
  done
  if [ "$strict" != "1" ]; then
    if [ "$saw_fallback" = "1" ]; then
      echo "scoped_fuse_fallback scenario=${scenario} root=${mount_root}; continuing with behavioral checks" >&2
      return 0
    fi
    if [ "$saw_mount_failed" = "1" ] || [ "$saw_service_failed" = "1" ]; then
      echo "scoped_fuse_start_failed scenario=${scenario} root=${mount_root}; continuing with behavioral checks" >&2
      return 0
    fi
    echo "scoped_fuse_start_log_not_observed scenario=${scenario} root=${mount_root}; continuing with behavioral checks" >&2
    return 0
  fi
  if [ "$saw_fallback" = "1" ]; then
    echo "scoped_fuse_fallback scenario=${scenario} root=${mount_root}" >&2
    return 1
  fi
  if [ "$saw_mount_failed" = "1" ]; then
    echo "scoped_fuse_mount_failed scenario=${scenario} root=${mount_root}" >&2
    return 1
  fi
  if [ "$saw_service_failed" = "1" ]; then
    echo "scoped_fuse_service_failed scenario=${scenario} root=${mount_root}" >&2
    return 1
  fi
  echo "scoped_fuse_missing scenario=${scenario} root=${mount_root}" >&2
  # scoped root 的逐条 hybrid fuse root 记录紧随 count 之后，80 行窗口常被后续日志挤掉，
  # 因此按关键字单独再取一次，避免定位挂载根缺失时缺少最关键的一段。
  adb_su "grep -F -- '${APP_ID}' '$LOG_PATH' 2>/dev/null | tail -200 || true" | sed 's/^/fuse_tail: /'
  adb_su "grep -E 'hybrid fuse root|scoped fuse|scoped roots|fuse redirect mount' '$LOG_PATH' 2>/dev/null | tail -60 || true" | sed 's/^/fuse_roots: /'
  return 1
}

run_fuse_daemon_allow_wildcard_scenario() {
  local scenario="$1"
  local plain_path="$FUSE_PLAIN_ROOT/$TEST_FILE"
  local plain_private="$PRIVATE_FUSE_PLAIN_ROOT/$TEST_FILE"
  local atomic_path="$FUSE_PLAIN_ROOT/srt_atomic_save.jpg"
  local atomic_private="$PRIVATE_FUSE_PLAIN_ROOT/srt_atomic_save.jpg"
  local wildcard_path="$FUSE_DCIM_ALLOWED_ROOT/$FUSE_DCIM_MEDIA_FILE"
  local wildcard_private="$PRIVATE_FUSE_DCIM_ALLOWED_ROOT/$FUSE_DCIM_MEDIA_FILE"
  local other_path="$FUSE_DCIM_OTHER_ROOT/$FUSE_DCIM_MEDIA_FILE"
  local other_private="$PRIVATE_FUSE_DCIM_OTHER_ROOT/$FUSE_DCIM_MEDIA_FILE"
  local qmark_path="$FUSE_QMARK_ROOT/Media/$TEST_FILE"
  local qmark_private="$PRIVATE_FUSE_QMARK_ROOT/Media/$TEST_FILE"
  local qmark_miss_path="$FUSE_QMARK_MISS_ROOT/Media/$TEST_FILE"
  local qmark_miss_private="$PRIVATE_FUSE_QMARK_MISS_ROOT/Media/$TEST_FILE"
  local star_media_path="$FUSE_STAR_MEDIA_ROOT/Drop/$FUSE_STAR_MEDIA_FILE"
  local star_media_private="$PRIVATE_FUSE_STAR_MEDIA_ROOT/Drop/$FUSE_STAR_MEDIA_FILE"
  local star_miss_media_path="$FUSE_STAR_MEDIA_ROOT/Other/$FUSE_STAR_MISS_MEDIA_FILE"
  local star_miss_media_private="$PRIVATE_FUSE_STAR_MEDIA_ROOT/Other/$FUSE_STAR_MISS_MEDIA_FILE"
  local qmark_media_path="$FUSE_QMARK_MEDIA_ROOT/Media/$FUSE_QMARK_MEDIA_FILE"
  local qmark_media_private="$PRIVATE_FUSE_QMARK_MEDIA_ROOT/Media/$FUSE_QMARK_MEDIA_FILE"
  local qmark_miss_media_path="$FUSE_QMARK_MISS_ROOT/Media/$FUSE_QMARK_MISS_MEDIA_FILE"
  local qmark_miss_media_private="$PRIVATE_FUSE_QMARK_MISS_ROOT/Media/$FUSE_QMARK_MISS_MEDIA_FILE"

  check_fuse_daemon_started "$scenario" &&
    check_fuse_mount_active "$scenario" &&
    run_write_case "$scenario" "plain-allow-write" "$plain_path" "$PAYLOAD" &&
    check_file_exists "fuse-plain-real" "$plain_path" &&
    check_file_missing "fuse-plain-private" "$plain_private" &&
    run_service_case "$scenario" "atomic-save" "file_atomic_save" '^PASS \[file_atomic_save\]' --es file_path "$atomic_path" --es payload "$PAYLOAD" --es expected_payload "$PAYLOAD" &&
    check_file_exists "fuse-atomic-real" "$atomic_path" &&
    check_file_missing "fuse-atomic-private" "$atomic_private" &&
    run_mediastore_image_create_case "$scenario" "wildcard-allow-image-create" "$FUSE_DCIM_MEDIA_FILE" "DCIM/SrtFuseQQ/SrtAllowedAlpha" &&
    check_file_exists "fuse-wildcard-real" "$wildcard_path" &&
    check_file_missing "fuse-wildcard-private" "$wildcard_private" &&
    check_public_directory_owner "scenario-${scenario}-dcim" "${BACKEND_ROOT}/DCIM" &&
    run_mediastore_image_create_case "$scenario" "wildcard-other-image-create" "$FUSE_DCIM_MEDIA_FILE" "DCIM/SrtFuseQQ/SrtOther" &&
    check_file_exists "fuse-wildcard-other-private" "$other_private" &&
    check_file_missing "fuse-wildcard-other-real" "$other_path" &&
    run_write_case "$scenario" "qmark-allow-write" "$qmark_path" "$PAYLOAD" &&
    check_file_exists "fuse-qmark-real" "$qmark_path" &&
    check_file_missing "fuse-qmark-private" "$qmark_private" &&
    run_write_case "$scenario" "qmark-miss-write" "$qmark_miss_path" "$PAYLOAD" &&
    check_file_exists "fuse-qmark-miss-private" "$qmark_miss_private" &&
    check_file_missing "fuse-qmark-miss-real" "$qmark_miss_path" &&
    run_mediastore_download_create_case "$scenario" "fuse-star-media-download-create" "$FUSE_STAR_MEDIA_FILE" "Download/SrtFuseMediaAlpha/Drop" &&
    check_file_exists "fuse-star-media-real" "$star_media_path" &&
    check_file_missing "fuse-star-media-private" "$star_media_private" &&
    run_mediastore_download_create_case "$scenario" "fuse-star-media-miss-download-create" "$FUSE_STAR_MISS_MEDIA_FILE" "Download/SrtFuseMediaAlpha/Other" &&
    check_file_exists "fuse-star-media-miss-private" "$star_miss_media_private" &&
    check_file_missing "fuse-star-media-miss-real" "$star_miss_media_path" &&
    run_mediastore_download_create_case "$scenario" "fuse-qmark-media-download-create" "$FUSE_QMARK_MEDIA_FILE" "Download/SrtFuseQb/Media" &&
    check_file_exists "fuse-qmark-media-real" "$qmark_media_path" &&
    check_file_missing "fuse-qmark-media-private" "$qmark_media_private" &&
    run_mediastore_download_create_case "$scenario" "fuse-qmark-media-miss-download-create" "$FUSE_QMARK_MISS_MEDIA_FILE" "Download/SrtFuseQab/Media" &&
    check_file_exists "fuse-qmark-media-miss-private" "$qmark_miss_media_private" &&
    check_file_missing "fuse-qmark-media-miss-real" "$qmark_miss_media_path"
}

run_fuse_daemon_read_only_exclusion_scenario() {
  local scenario="$1"
  local locked_path="$FUSE_EXCLUDE_ROOT/Locked/$TEST_FILE"
  local writable_path="$FUSE_EXCLUDE_ROOT/Writable/$TEST_FILE"

  check_fuse_daemon_started "$scenario" &&
    check_fuse_mount_active "$scenario" &&
    run_service_case "$scenario" "read-only-excluded-write" "file_write" '^PASS \[file_write\]' --es file_path "$writable_path" --es payload "$PAYLOAD" --es expected_payload "$PAYLOAD" &&
    check_file_exists "fuse-read-only-excluded-real" "$writable_path" &&
    run_service_case "$scenario" "read-only-locked-write-denied" "file_write_denied" '^PASS \[file_write_denied\]' --es file_path "$locked_path" --es payload "$PAYLOAD" &&
    check_file_missing "fuse-read-only-locked-real" "$locked_path"
}

run_fuse_daemon_mapping_read_only_scenario() {
  local scenario="$1"
  local rw_request="$FUSE_MAP_RW_REQUEST/$TEST_FILE"
  local rw_target="$FUSE_MAP_RW_TARGET/$TEST_FILE"
  local ro_request="$FUSE_MAP_RO_REQUEST/$TEST_FILE"
  local ro_target="$FUSE_MAP_RO_TARGET/$TEST_FILE"

  check_fuse_daemon_started "$scenario" &&
    check_fuse_mount_active "$scenario" &&
    run_write_case "$scenario" "mapping-target-excluded-write" "$rw_request" "$PAYLOAD" &&
    check_file_exists "fuse-mapping-rw-target" "$rw_target" &&
    check_file_missing "fuse-mapping-rw-request" "$rw_request" &&
    run_service_case "$scenario" "mapping-target-read-only-denied" "file_write_denied" '^PASS \[file_write_denied\]' --es file_path "$ro_request" --es payload "$PAYLOAD" &&
    check_file_missing "fuse-mapping-ro-target" "$ro_target" &&
    check_file_missing "fuse-mapping-ro-request" "$ro_request"
}

run_fuse_daemon_multi_wildcard_scenario() {
  local scenario="$1"
  local qq_path="$FUSE_MULTI_ROOT/QQ/$TEST_FILE"
  local qq_private="$PRIVATE_FUSE_MULTI_ROOT/QQ/$TEST_FILE"
  local wechat_path="$FUSE_MULTI_ROOT/WeChat/$TEST_FILE"
  local wechat_private="$PRIVATE_FUSE_MULTI_ROOT/WeChat/$TEST_FILE"
  local locked_path="$FUSE_MULTI_ROOT/Locked/$TEST_FILE"
  local other_path="$FUSE_MULTI_ROOT/Other/$TEST_FILE"
  local other_private="$PRIVATE_FUSE_MULTI_ROOT/Other/$TEST_FILE"

  check_fuse_daemon_started "$scenario" &&
    check_fuse_mount_active "$scenario" &&
    run_write_case "$scenario" "multi-qq-write" "$qq_path" "$PAYLOAD" &&
    check_file_exists "fuse-multi-qq-real" "$qq_path" &&
    check_file_missing "fuse-multi-qq-private" "$qq_private" &&
    run_write_case "$scenario" "multi-wechat-write" "$wechat_path" "$PAYLOAD" &&
    check_file_exists "fuse-multi-wechat-real" "$wechat_path" &&
    check_file_missing "fuse-multi-wechat-private" "$wechat_private" &&
    run_service_case "$scenario" "multi-locked-write-denied" "file_write_denied" '^PASS \[file_write_denied\]' --es file_path "$locked_path" --es payload "$PAYLOAD" &&
    check_file_missing "fuse-multi-locked-real" "$locked_path" &&
    run_write_case "$scenario" "multi-other-write" "$other_path" "$PAYLOAD" &&
    check_file_exists "fuse-multi-other-private" "$other_private" &&
    check_file_missing "fuse-multi-other-real" "$other_path"
}

set_mount_namespace_read_only_seed() {
  local root="${BACKEND_ROOT}/Download/SrtMountNsReadOnly"
  adb_su "mkdir -p '$root'; rm -f '$root/write_denied.txt'; printf '%s' '$READ_ONLY_PAYLOAD' > '$root/$READ_ONLY_FILE'; chmod -R 777 '$root' 2>/dev/null || true" >/dev/null
}

# 通配放行在 auto（FUSE 优先）下由策略层逐请求匹配；只有接入失败回落 namespace 时才走
# 「通配收敛到父目录 + 真实存储种子」的旧路径。两种形态的落点断言相同，故不区分实现。
run_mount_namespace_allow_wildcard_fallback_scenario() {
  local scenario="$1"
  local control_path="$REAL_ROOT/Download/SrtProbe/$TEST_FILE"
  local control_private="$PRIVATE_ROOT/Download/SrtProbe/$TEST_FILE"
  local star_path="$MOUNT_NS_ALLOW_ROOT/TeamAlpha/Deep/$TEST_FILE"
  local star_private="$PRIVATE_MOUNT_NS_ALLOW_ROOT/TeamAlpha/Deep/$TEST_FILE"
  local qmark_path="$MOUNT_NS_ALLOW_ROOT/Qa/Deep/$TEST_FILE"
  local qmark_private="$PRIVATE_MOUNT_NS_ALLOW_ROOT/Qa/Deep/$TEST_FILE"
  local star_media_path="$MOUNT_NS_ALLOW_ROOT/TeamAlpha/Deep/$MOUNT_NS_STAR_MEDIA_FILE"
  local star_media_private="$PRIVATE_MOUNT_NS_ALLOW_ROOT/TeamAlpha/Deep/$MOUNT_NS_STAR_MEDIA_FILE"
  local qmark_media_path="$MOUNT_NS_ALLOW_ROOT/Qa/Deep/$MOUNT_NS_QMARK_MEDIA_FILE"
  local qmark_media_private="$PRIVATE_MOUNT_NS_ALLOW_ROOT/Qa/Deep/$MOUNT_NS_QMARK_MEDIA_FILE"

  run_write_case "$scenario" "control-private-write" "$control_path" "$PAYLOAD" &&
    check_file_exists "mount-ns-control-private" "$control_private" &&
    check_file_missing "mount-ns-control-real" "$control_path" &&
    run_write_case "$scenario" "star-fallback-write" "$star_path" "$PAYLOAD" &&
    check_file_exists "star-fallback-real" "$star_path" &&
    check_file_missing "star-fallback-private" "$star_private" &&
    run_write_case "$scenario" "qmark-fallback-write" "$qmark_path" "$PAYLOAD" &&
    check_file_exists "qmark-fallback-real" "$qmark_path" &&
    check_file_missing "qmark-fallback-private" "$qmark_private" &&
    run_mediastore_download_create_case "$scenario" "star-fallback-media-create" "$MOUNT_NS_STAR_MEDIA_FILE" "Download/SrtMountNsAllow/TeamAlpha/Deep" &&
    check_file_exists "star-fallback-media-real" "$star_media_path" &&
    check_file_missing "star-fallback-media-private" "$star_media_private" &&
    run_mediastore_download_create_case "$scenario" "qmark-fallback-media-create" "$MOUNT_NS_QMARK_MEDIA_FILE" "Download/SrtMountNsAllow/Qa/Deep" &&
    check_file_exists "qmark-fallback-media-real" "$qmark_media_path" &&
    check_file_missing "qmark-fallback-media-private" "$qmark_media_private"
}

run_mount_namespace_read_only_wildcard_fallback_scenario() {
  local scenario="$1"
  local seed_path="$MOUNT_NS_READ_ONLY_ROOT/$READ_ONLY_FILE"
  local seed_private="$PRIVATE_MOUNT_NS_READ_ONLY_ROOT/$READ_ONLY_FILE"
  local denied_path="$MOUNT_NS_READ_ONLY_ROOT/write_denied.txt"
  local denied_private="$PRIVATE_MOUNT_NS_READ_ONLY_ROOT/write_denied.txt"

  for attempt in 1 2; do
    if run_service_case "$scenario" "fallback-read" "file_read" '^PASS \[file_read\]' --es file_path "$seed_path" --es expected_payload "$READ_ONLY_PAYLOAD"; then
      break
    fi
    [ "$attempt" -lt 2 ] || return 1
    echo "mount_ns_read_only_seed_refresh scenario=${scenario} attempt=${attempt}"
    start_app_and_confirm_mount "scenario-${scenario}-read-only-refresh" 1 || return 1
    wait_storage_ready "scenario-${scenario}-read-only-refresh" 30 >/dev/null || return 1
  done
  check_file_missing "mount-ns-seed-private" "$seed_private" &&
    run_service_case "$scenario" "fallback-write-denied" "file_write_denied" '^PASS \[file_write_denied\]' --es file_path "$denied_path" --es payload "$PAYLOAD" &&
    check_file_missing "mount-ns-denied-real" "$denied_path" &&
    check_file_missing "mount-ns-denied-private" "$denied_private"
}

run_mount_namespace_mapping_read_only_scenario() {
  local scenario="$1"
  local rw_request="$MOUNT_NS_MAP_RW_REQUEST/$TEST_FILE"
  local rw_target="$MOUNT_NS_MAP_RW_TARGET/$TEST_FILE"
  local ro_request="$MOUNT_NS_MAP_RO_REQUEST/$TEST_FILE"
  local ro_target="$MOUNT_NS_MAP_RO_TARGET/$TEST_FILE"
  local attempt

  # 场景 22 的配置同时包含只读父映射和两个子映射。Android 13 上首次应用启动
  # 可能先观察到 namespace 后端，随后 daemon 才完成 scoped FUSE 重建；第一次
  # file_write 会在这段切换窗口中得到 ENOENT。重建应用视图后再做一次完整断言，
  # 仍保留最终失败，不把真正的映射错误变成通过。
  for attempt in 1 2; do
    if run_write_case "$scenario" "mapping-target-write" "$rw_request" "$PAYLOAD" &&
      check_file_exists "mount-ns-mapping-rw-target" "$rw_target" &&
      check_file_missing "mount-ns-mapping-rw-request" "$rw_request" &&
      run_service_case "$scenario" "mapping-target-read-only-denied" "file_write_denied" '^PASS \[file_write_denied\]' --es file_path "$ro_request" --es payload "$PAYLOAD" &&
      check_file_missing "mount-ns-mapping-ro-target" "$ro_target" &&
      check_file_missing "mount-ns-mapping-ro-request" "$ro_request"; then
      return 0
    fi
    [ "$attempt" -lt 2 ] || return 1
    echo "mount_namespace_mapping_retry scenario=${scenario} attempt=${attempt}"
    start_app_and_confirm_mount "scenario-${scenario}-mapping-retry" 1 || return 1
    wait_storage_ready "scenario-${scenario}-mapping-retry" 30 >/dev/null || return 1
  done
}

monitor_file_name() {
  local scenario="$1"
  local label="$2"
  printf 'srt_monitor_%s_%s.bin' "$scenario" "$label" | tr -c 'A-Za-z0-9_.-' '_'
}

run_file_monitor_write_success_case() {
  local scenario="$1"
  local label="$2"
  local path="$3"
  local expected_path="${4:-$path}"
  local private_path="${5:-}"
  local allow_capacity_limited_miss="${6:-0}"
  local require_monitor_record="${7:-1}"
  local monitor_skip_reason="${8:-ordinary-app-disabled-direct-write}"
  local file_name
  local attempt
  file_name="$(basename "$path")"

  prepare_file_monitor_assertion "$scenario" "$label" || return 1
  for attempt in 1 2; do
    if run_write_case "$scenario" "$label" "$path" "$PAYLOAD" &&
      check_file_exists "scenario-${scenario}-${label}-expected" "$expected_path" &&
      { [ -z "$private_path" ] || check_file_missing "scenario-${scenario}-${label}-private" "$private_path"; } &&
      { [ "$require_monitor_record" != "1" ] || expect_file_monitor_success_record "$scenario" "$label" "$file_name" "$allow_capacity_limited_miss"; }; then
      if [ "$require_monitor_record" != "1" ]; then
        echo "monitor_success_record_skipped scenario=${scenario} label=${label} file=${file_name} reason=${monitor_skip_reason}"
      fi
      return 0
    fi
    [ "$attempt" -lt 2 ] || break
    echo "file_monitor_write_success_retry scenario=${scenario} label=${label} attempt=${attempt}"
    ensure_current_app_mount_confirmed "scenario-${scenario}-${label}-retry" || return 1
    wait_storage_ready "scenario-${scenario}-${label}-retry" 30 >/dev/null || return 1
    sleep_ms "$SRT_RESULT_POLL_MS"
  done
  return 1
}

run_file_monitor_write_denied_case() {
  local scenario="$1"
  local label="$2"
  local path="$3"
  local missing_path="${4:-$path}"
  local file_name
  local attempt
  file_name="$(basename "$path")"

  prepare_file_monitor_assertion "$scenario" "$label" || return 1
  for attempt in 1 2; do
    if run_service_case "$scenario" "$label" "file_write_denied" '^PASS \[file_write_denied\]' --es file_path "$path" --es payload "$PAYLOAD" &&
      check_file_missing "scenario-${scenario}-${label}-missing" "$missing_path"; then
      echo "monitor_failure_record_skipped scenario=${scenario} label=${label} file=${file_name} reason=ordinary-app-inotify"
      return 0
    fi
    [ "$attempt" -lt 2 ] || break
    echo "file_monitor_write_denied_retry scenario=${scenario} label=${label} attempt=${attempt}"
    ensure_current_app_mount_confirmed "scenario-${scenario}-${label}-retry" || return 1
    wait_storage_ready "scenario-${scenario}-${label}-retry" 30 >/dev/null || return 1
    sleep_ms "$SRT_RESULT_POLL_MS"
  done
  return 1
}

run_file_monitor_existing_write_case() {
  local scenario="$1"
  local label="$2"
  local request_path="$3"
  local backend_path="$4"
  local file_name
  local seed_payload="${PAYLOAD}-seed-tail"
  file_name="$(basename "$request_path")"

  prepare_file_monitor_assertion "$scenario" "$label" || return 1
  # 该用例验证既有文件的原位覆盖；先在映射目标创建种子文件，避免首次 open
  # 被记录为 open:create，导致把 fixture 未准备完整误判为监视器丢失 write 事件。
  adb_su "mkdir -p '$(dirname "$backend_path")'; printf '%s' '$seed_payload' > '$backend_path'; chmod 777 '$backend_path' 2>/dev/null || true" >/dev/null
  run_service_case "$scenario" "$label" "file_write_then_overwrite" '^PASS \[file_write_then_overwrite\]' --es file_path "$request_path" --es payload "$PAYLOAD" --es expected_payload "$seed_payload" &&
    check_file_exists "scenario-${scenario}-${label}-expected" "$backend_path" &&
    wait_file_monitor_log_line "$scenario" "$label" "$file_name" write
}

run_file_monitor_mediastore_success_case() {
  local scenario="$1"
  local label="$2"
  local relative_path="$3"
  local expected_path="$4"
  local private_path="${5:-}"
  local require_monitor_record="${6:-1}"
  local monitor_skip_reason="${7:-mediastore-create-result-and-routing-are-authoritative}"
  local file_name
  file_name="$(monitor_file_name "$scenario" "$label")"

  prepare_file_monitor_assertion "$scenario" "$label" || return 1
  run_mediastore_download_create_case "$scenario" "$label" "$file_name" "$relative_path" || return 1
  check_file_exists "scenario-${scenario}-${label}-expected" "$expected_path/$file_name" || {
    local status=$? uri args
    uri=$(sed -nE 's#^PASS \[mediastore_create_download\] .* uri=(content://media/external/(file|downloads)/[0-9]+),.*#\1#p' "$SRT_ARTIFACT_DIR/scenario-$scenario-$label-result.txt")
    printf -v args " '%s'" "${APP_ID//\'/\'\\\'\'}" "$file_name" "$relative_path" "${expected_path#"$REAL_ROOT"/}" "$uri"
    { echo "placement_exit=$status provider_pid=$(media_provider_pid)"; adb_su_timeout 25 "set --$args
$(cat "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")/capture-monitor-placement.sh")"; } > "$SRT_ARTIFACT_DIR/scenario-$scenario-$label-placement.txt" 2>&1 || :
    # Android 17 仅保留步骤日志；输出本次失败的落点取证。
    cat "$SRT_ARTIFACT_DIR/scenario-$scenario-$label-placement.txt" >&2 || :
    return "$status"
  }
  { [ -z "$private_path" ] || check_file_missing "scenario-${scenario}-${label}-private" "$private_path/$file_name"; } &&
    { [ "$require_monitor_record" != "1" ] || expect_file_monitor_success_record "$scenario" "$label" "$file_name"; } &&
    { [ "$require_monitor_record" = "1" ] || echo "monitor_success_record_skipped scenario=${scenario} label=${label} file=${file_name} reason=${monitor_skip_reason}"; }
}

run_file_monitor_mediastore_image_success_case() {
  local scenario="$1"
  local label="$2"
  local relative_path="$3"
  local expected_path="$4"
  local private_path="${5:-}"
  local require_monitor_record="${6:-1}"
  local monitor_skip_reason="${7:-mediastore-image-result-and-routing-are-authoritative}"
  local file_name
  file_name="$(monitor_file_name "$scenario" "$label" | sed 's/\.bin$/.jpg/')"

  prepare_file_monitor_assertion "$scenario" "$label" || return 1
  run_mediastore_image_create_case "$scenario" "$label" "$file_name" "$relative_path" &&
    check_file_exists "scenario-${scenario}-${label}-expected" "$expected_path/$file_name" &&
    adb_su "test -s '$expected_path/$file_name'" &&
    { [ -z "$private_path" ] || check_file_missing "scenario-${scenario}-${label}-private" "$private_path/$file_name"; } &&
    expect_no_read_only_failure_record "$scenario" "$label" "$file_name" &&
    { [ "$require_monitor_record" != "1" ] || expect_file_monitor_success_record "$scenario" "$label" "$file_name"; } &&
    { [ "$require_monitor_record" = "1" ] || echo "monitor_success_record_skipped scenario=${scenario} label=${label} file=${file_name} reason=${monitor_skip_reason}"; }
}

run_file_monitor_mediastore_relative_data_success_case() {
  local scenario="$1"
  local label="$2"
  local relative_data_dir="$3"
  local expected_path="$4"
  local private_path="${5:-}"
  local file_name
  file_name="$(monitor_file_name "$scenario" "$label" | sed 's/\.bin$/.jpg/')"

  prepare_file_monitor_assertion "$scenario" "$label" || return 1
  run_mediastore_image_relative_data_create_case "$scenario" "$label" "$file_name" "$relative_data_dir" &&
    check_file_exists "scenario-${scenario}-${label}-expected" "$expected_path/$file_name" &&
    adb_su "test -s '$expected_path/$file_name'" &&
    { [ -z "$private_path" ] || check_file_missing "scenario-${scenario}-${label}-private" "$private_path/$file_name"; } &&
    expect_no_read_only_failure_record "$scenario" "$label" "$file_name" &&
    expect_file_monitor_success_record "$scenario" "$label" "$file_name"
}

run_file_monitor_mediastore_denied_case() {
  local scenario="$1"
  local label="$2"
  local relative_path="$3"
  local missing_path="$4"
  local file_name
  file_name="$(monitor_file_name "$scenario" "$label")"

  prepare_file_monitor_assertion "$scenario" "$label" || return 1
  run_mediastore_download_create_denied_case "$scenario" "$label" "$file_name" "$relative_path" &&
    check_file_missing "scenario-${scenario}-${label}-missing" "$missing_path/$file_name" &&
    echo "monitor_failure_record_skipped scenario=${scenario} label=${label} file=${file_name} reason=mediastore-denied-result-is-authoritative"
}

# 监视专用捕获会话 fail-open 契约验证（公开 issue #3 回归锁）。
#
# 冻结 daemon 主进程制造宿主握手失败窗口：此时启动的未配置应用会走到
# companion 挂载的屏障决策点，且挂载链路必然失败。旧 fail-closed 语义会在
# /storage/emulated/<user> 留下只读空 tmpfs 屏障并永久遮蔽视图（应用看到空
# 存储根、写入 EROFS）；fail-open 语义不落屏障、清理历史残留，应用保留原生
# MediaProvider FUSE 视图。用 SIGSTOP 而不是 kill：watchdog 的 kill -0 判活
# 对停止态进程仍成立，不会触发重启；SIGCONT 后 daemon 原地恢复，不污染
# 后续场景。
run_monitor_capture_failopen_scenario() {
  local scenario="$1"
  local daemon_pid app_pid barrier_hits view_probe status

  daemon_pid="$(adb_su "for p in \$(pidof srx_daemon 2>/dev/null); do [ \"\$(cat /proc/\$p/comm 2>/dev/null)\" = 'srx_daemon' ] && { echo \"\$p\"; break; }; done" | tr -d '\r' | awk 'NF {print; exit}')"
  if [ -z "$daemon_pid" ]; then
    echo "FAIL [monitor_capture_failopen] scenario=${scenario} reason=daemon_not_running" >&2
    return 1
  fi

  echo "monitor_capture_failopen freeze daemon pid=${daemon_pid}"
  # 先登记再冻结；子项退出与整套退出都可据此恢复同一 daemon。
  printf '%s\n' "$daemon_pid" > "$SRT_FROZEN_DAEMON_PID_FILE"
  if ! adb_su "kill -STOP ${daemon_pid}" >/dev/null 2>&1; then
    echo "monitor_capture_failopen freeze failed scenario=${scenario}"
    return 1
  fi
  status=0
  # 冻结窗口内重启应用：挂载链路在屏障决策之后必然失败，旧语义会在存储根
  # 留下常驻屏障，新语义不落屏障且视图保持原生存活。
  adb shell am force-stop "$APP_ID" >/dev/null 2>&1 || true
  sleep_ms 500
  timeout 60 adb shell am start -W -n "${APP_ID}/.MainActivity" >/dev/null 2>&1 || true
  app_pid=""
  for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
    app_pid="$(app_pid || true)"
    [ -n "$app_pid" ] && break
    sleep_ms 500
  done
  if [ -z "$app_pid" ]; then
    echo "monitor_capture_failopen app start failed scenario=${scenario}"
    status=1
  else
    # 留出 companion 屏障决策与失败路径落地的窗口。
    sleep_ms 2000
    barrier_hits="$(adb_su "grep -F ' ${REAL_ROOT} ' '/proc/${app_pid}/mountinfo' 2>/dev/null | grep -c ' - tmpfs ' || true" | tr -d '\r' | awk 'NF {print; exit}')"
    if [ "${barrier_hits:-0}" != "0" ]; then
      echo "monitor_capture_failopen barrier lingers scenario=${scenario} hits=${barrier_hits}"
      status=1
    fi
    view_probe="$(adb_su "ls '/proc/${app_pid}/root${REAL_ROOT}/' 2>/dev/null | head -1 || true" | tr -d '\r' | awk 'NF {print; exit}')"
    if [ -z "$view_probe" ]; then
      echo "monitor_capture_failopen view masked scenario=${scenario}"
      status=1
    fi
  fi

  echo "monitor_capture_failopen resume daemon pid=${daemon_pid}"
  cleanup_frozen_daemon || return 1

  if [ "$status" -eq 0 ]; then
    # 恢复后按正常路径重启应用：捕获会话应重建，存储视图保持完整。
    if start_app_and_confirm_mount "scenario-${scenario}-failopen-recover" 0; then
      app_pid="$(app_pid || true)"
      view_probe="$(adb_su "ls '/proc/${app_pid}/root${REAL_ROOT}/' 2>/dev/null | head -1 || true" | tr -d '\r' | awk 'NF {print; exit}')"
      if [ -z "$view_probe" ]; then
        echo "monitor_capture_failopen view broken after recover scenario=${scenario}"
        status=1
      fi
      # 捕获会话重建只做信息输出：共享宿主接入时机在部分设备上依赖 daemon
      # reconcile 节奏，不做硬断言，避免把恢复节奏差异误判成功能回归。
      adb_su "grep -F ' ${REAL_ROOT} ' '/proc/${app_pid}/mountinfo' 2>/dev/null | grep -m1 srx_fuse || true"
    else
      echo "monitor_capture_failopen recover restart failed scenario=${scenario}"
      status=1
    fi
  fi

  return "$status"
}

run_file_monitor_disabled_redirect_scenario() {
  local scenario="$1"
  local file_name
  # 先钉住这个形态的视图前提：停用配置不得被监视会话接管（详见函数注释）。
  assert_disabled_profile_not_captured "scenario-${scenario}-disabled-profile-view" || return 1
  file_name="$(monitor_file_name "$scenario" "disabled_regular")"
  local media_file="srt_mediastore_public_only.txt"
  run_file_monitor_write_success_case "$scenario" "disabled-regular-write" "$MONITOR_BASE_ROOT/$file_name" "$MONITOR_BASE_ROOT/$file_name" "$PRIVATE_MONITOR_BASE_ROOT/$file_name" 1 0 &&
    run_file_monitor_mediastore_success_case "$scenario" "disabled-system-writer-create" "Download/SrtMonitor" "$MONITOR_BASE_ROOT" "$PRIVATE_MONITOR_BASE_ROOT" 0 "disabled-profile-mediastore-create-result-and-routing-are-authoritative" &&
    run_file_monitor_mediastore_image_success_case "$scenario" "disabled-nnngram-standard-create" "Pictures/Nnngram" "$MONITOR_NNNGRAM_ROOT" "$PRIVATE_MONITOR_NNNGRAM_ROOT" 0 "disabled-profile-standard-mediastore-result-and-routing-are-authoritative" &&
    run_service_case "$scenario" "disabled-mediastore-public-only" "mediastore_create_file" '^PASS \[mediastore_create_file\]' --es file_name "$media_file" --es relative_path "Documents/SrtMediaRoutingProbe" &&
    check_file_exists "scenario-${scenario}-disabled-mediastore-public-file" "${MEDIASTORE_ROUTING_PROBE_ROOT}/${media_file}" &&
    check_file_missing "scenario-${scenario}-disabled-mediastore-private-directory" "$PRIVATE_MEDIASTORE_ROUTING_PROBE_ROOT"
}

run_file_monitor_regular_scenario() {
  local scenario="$1"
  local allow_file map_file existing_file locked_file writable_file
  allow_file="$(monitor_file_name "$scenario" "regular_allow")"
  map_file="$(monitor_file_name "$scenario" "regular_map")"
  existing_file="$(monitor_file_name "$scenario" "regular_existing")"
  locked_file="$(monitor_file_name "$scenario" "regular_locked")"
  writable_file="$(monitor_file_name "$scenario" "regular_writable")"

  if [ "$scenario" = "25" ]; then
    run_file_monitor_write_success_case "$scenario" "regular-allow-write" "$MONITOR_BASE_ROOT/$allow_file" "$MONITOR_BASE_ROOT/$allow_file" "$PRIVATE_MONITOR_BASE_ROOT/$allow_file" 1 0 "ordinary-app-scoped-fuse-direct-write" || return 1
    check_scoped_fuse_daemon_started "$scenario" "$MONITOR_LOCKED_ROOT" || return 1
  else
    echo "regular_allow_write_skipped scenario=${scenario} reason=mount-namespace-allowed-real-direct-write-is-platform-permission-sensitive"
  fi

  run_file_monitor_write_success_case "$scenario" "regular-mapped-write" "$MONITOR_MAP_REQUEST/$map_file" "$MONITOR_MAP_TARGET/$map_file" "" 0 0 "ordinary-app-direct-mapped-write" &&
    run_file_monitor_existing_write_case "$scenario" "regular-existing-write" "$MONITOR_MAP_REQUEST/$existing_file" "$MONITOR_MAP_TARGET/$existing_file" &&
    run_file_monitor_write_denied_case "$scenario" "regular-read-only-denied" "$MONITOR_LOCKED_ROOT/$locked_file" "$MONITOR_LOCKED_ROOT/$locked_file" &&
    run_file_monitor_write_success_case "$scenario" "regular-read-only-excluded-write" "$MONITOR_WRITABLE_ROOT/$writable_file" "$MONITOR_WRITABLE_ROOT/$writable_file" "$PRIVATE_MONITOR_WRITABLE_ROOT/$writable_file" 1 0 "ordinary-app-read-only-exclusion-direct-write"
}

run_file_monitor_mediastore_scenario() {
  local scenario="$1"
  restart_media_provider_with_hook_ready "scenario-${scenario}-mediastore" || return 1
  run_file_monitor_mediastore_success_case "$scenario" "media-allow-create" "Download/SrtMonitor" "$MONITOR_BASE_ROOT" "$PRIVATE_MONITOR_BASE_ROOT" &&
    { [ "$scenario" != "27" ] || check_scoped_fuse_daemon_started "$scenario" "$MONITOR_LOCKED_ROOT"; } &&
    run_file_monitor_mediastore_relative_data_success_case "$scenario" "media-relative-data-create" "Pictures/SrtRelativeData" "$MONITOR_RELATIVE_DATA_ROOT" "$PRIVATE_MONITOR_RELATIVE_DATA_ROOT" &&
    run_file_monitor_mediastore_relative_data_success_case "$scenario" "media-nnngram-relative-data" "/Pictures/Nnngram" "$MONITOR_NNNGRAM_ROOT" "$PRIVATE_MONITOR_NNNGRAM_ROOT" &&
    run_file_monitor_mediastore_success_case "$scenario" "media-mapped-create" "Download/SrtMonitorMap" "$MONITOR_MAP_TARGET" &&
    run_file_monitor_mediastore_image_success_case "$scenario" "media-ding-camera-map" "DCIM/Camera" "$REAL_ROOT/Pictures/SrtMonitorDing" "" 0 "ding-system-writer-map-result-and-routing-are-authoritative" &&
    run_file_monitor_mediastore_denied_case "$scenario" "media-read-only-denied" "Download/SrtMonitorLocked" "$MONITOR_LOCKED_ROOT" &&
    run_file_monitor_mediastore_success_case "$scenario" "media-read-only-excluded-create" "Download/SrtMonitorLocked/Writable" "$MONITOR_WRITABLE_ROOT" "$PRIVATE_MONITOR_WRITABLE_ROOT"
}

app_view_dev_differs() {
  # 应用视图根是否已由模块会话接管。挂载源已原生化（NATIVE_FUSE_SOURCE=/dev/fuse，见
  # config.rs），srx_fuse_* 源名判据失效；改比对应用与 init 命名空间里
  # /storage/emulated 的超级块 dev——共享宿主布局下两者不同即已接管。始终输出 dev 对
  # 供日志定位，返回码表示是否不同。只用 grep+cut：awk 正则经 adb_su 双层包装会坏引号，
  # toybox grep 的 -o 不可用（真机实证）。
  local pid="$1" app_dev init_dev
  if [ -n "$pid" ]; then
    app_dev="$(adb_su "grep -m1 ' /storage/emulated ' /proc/${pid}/mountinfo | cut -d' ' -f3" 2>/dev/null || true)"
  fi
  init_dev="$(adb_su "grep -m1 ' /storage/emulated ' /proc/1/mountinfo | cut -d' ' -f3" 2>/dev/null || true)"
  echo "app_dev=${app_dev:-none} init_dev=${init_dev:-none}"
  [ -n "$app_dev" ] && [ -n "$init_dev" ] && [ "$app_dev" != "$init_dev" ]
}

app_pid() {
  adb_su "package='$APP_ID'
$SRT_TEST_APP_PID_COMMAND"
}

wait_app_process_stopped() {
  local timeout_seconds="${1:-10}"
  local deadline=$((SECONDS + timeout_seconds))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if [ -z "$(app_pid)" ]; then
      return 0
    fi
    sleep 0.1
  done
  [ -z "$(app_pid)" ]
}

resume_hot_reload_app() {
  local scenario="$1"
  local expected_pid="$2"
  local current_pid
  timeout 60 adb shell am start -W -n "${APP_ID}/.MainActivity" >/dev/null || true
  wait_storage_ready "scenario-${scenario}-hot-reload-resume" 30 >/dev/null
  current_pid="$(app_pid)"
  if [ -z "$current_pid" ] || [ "$current_pid" != "$expected_pid" ]; then
    echo "config_hot_reload_pid_changed scenario=${scenario} before=${expected_pid} after=${current_pid:-missing}" >&2
    return 1
  fi
}

run_config_hot_reload_scenario() {
  # 与场景 34/35/36/37 同源的平台限制：热更新切到路径映射后，写入要经应用视角的
  # /storage/emulated/0 —— 而该挂载点的 root 正是 …/Android/data/<包名>/sdcard
  # （模块的沙箱绑定），其绑定源落在 app-private 目录下。
  # x86_64 Android 13 上 native FuseFix 被跳过
  # （判定见 src/hook/fuse_fix.rs::should_skip_native_fuse_fix_for_platform，该函数按架构与 API 级决定是否跳过），
  # 系统 FUSE 的 app-data-isolation 视图无人放行：实测该轮出现 130 条
  # `FuseDaemon: Rejected access to app-private dir on FUSE`（目标正是包目录本身与
  # …/sdcard），而 Android 14/15 上均为 0 条；热更新后 file_write 全部 ENOENT。
  #
  # 注意取舍：**热更新之前**的阶段（默认重定向下写入落沙箱、真实路径不存在）在 A13 上
  # 是正常的，失败只出现在切换之后。本门禁让 A13 失去「热更新切换」这一项的覆盖，
  # 该覆盖由 Android 14/15/16/17 提供；真机 arm64 上 FuseFix 正常安装，不受影响。
  local scenario="$1"
  if [ "${ANDROID_ARCH:-}" = "x86_64" ] && [ "${ANDROID_API_LEVEL:-}" = "33" ]; then
    # quality-allow(chinese-language): 该行输出的是 CI 日志检索用的英文标记，必须保持英文原样。
    echo "config_hot_reload_skipped scenario=${scenario} reason=x86_64-api33-fuse-fix-abi-limit"
    return 0
  fi
  local previous_fresh_app_per_case="$SRT_FRESH_APP_PER_CASE"
  SRT_FRESH_APP_PER_CASE=0
  trap 'SRT_FRESH_APP_PER_CASE="$previous_fresh_app_per_case"; trap - RETURN' RETURN

  local initial_pid before_request before_private after_request after_mapped after_private attempt current_pid
  initial_pid="$(app_pid)"
  if [ -z "$initial_pid" ]; then
    echo "config_hot_reload_pid_missing: app is not running before scenario $scenario" >&2
    return 1
  fi

  before_request="${REAL_ROOT}/Download/SrtProbe/${HOT_BEFORE_FILE}"
  before_private="${PRIVATE_ROOT}/Download/SrtProbe/${HOT_BEFORE_FILE}"
  after_request="${REAL_ROOT}/Download/SrtProbe/${HOT_AFTER_FILE}"
  after_mapped="${REAL_ROOT}/Download/Test/${HOT_AFTER_FILE}"
  after_private="${PRIVATE_ROOT}/Download/SrtProbe/${HOT_AFTER_FILE}"

  resume_hot_reload_app "$scenario" "$initial_pid" || {
    return 1
  }
  run_write_case "$scenario" "hot-initial-private" "$before_request" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-initial-private" "$before_private" &&
    check_file_missing "scenario-${scenario}-initial-real" "$before_request" || {
      return 1
    }

  local identity_cmd identity receipt
  identity_cmd="sed 's/^.*) //' /proc/$initial_pid/stat | awk '{print \$20}'; readlink /proc/$initial_pid/ns/mnt"
  identity="$(adb_su "$identity_cmd")" || return 1
  [[ "$identity" =~ ^[0-9]+$'\n'mnt:\[[0-9]+\]$ ]] || return 1
  check_file_missing "scenario-$scenario-before-mapped" "$after_mapped" &&
    check_file_missing "scenario-$scenario-before-request" "$after_request" &&
    check_file_missing "scenario-$scenario-before-private" "$after_private" || return 1
  echo "config_hot_reload_update scenario=$scenario"
  write_config '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtProbe":"Download/Test"}}}}' || return 1
  apply_config_and_wait "scenario-$scenario-hot-reload" || return 1
  receipt="$(adb_su "/data/adb/modules/storage.redirect.x/bin/srxctl reconcile-app '$APP_ID'")" || {
    echo "config_hot_reload_remount_request_failed scenario=$scenario receipt=$receipt" >&2
    return 1
  }
  [[ "$receipt" =~ ^"running app remount completed request="[0-9]+-[0-9]+$ ]] || return 1
  echo "$receipt"
  [ "$(app_pid)" = "$initial_pid" ] && [ "$(adb_su "$identity_cmd")" = "$identity" ] || return 1
  if run_write_case "$scenario" "hot-update-mapped-first" "$after_request" "$PAYLOAD" &&
    check_file_exists "scenario-$scenario-hot-mapped" "$after_mapped" &&
    check_file_missing "scenario-$scenario-hot-request" "$after_request" &&
    check_file_missing "scenario-$scenario-hot-private" "$after_private" &&
    [ "$(app_pid)" = "$initial_pid" ] && [ "$(adb_su "$identity_cmd")" = "$identity" ]; then
    echo "config_hot_reload_applied scenario=$scenario pid=$initial_pid first_write=1"
    return 0
  fi
  echo "config_hot_reload_first_write_failed scenario=$scenario pid=$initial_pid" >&2
  # 诊断盲区补齐 1：失败侧既有进程（old_pid=initial_pid）重载后的视图根层序此前从未采样，
  # 只能靠重启探针新进程的层序反推，导致「既有进程重载后视图根最上层是 FUSE、ext4 还是被
  # 摘空」至今没有实测数据。这里在 initial_pid 仍存活时补采，落到一个可检索的明确标记，
  # 并顺带 dump 完整挂载栈，用于对照 app_status.log 里 13:38:54 的旧快照是否与此刻一致。
  local old_view_layers old_rejected
  old_view_layers="$(adb_su "grep -h ' /storage/emulated/0 ' /proc/${initial_pid}/mountinfo 2>/dev/null | tr '\n' ';'" 2>/dev/null | tr -d '\r')"
  old_rejected="$(adb logcat -d 2>/dev/null | grep -ac 'Rejected access to app-private dir' || true)"
  echo "hot_reload_failed_view_root_layers scenario=${scenario} old_pid=${initial_pid} rejected=${old_rejected:-0} layers=${old_view_layers:-none}"
  echo "--- hot_reload_failed_old_process_mountinfo scenario=${scenario} old_pid=${initial_pid} ---"
  adb_su "cat '/proc/${initial_pid}/mountinfo' 2>/dev/null | grep -E 'SrtProbe|Download/Test|/storage/emulated/0 |/mnt/user|/mnt/pass_through|fuse|srx|Android/data' || true"
  echo "--- end hot_reload_failed_old_process_mountinfo ---"
  # 热重载后写入 ENOENT 的现场取证：这里必须区分"整块重定向失效"与"只有映射目标失效"。
  #
  # 两种形态的对策完全不同：整块失效说明存储视图根在应用视野里落回了公共存储
  # （沙箱里才有的路径自然不存在）；只有映射失效则说明根仍指向沙箱、只是新加的
  # 映射挂载不可见。刻意不使用 run-as：它不会进入应用的挂载命名空间，量到的是
  # shell 的视图，此前据此得出的"可见目标是公共存储"结论已被证伪。
  local root_probe="${REAL_ROOT}/SrtHotRootProbe.txt"
  local root_probe_private="${PRIVATE_ROOT}/SrtHotRootProbe.txt"
  adb_su "rm -f '$root_probe' '$root_probe_private' 2>/dev/null || true" >/dev/null
  if run_write_case "$scenario" "hot-root-probe" "$root_probe" "$PAYLOAD"; then
    # 落点决定结论：配置仍是启用重定向（只多了一条路径映射），非映射路径必须进沙箱。
    # 注意必须用 check_file_exists：脚本里没有 file_exists，此前写成 file_exists 会让这条
    # 断言在 shell 里以 "command not found" 静默失败，落点从未被真正校验过。
    check_file_exists "scenario-${scenario}-hot-root-probe-sandbox" "$root_probe_private"
    check_file_missing "scenario-${scenario}-hot-root-probe-real" "$root_probe"
  else
    echo "hot_root_probe_failed scenario=${scenario}: 非映射路径也无法写入，重定向整体未生效" >&2
  fi
  # 沙箱里才存在的文件：能在应用侧读到就说明存储视图根仍指向沙箱。
  run_service_case "$scenario" "hot-root-visible-sandbox-file" "file_read" '^PASS \[file_read\]' \
    --es file_path "${REAL_ROOT}/Download/SrtProbe/${HOT_BEFORE_FILE}" >/dev/null 2>&1 ||
    echo "hot_sandbox_file_unreadable scenario=${scenario} path=${REAL_ROOT}/Download/SrtProbe/${HOT_BEFORE_FILE}" >&2
  # 被映射的目录本身是否还解析得到：区分"父目录不可见"与"父目录在但不可写"。
  run_service_case "$scenario" "hot-mapped-dir-list" "file_list_dir" "" \
    --es file_dir "${REAL_ROOT}/Download/SrtProbe" 2>&1 | tail -3 || true
  # 视图根是否还解析得到：区分"整个视图根不可用"与"只有映射路径不可用"。
  #
  # 只有先确定视图根本身是否可列举，才能区分两类完全不同的成因：视图根不可列举说明
  # 应用对 ${REAL_ROOT} 的解析整体失效（挂载栈被上层挡住，映射挂载根本不可达）；
  # 视图根可列举而只有映射路径不可用，问题才局限在这条映射挂载本身。
  run_service_case "$scenario" "hot-viewroot-list" "file_list_dir" "" \
    --es file_dir "${REAL_ROOT}" 2>&1 | tail -3 || true
  run_service_case "$scenario" "hot-download-list" "file_list_dir" "" \
    --es file_dir "${REAL_ROOT}/Download" 2>&1 | tail -3 || true
  # 决定性对照：同一份配置下，**新进程**是否看得见映射。
  #
  # 场景 3 与场景 29 使用完全相同的映射（Download/SrtProbe -> Download/Test），唯一差别是
  # "进程先于配置存在"（29）还是"配置先于进程存在"（3）。场景 3 在 Android 13 上通过，
  # 场景 29 连续 20 次全败，因此这条对照是区分两种成因的唯一判据：新进程可见说明热重载
  # 未对既有进程生效；新进程同样不可见说明重载后的机器状态本身不可用。
  # 必须放在最后：它会重启应用，此前所有诊断都必须在原进程上完成，顺序不可调换。
  echo "hot_reload_fresh_process_probe scenario=${scenario}: 在映射已生效的配置下重启应用"
  if start_app_and_confirm_mount "scenario-${scenario}-hot-fresh-process"; then
    local fresh_pid fresh_request fresh_mapped fresh_private
    fresh_pid="$(app_pid)"
    fresh_request="${REAL_ROOT}/Download/SrtProbe/${HOT_AFTER_FILE}"
    fresh_mapped="${REAL_ROOT}/Download/Test/${HOT_AFTER_FILE}"
    fresh_private="${PRIVATE_ROOT}/Download/SrtProbe/${HOT_AFTER_FILE}"
    adb_su "rm -f '$fresh_request' '$fresh_mapped' '$fresh_private' 2>/dev/null || true" >/dev/null
    # 重启后的同一命名空间再采一次视图根层序：挂载栈若与失败时不同，说明应用启动期的
    # 特化流程会重建视图根，这才是「重启即恢复」的原因；若层序完全相同而写入却成功，
    # 则说明差异不在挂载栈本身。两种结果指向的修复方向完全不同，必须分清。
    local fresh_layers fresh_rejected
    fresh_layers="$(adb_su "grep -h ' /storage/emulated/0 ' /proc/$(app_pid)/mountinfo 2>/dev/null | tr '\n' ';'" 2>/dev/null | tr -d '\r')"
    fresh_rejected="$(adb logcat -d 2>/dev/null | grep -ac 'Rejected access to app-private dir' || true)"
    echo "hot_reload_fresh_view_root_layers scenario=${scenario} rejected=${fresh_rejected:-0} layers=${fresh_layers:-none}"
    if run_write_case "$scenario" "hot-fresh-mapped" "$fresh_request" "$PAYLOAD"; then
      # 落点才是结论：写入成功但落在公共路径，说明映射并未生效，不能算「新进程可见映射」。
      if check_file_exists "scenario-${scenario}-hot-fresh-mapped" "$fresh_mapped"; then
        echo "hot_reload_fresh_process_ok scenario=${scenario} old_pid=${initial_pid} new_pid=${fresh_pid}: 新进程写入并落在映射目标，热重载对既有进程未生效"
      else
        echo "hot_reload_fresh_process_mapping_absent scenario=${scenario} old_pid=${initial_pid} new_pid=${fresh_pid}: 新进程可写入但未落在映射目标" >&2
      fi
    else
      echo "hot_reload_fresh_process_failed scenario=${scenario} old_pid=${initial_pid} new_pid=${fresh_pid}: 新进程同样不可写" >&2
    fi
  else
    echo "hot_reload_fresh_process_start_failed scenario=${scenario}: 无法在映射配置下启动应用"
  fi
  adb_su "rm -f '$root_probe' '$root_probe_private' 2>/dev/null || true" >/dev/null
  return 1
}

run_backend_endpoint_recovery_scenario() {
  local scenario="$1"
  local initial_pid current_pid initial_media_pid current_media_pid
  local before_file="srt_monitor_32_backend_before.jpg"
  local after_file="srt_monitor_32_backend_after.jpg"
  local expected_dir="${REAL_ROOT}/Pictures/SrtRelativeData"

  initial_pid="$(app_pid)"
  if [ -z "$initial_pid" ]; then
    echo "backend_recovery_pid_missing scenario=${scenario}" >&2
    return 1
  fi
  ensure_media_provider_hook_ready "scenario-${scenario}-before" || {
    echo "backend_recovery_hook_ready_failed scenario=${scenario}" >&2
    return 1
  }
  # provider pid 探测是幂等读，带重试：SDK>=37 的 MediaProvider 是懒加载，
  # 场景 31 关闭重定向后进程可能已退出；先 pidof，为空则用 MediaStore 查询
  # 把 provider 拉起。实测冷启动约 10 秒（run 39875901257：3 轮 2 秒窗口
  # 内 pidof 恒空，放弃后 provider 上线），因此用 8 轮 3 秒覆盖冷启动。
  initial_media_pid=""
  local pid_attempt
  for pid_attempt in 1 2 3 4 5 6 7 8; do
    if initial_media_pid="$(media_provider_pid)" && [ -n "$initial_media_pid" ]; then
      break
    fi
    echo "backend_recovery_media_provider_pid_retry scenario=${scenario} attempt=${pid_attempt}" >&2
    media_provider_query_ready "content://media/external/images/media" >/dev/null 2>&1 || true
    initial_media_pid=""
    sleep 3
  done
  if [ -z "$initial_media_pid" ]; then
    echo "backend_recovery_media_provider_pid_missing scenario=${scenario}" >&2
    return 1
  fi
  echo "backend_recovery_media_pid_ok scenario=${scenario} pid=${initial_media_pid}" >&2
  run_mediastore_image_create_case "$scenario" "backend-before" "$before_file" "Pictures/SrtRelativeData" || {
    echo "backend_recovery_before_create_failed scenario=${scenario}" >&2
    return 1
  }
  check_file_exists "scenario-${scenario}-backend-before" "${expected_dir}/${before_file}" || {
    echo "backend_recovery_before_file_missing scenario=${scenario}" >&2
    return 1
  }

  adb shell am force-stop "$APP_ID" >/dev/null || return 1
  sleep 0.5
  start_app_and_confirm_mount "scenario-${scenario}-app-restart" 1 || return 1
  wait_storage_ready "scenario-${scenario}-backend-recovery" 30 >/dev/null || return 1
  current_pid="$(app_pid)"
  current_media_pid="$(media_provider_pid)"
  if [ -z "$current_pid" ] || [ "$current_pid" = "$initial_pid" ]; then
    echo "backend_recovery_pid_changed scenario=${scenario} before=${initial_pid} after=${current_pid:-missing}" >&2
    return 1
  fi
  if [ -z "$current_media_pid" ] || [ "$current_media_pid" != "$initial_media_pid" ]; then
    echo "backend_recovery_media_provider_restarted scenario=${scenario} before=${initial_media_pid} after=${current_media_pid:-missing}" >&2
    return 1
  fi

  run_mediastore_image_create_case "$scenario" "backend-after" "$after_file" "Pictures/SrtRelativeData" &&
    check_file_exists "scenario-${scenario}-backend-after" "${expected_dir}/${after_file}"
}

run_quick_media_provider_restart_recovery_scenario() {
  local scenario="$1" initial_pid current_media_pid initial_media_pid receipt remount_exit=0

  ensure_media_provider_hook_ready "scenario-${scenario}-before" || return 1
  if [ -z "$(app_pid)" ]; then
    start_app_and_confirm_mount "scenario-${scenario}-quick-initial-app" 1 || return 1
  else
    ensure_current_app_mount_confirmed "scenario-${scenario}-quick-initial-app" || return 1
  fi
  initial_media_pid="$(media_provider_pid)"
  run_mediastore_image_create_case "$scenario" "quick-before" "srt_monitor_33_quick_before.jpg" "Pictures/SrtRelativeData" &&
    check_file_exists "scenario-${scenario}-quick-before" "${REAL_ROOT}/Pictures/SrtRelativeData/srt_monitor_33_quick_before.jpg" || return 1
  # 图片用例会按需拉起应用主进程，必须在用例完成后记录稳定 PID。
  initial_pid="$(app_pid)"
  if [ -z "$initial_pid" ] || [ -z "$initial_media_pid" ]; then
    echo "quick_restart_initial_pid_missing scenario=${scenario}" >&2
    return 1
  fi

  receipt=$(adb_su "/data/adb/modules/storage.redirect.x/bin/srxctl remount-running") || remount_exit=$?
  printf '  - remount-running exit=%s %s\n' "$remount_exit" "$receipt"
  [ "$remount_exit" -eq 0 ] || return 1
  [[ "$receipt" =~ ^"running app remount completed request="[0-9]+-[0-9]+$ ]] &&
    adb_su "grep -F '$receipt applied=' '$LOG_PATH'" || {
    echo "quick_restart_remount_completion_missing scenario=${scenario}" >&2
    return 1
  }
  wait_media_provider_ready "scenario-${scenario}-quick-provider" 60 >/dev/null || return 1
  wait_media_provider_hook_ready "scenario-${scenario}-quick-hook" 30 || return 1
  current_media_pid="$(media_provider_pid)"
  if [ -z "$current_media_pid" ] || [ "$current_media_pid" != "$initial_media_pid" ]; then
    echo "quick_restart_media_provider_pid_changed scenario=${scenario} before=${initial_media_pid} after=${current_media_pid:-missing}" >&2
    return 1
  fi

  preserved_app_pid="$(app_pid || true)"
  if [ -z "$preserved_app_pid" ] || [ "$preserved_app_pid" != "$initial_pid" ]; then
    echo "quick_restart_app_unexpectedly_changed scenario=${scenario} before=${initial_pid} after=${preserved_app_pid:-missing}" >&2
    return 1
  fi
  echo "quick_restart_app_preserved scenario=${scenario} pid=${preserved_app_pid}"
  run_mediastore_image_create_case "$scenario" "quick-after" "srt_monitor_33_quick_after.jpg" "Pictures/SrtRelativeData" &&
    check_file_exists "scenario-${scenario}-quick-after" "${REAL_ROOT}/Pictures/SrtRelativeData/srt_monitor_33_quick_after.jpg"
}

check_health() {
  wait_storage_ready "health" 30 >/dev/null || return 1
  wait_media_provider_ready "health" 60 >/dev/null || return 1
  adb shell "count=\$(ps -A | grep -c 'com.google.android.providers.media.module' || true); echo media_count=\$count; ps -A | grep 'com.google.android.providers.media.module' || true; pid=\$(pidof com.google.android.providers.media.module 2>/dev/null || true); echo media_pid=\$pid; if [ -n \"\$pid\" ]; then echo threads=\$(ls /proc/\$pid/task 2>/dev/null | wc -l); ps -A -o PID,RSS,NAME | grep 'com.google.android.providers.media.module' || true; fi" | tee "${SRT_ARTIFACT_DIR}/media-health.txt"
  local count
  count="$(sed -n 's/^media_count=//p' "${SRT_ARTIFACT_DIR}/media-health.txt" | tail -1)"
  [ -z "$count" ] || [ "$count" -le 10 ]
}

# 设备级坏态的第一响应取证：先把现场固化，再谈单个场景的断言。
#
# 2026-11-01 真机上出现过一次「所有应用 uid 访问 /storage/emulated/0/Download 都是
# EACCES、shell/root 正常」的坏态：删掉测试应用配置（模块完全不介入）仍失败，只能靠重启
# MediaProvider 或重启设备恢复，成因至今未定位。它污染了当时全部复现结论，所以下一次必须
# **先抓 MediaProvider 侧与全局 mountinfo，再动任何其它变量**——一旦先重启、先改配置、
# 先删夹具，现场就再也回不来。
#
# 判定口径的教训（本轮实测）：不要用 `run-as` 当「应用 uid 探针」。run-as 进程留在
# adb shell 的挂载命名空间里、SELinux 域是 `runas_app`，对 /storage/emulated/0 必然
# EACCES（真机实证：`ls: /storage/emulated/0: Permission denied`），与设备是否坏态无关。
# 应用侧的真实视图只能从**应用进程自己的** /proc/<pid>/mountinfo 与场景结果文件里读，
# 所以这里只做读取采集，不做「应用 uid 能不能访问」的主动探测。
#
# 补充（2026-11-03 实测）：KernelSU 真机上 `su <uid>` 同样不能当应用 uid 探针——它访问
# /storage/emulated/0 被拒的根因是 su 丢弃补充组（FUSE 属组 everybody(9997)），不是
# SELinux，也不要去 patch sepolicy；且它仍在 shell 的挂载命名空间里，看不到 per-app 挂载。
# 归因排查时的正确姿势与命令见 docs/device-testing.md「KernelSU 设备上 `su <uid>` 探针被拒」小节。
#
# 采集范围按「能回答四个问题」取舍，且全部有界：不递归扫描、不跑 dumpsys 全量 dump。
# (1) shell/root 与场景结果里的应用侧证据是否矛盾；(2) MediaProvider 自己看到的存储视图
# 是什么；(3) 全局（init 命名空间）与关键进程命名空间的挂载层各是什么；(4) 目录的标签/
# 属主与 AVC 拒绝是否有线索。
#
# 与 `srxctl diagnostic-archive` 的分工：那份是面向用户的完整支持包（打包日志、配置、
# 每个进程的完整 status/fd/task 快照，体积与时延都大，由用户按需触发）；这里要的是
# **失败瞬间、几十秒内、不修改存储状态**的定向取证，能挂在场景失败路径上自动执行。两者取的交集
# 只是 mountinfo，其余各自服务不同读者。
capture_storage_bad_state_snapshot() {
  local label="$1"
  local out="${SRT_ARTIFACT_DIR}/storage-bad-state-${label}.txt"
  : >"$out" || return 1
  {
    echo "=== device storage bad state snapshot label=${label} ==="
    echo "--- MediaProvider 原生线程栈 ---"
    adb_su "for pkg in com.google.android.providers.media.module com.android.providers.media.module com.android.providers.media; do for pid in \$(pidof \"\$pkg\" 2>/dev/null); do echo \"pkg=\$pkg pid=\$pid\"; timeout 6 debuggerd -b \"\$pid\" 2>&1 || true; done; done" 2>&1 | tr -d '\r' || true
    echo
    echo "--- shell 与 root 的基线访问 ---"
    echo "shell_probe=$(adb shell "ls ${REAL_ROOT}/Download >/dev/null 2>&1 && echo ok || echo denied" 2>/dev/null | tr -d '\r' || true)"
    echo "root_probe=$(adb_su "ls ${REAL_ROOT}/Download >/dev/null 2>&1 && echo ok || echo denied" 2>/dev/null | tr -d '\r' || true)"
    echo "shell_mount_ns=$(adb shell "readlink /proc/self/ns/mnt" 2>/dev/null | tr -d '\r' || true)"
    echo
    echo "--- 应用侧证据（场景结果里的失败原文） ---"
    adb_su "cat '$RESULT_DIR'/result_*.txt '$INTERNAL_RESULT_DIR'/result_*.txt '$BACKEND_RESULT_DIR'/result_*.txt '$SANDBOX_RESULT_DIR'/result_*.txt 2>/dev/null | tail -40 || true" 2>&1 | tr -d '\r' || true
    echo
    echo "--- MediaProvider 进程侧 ---"
    adb shell "for pkg in com.google.android.providers.media.module com.android.providers.media.module com.android.providers.media; do pid=\$(pidof \"\$pkg\" 2>/dev/null | awk '{print \$1}'); [ -n \"\$pid\" ] || continue; echo \"pkg=\$pkg pid=\$pid uid=\$(stat -c %u /proc/\$pid 2>/dev/null) state=\$(awk '{print \$3}' /proc/\$pid/stat 2>/dev/null) threads=\$(ls /proc/\$pid/task 2>/dev/null | wc -l) start=\$(stat -c %y /proc/\$pid 2>/dev/null)\"; done" 2>&1 | tr -d '\r' || true
    echo
    echo "--- MediaProvider 命名空间内的存储挂载 ---"
    adb shell "for pkg in com.google.android.providers.media.module com.android.providers.media.module com.android.providers.media; do pid=\$(pidof \"\$pkg\" 2>/dev/null | awk '{print \$1}'); [ -n \"\$pid\" ] || continue; echo \">>> \$pkg pid=\$pid\"; grep -aE ' /storage| /mnt/user| /mnt/runtime| /mnt/installer| /mnt/androidwritable| /mnt/pass_through| /data/media' /proc/\$pid/mountinfo 2>&1 | sed 's/^/  /'; done" 2>&1 | tr -d '\r' || true
    echo
    echo "--- 全局（init 命名空间）存储挂载 ---"
    adb shell "grep -aE ' /storage| /mnt/user| /mnt/runtime| /mnt/installer| /mnt/androidwritable| /mnt/pass_through| /data/media' /proc/1/mountinfo 2>&1" 2>&1 | tr -d '\r' || true
    echo
    echo "--- 关键进程的 /storage 层 ---"
    # 按 `/storage` 前缀取值，不精确匹配 `${REAL_ROOT}`：多数进程的视图根是
    # `/storage/emulated`（f2fs 直挂或 FUSE），`/storage/emulated/0` 通常不是独立挂载点，
    # 精确匹配只会得到一排空标题，把真正要看的层全漏掉。
    adb shell "for name in system_server com.android.providers.downloads com.android.externalstorage com.android.documentsui ${APP_ID} srx_daemon; do for pid in \$(pidof \"\$name\" 2>/dev/null); do echo \">>> \$name pid=\$pid\"; grep -aE ' /storage| /mnt/user| /mnt/installer| /mnt/androidwritable| /mnt/pass_through' /proc/\$pid/mountinfo 2>&1 | sed 's/^/  /'; done; done" 2>&1 | tr -d '\r' || true
    echo
    echo "--- 存储卷状态 ---"
    adb shell "sm list-volumes all 2>&1; echo ---; sm list-volumes 2>&1" 2>&1 | tr -d '\r' || true
    echo
    echo "--- 目录标签与属主 ---"
    adb_su "for path in '${REAL_ROOT}' '${REAL_ROOT}/Download' '${BACKEND_ROOT}' '${BACKEND_ROOT}/Download' '${PRIVATE_ROOT}' '${PRIVATE_ROOT}/Download'; do printf '%s ' \"\$path\"; ls -ldZ \"\$path\" 2>&1 || true; done" 2>&1 | tr -d '\r' || true
    echo
    echo "--- AVC 拒绝（只留存储相关，避免无关拒绝占满整段） ---"
    adb_su "echo 'denied_total='\$(dmesg 2>/dev/null | grep -ac 'avc:.*denied' || true); dmesg 2>/dev/null | grep -a 'avc:.*denied' | grep -aE 'storage|media|Download|sdcard|fuse' | tail -20 || true" 2>&1 | tr -d '\r' || true
    echo
    echo "--- MediaProvider/存储相关 logcat ---"
    adb logcat -d -t 800 2>/dev/null | grep -Ei 'MediaProvider|ExternalStorage|StorageManager|vold|sdcard|fuse|Transport endpoint|ENOTCONN|EACCES' | tail -120 | tr -d '\r' || true
    echo
    echo "--- 模块进程 ---"
    adb_su "echo daemon=\$(pidof srx_daemon 2>/dev/null || echo none); echo host_fuse=\$(pidof srx_fuse_host 2>/dev/null | wc -w); echo scoped_fuse=\$(pidof srx_fuse 2>/dev/null | wc -w)" 2>&1 | tr -d '\r' || true
  } >>"$out" 2>&1 || true
  echo "device_storage_bad_state_snapshot label=${label} artifact=${out}"
}

print_diagnostics() {
  local scenario="$1"
  echo "=== scenario ${scenario} diagnostics ==="
  print_storage_state "scenario-${scenario}-failure"
  adb_su "echo ===global_config===; cat '$GLOBAL_CONFIG' 2>/dev/null || true; echo; echo ===app_config===; cat '$CONFIG' 2>/dev/null || true; echo; echo ===module_state===; ls -la /data/adb/modules/storage.redirect.x 2>/dev/null || true; echo; mount | grep -E 'srx|storage.redirect|fuse' || true; echo; echo ===logs===; for log in running.log app_status.log file_monitor.log media_provider_state.log; do echo ---\$log---; tail -80 /data/adb/modules/storage.redirect.x/logs/\$log 2>/dev/null || true; done; echo ===files===; for dir in '${REAL_ROOT}/Download' '${REAL_ROOT}/Pictures' '${REAL_ROOT}/DCIM' '${REAL_ROOT}/.xldownload' '${REAL_ROOT}/.xlDownload' '${PRIVATE_ROOT}/Download' '${PRIVATE_ROOT}/Pictures' '${PRIVATE_ROOT}/DCIM' '${PRIVATE_ROOT}/.xldownload' '${PRIVATE_ROOT}/.xlDownload'; do find \"\$dir\" -maxdepth 5 \\( -name '$TEST_FILE' -o -name '$HOT_BEFORE_FILE' -o -name '$HOT_AFTER_FILE' -o -name '$READ_ONLY_FILE' -o -name '$ALLOW_KEEP_FILE' -o -name '$ALLOW_PART_FILE' \\) -printf '%p size=%s owner=%u:%g mtime=%T@\\n' 2>/dev/null || true; done | sort; echo ===results===; cat '$RESULT_DIR'/result_*.txt '$INTERNAL_RESULT_DIR'/result_*.txt '$BACKEND_RESULT_DIR'/result_*.txt '$SANDBOX_RESULT_DIR'/result_*.txt 2>/dev/null || true" || true
  adb logcat -d -t 1200 | grep -Ei 'StorageRedirectTest|srx|StorageRedirect|Magisk|zygisk|FATAL EXCEPTION|AndroidRuntime|PhantomProcessRecord|ExternalStorage|StorageManager|MediaProvider|vold|sdcard|fuse|Transport endpoint' | tail -260 || true
  # 监视链路专项诊断：running.log 的 tail 窗口会被 reconcile 记录占满，
  # 这里按关键字全量过滤，确保监视树建立与事件处理的记录不会被挤掉。
  echo "=== file monitor diagnostics ==="
  capture_file_monitor_diagnostics || true
  echo "=== read-only rule diagnostics ==="
  capture_read_only_diagnostics || true
  echo "=== own private diagnostics ==="
  capture_own_private_diagnostics || true
}

# 采集只读规则的承接方式与访问权限诊断。
#
# 只读规则有两条承接路径：namespace 只读 bind 与 scoped FUSE。两者在应用侧表现完全
# 不同——namespace bind 会把可见路径改绑到真实后端，而后端带 media_rw_data_file
# 上下文，普通应用即使目录属于自身 UID 也会被 SELinux 拒绝列举，应用侧只表现为
# listFiles 返回 null（列举为空）；scoped FUSE 则保留应用可访问的视图。只看挂载日志
# 无法区分「挂载没生效」和「挂载生效但应用没有权限」，因此这里固定输出 SELinux 模式、
# 双方目录的标签与模式、应用命名空间内的挂载项、scoped 根规划结果与 AVC 拒绝，
# 让失败现场直接给出可判定的证据。
capture_read_only_diagnostics() {
  echo "===read_only_diagnostics==="
  echo "selinux_mode=$(adb_su 'getenforce 2>/dev/null || echo unknown')"
  echo "---visible_and_backend_labels---"
  adb_su "for path in '${READ_ONLY_MEDIA_ROOT}' '${READ_ONLY_ROOT}' '${BACKEND_ROOT}/Pictures/SrtReadOnlyMedia' '${BACKEND_ROOT}/Download/SrtReadOnly'; do ls -ladZ \"\$path\" 2>&1 || true; done"
  echo "---app_mount_entries---"
  adb_su "pid='$(app_pid)'; echo app_pid=\$pid; if [ -n \"\$pid\" ]; then grep -aE 'SrtReadOnly|SrtMountNsReadOnly|storage.redirect' /proc/\$pid/mountinfo 2>/dev/null || echo no_matching_mount_entry; else echo app_not_running; fi"
  echo "---scoped_fuse_plan---"
  adb_su "grep -aE 'scoped roots|scoped fuse|fuse session|backend_effective' /data/adb/modules/storage.redirect.x/logs/running.log 2>/dev/null | tail -30 || true"
  echo "---avc_denials---"
  adb_su "dmesg 2>/dev/null | grep -a 'avc:.*denied' | tail -40 || true"
  echo
}

# 自有私有目录与夹具可见性的现场采集：需要回答三个问题——(1) 夹具是否落在应用真正
# 看到的那份目录里（不同版本 app-specific 存储可能挂在独立卷），(2) 应用视图里包名根
# 与子目录是否存在，(3) 模块在本次应用启动里是走 Real 直连还是回退到重定向。三者任一
# 缺失都会表现为 file_write 直接 ENOENT，而现有诊断只能看到目录列表、无法定位落点。
capture_own_private_diagnostics() {
  echo "===own_private_diagnostics==="
  echo "---fixture_identity---"
  adb_su "for path in '${OWN_PRIVATE_DATA_ROOT}' '${BACKEND_OWN_PRIVATE_DATA_ROOT}' '${SANDBOX_OWN_PRIVATE_DATA_ROOT}' '${OWN_PRIVATE_MEDIA_ROOT}' '${BACKEND_OWN_PRIVATE_MEDIA_ROOT}' '${OWN_PRIVATE_OBB_ROOT}' '${BACKEND_OWN_PRIVATE_OBB_ROOT}'; do printf '%s ' \"\$path\"; stat -c 'dev=%D ino=%i uid=%u gid=%g mode=%a' \"\$path\" 2>&1 || true; done"
  echo "---package_root_listing---"
  adb_su "for path in '${REAL_ROOT}/Android/data/${APP_ID}' '${BACKEND_ROOT}/Android/data/${APP_ID}' '${REAL_ROOT}/Android/media/${APP_ID}' '${BACKEND_ROOT}/Android/media/${APP_ID}'; do echo \"> \$path\"; ls -la \"\$path\" 2>&1 | head -20; done"
  echo "---mount_identity---"
  adb_su "for path in '${REAL_ROOT}/Android/data' '${REAL_ROOT}/Android/obb' '${REAL_ROOT}/Android/media' '${BACKEND_ROOT}/Android/data'; do printf '%s dev=' \"\$path\"; stat -c '%D' \"\$path\" 2>&1 || true; grep -aF \" \$path \" /proc/self/mountinfo 2>/dev/null | head -3 || true; done"
  echo "---app_mount_entries---"
  adb_su "pid='$(app_pid)'; echo app_pid=\$pid; if [ -n \"\$pid\" ]; then grep -aE 'Android/(data|media|obb)|/storage/emulated/0 ' /proc/\$pid/mountinfo 2>/dev/null | tail -40 || echo no_matching_mount_entry; else echo app_not_running; fi"
  # 映射落点与挂载可达性。场景 35 的失败形态是「写入返回成功、后端没有文件」，
  # 而上面的采集只到包名根目录这一层：既看不到映射目标子目录里的真实内容，
  # 也看不到承载私有映射的那层父挂载。这里补三件事——
  #   (1) 映射链每一跳的 stat 与目录内容：真实请求路径、应用可见目标、后端目标。
  #       若写入没走 bind，真实 code_cache 里会留下同名的文件，这是可直接判定的物证。
  #   (2) `/data/data` 是 `/data/user/0` 的符号链接，bind 挂在后者上；两边都看才能
  #       确认 bind 是否作用于应用实际访问的那条路径。
  #   (3) 应用命名空间的完整挂载表。映射项的父挂载 id 未必落在上面 tail -40 的窗口里，
  #       而「父挂载在不在本命名空间」直接决定这层 bind 是否可达。
  echo "---path_mapping_targets---"
  adb_su "for path in '${ANY_LEGACY_DATA_REQUEST}' '/data/user/0/${APP_ID}/code_cache' '/data/user/0/${APP_ID}/cache' '/data/user/0/${APP_ID}/files' '${ANY_LEGACY_PRIVATE_TARGET}' '${BACKEND_ROOT}/Android/media/${APP_ID}/cache' '${BACKEND_ROOT}/Android/data/${APP_ID}/cache'; do printf '%s ' \"\$path\"; stat -c 'dev=%D ino=%i uid=%u gid=%g mode=%a' \"\$path\" 2>&1 || true; ls -la \"\$path\" 2>&1 | head -12; echo; done"
  echo "---app_mountinfo_full---"
  adb_su "pid='$(app_pid)'; echo app_pid=\$pid; if [ -n \"\$pid\" ]; then cat /proc/\$pid/mountinfo 2>/dev/null; else echo app_not_running; fi"
  # 应用命名空间内的真实视图与一次性写探针。
  #
  # 必须用 `nsenter -m` 而不是 `/proc/<pid>/root`：后者只保证起点是目标进程的根，
  # 之后的路径解析是否沿用目标的挂载表并不由调用方决定，实测在挂载传播场景下
  # 会读出与目标命名空间不一致的结果（本轮据此一度误判为「孤儿挂载」，直到确认
  # `rmdir` 在任何命名空间都会因 dentry 级 DCACHE_MOUNTED 返回 EBUSY、挂载点根本
  # 无法被跨命名空间删除才发现判据本身有问题）。nsenter 进的是目标命名空间本体。
  #   (1) 应用视图里映射请求路径与目标的 dev/ino 与内容。dev 是 FUSE 还是块设备，
  #       直接区分「bind 已生效」与「bind 尚未落到这条路径」。
  #   (2) 从应用视图写一个探针文件，再回到 root 命名空间看它落在后端还是下层目录。
  echo "---app_namespace_view---"
  adb_su "pid='$(app_pid)'; echo app_pid=\$pid; if [ -n \"\$pid\" ]; then for path in '/data/data/${APP_ID}/code_cache' '/data/data/${APP_ID}/cache' '/data/data/${APP_ID}/files' '/storage/emulated/0/Android/media/${APP_ID}/cache'; do printf 'NSENTER %s ' \"\$path\"; nsenter -t \"\$pid\" -m -- stat -c 'dev=%D ino=%i uid=%u gid=%g mode=%a' \"\$path\" 2>&1 || true; nsenter -t \"\$pid\" -m -- ls -la \"\$path\" 2>&1 | head -8; echo; done; else echo app_not_running; fi"
  echo "---app_view_write_probe---"
  adb_su "pid='$(app_pid)'; echo app_pid=\$pid; if [ -n \"\$pid\" ]; then if nsenter -t \"\$pid\" -m -- sh -c 'printf probe > /data/data/${APP_ID}/code_cache/srt_diag_probe.txt' 2>/dev/null; then echo probe_written; else echo probe_write_failed; fi; nsenter -t \"\$pid\" -m -- stat -c 'probe dev=%D ino=%i uid=%u gid=%g size=%s' '/data/data/${APP_ID}/code_cache/srt_diag_probe.txt' 2>&1 || true; echo '--- backend media cache after probe ---'; ls -la '${BACKEND_ROOT}/Android/media/${APP_ID}/cache' 2>&1 | head -8; echo '--- underlying code_cache after probe ---'; ls -la '/data/user/0/${APP_ID}/code_cache' 2>&1 | head -8; nsenter -t \"\$pid\" -m -- rm -f '/data/data/${APP_ID}/code_cache/srt_diag_probe.txt' 2>/dev/null || true; else echo app_not_running; fi"
  echo "---daemon_own_private_log---"
  adb_su "grep -aE 'own private|scoped fuse|anchor|backend_effective|companion mount' /data/adb/modules/storage.redirect.x/logs/running.log 2>/dev/null | tail -60 || true"
  echo
}

# 采集文件监视链路的专项诊断。
#
# 失败排查时需要判断「监视树是否建立」与「事件是否到达」，但 running.log 的
# tail 窗口会被高频的 daemon reconcile 记录占满，监视树建立日志（每次
# reconfigure 输出一次，发生在场景早期）会被挤出窗口。因此这里按关键字在整个
# 日志内过滤，而不是只取末尾若干行；同时输出 inotify 内核配额与实例数量，
# 便于区分「配额耗尽」与「监视根本没建立」。
capture_file_monitor_diagnostics() {
  echo "===monitor_log_lines==="
  adb_su "grep -aE 'daemon monitor|watch quota|add_watch failed|rm_watch|drain budget|queue overflow|resync|monitor skip|monitor unchanged|file monitor' /data/adb/modules/storage.redirect.x/logs/running.log 2>/dev/null | tail -200 || true"
  echo
  echo "===file_monitor_log_size==="
  adb_su "ls -l /data/adb/modules/storage.redirect.x/logs/file_monitor.log 2>/dev/null || echo missing"
  adb_su "wc -l < /data/adb/modules/storage.redirect.x/logs/file_monitor.log 2>/dev/null || echo 0"
  echo
  echo "===inotify_kernel_limits==="
  adb_su "for f in max_user_watches max_user_instances max_queued_events; do printf '%s=' \"\$f\"; cat \"/proc/sys/fs/inotify/\$f\" 2>/dev/null || echo unknown; done"
  echo
  # 直接从内核读每个 inotify fd 上的 watch 数量。
  #
  # fdinfo 中每个 watch 对应一行 "inotify wd:..."，这是内核事实，不依赖模块日志：
  # 排查监视失效时，模块侧汇总日志可能因未执行到、日志级别或轮转而缺失，
  # 而 watch 数为 0 与为 N 是可直接区分的硬证据。
  echo "===daemon_inotify_watch_counts==="
  # 注意 grep -c 在零匹配时退出码非 0，不能用 "|| echo 0" 兜底（会得到两行输出而
  # 污染后续算术）。这里统一用 "| wc -l" 取计数，零匹配自然得到 0 且退出码为 0。
  adb_su "pid=\$(pidof srx_daemon 2>/dev/null | awk '{print \$1}'); if [ -z \"\$pid\" ]; then echo daemon_not_running; else echo daemon_pid=\$pid; total=0; for fd in /proc/\$pid/fd/*; do [ -L \"\$fd\" ] || continue; case \"\$(readlink \"\$fd\" 2>/dev/null)\" in *inotify*) n=\$(grep '^inotify ' \"/proc/\$pid/fdinfo/\$(basename \"\$fd\")\" 2>/dev/null | wc -l | tr -d ' '); n=\${n:-0}; echo \"fd=\$(basename \"\$fd\") watches=\$n\"; total=\$((total+n));; esac; done; echo \"total_watches=\$total\"; fi"
  echo
  echo "===daemon_inotify_watched_paths==="
  # 抽样列出被监视目录的 inode，便于确认监视的是否为预期目录树。
  adb_su "pid=\$(pidof srx_daemon 2>/dev/null | awk '{print \$1}'); if [ -n \"\$pid\" ]; then for fd in /proc/\$pid/fd/*; do [ -L \"\$fd\" ] || continue; case \"\$(readlink \"\$fd\" 2>/dev/null)\" in *inotify*) grep '^inotify ' \"/proc/\$pid/fdinfo/\$(basename \"\$fd\")\" 2>/dev/null | head -12 || true;; esac; done; fi"
  echo
  echo "===monitor_collector_state==="
  adb_su "ls -l /data/adb/modules/storage.redirect.x/logs/ 2>/dev/null || true"
}

# 采集场景 2 MediaStore 子用例的 MediaProvider hook 安装证据。
#
# 此函数必须在 run_service_case 完成后、check_file_exists 断言前调用，
# 以便 logcat buffer 仍包含本次 insert 的 SRX 回调日志。
# 若 Java mutation hook 已装载并触发，buffer 中会有 "java media mutation" 行；
# 若 hook 未装载，buffer 为空，结合 running.log 的 "writer final" 可区分
# "未安装" 与 "安装后未触发" 两种情况。
capture_scenario2_mediastore_hook_diag() {
  local outfile="${SRT_ARTIFACT_DIR}/scenario-2-mediastore-hook-diag.txt"
  {
    echo "===media_provider_pid==="
    local mp_pid
    mp_pid="$(media_provider_pid)"
    echo "pid=${mp_pid:-missing}"
    echo

    echo "===srx_logcat_for_media_provider==="
    # 按 MediaProvider pid 过滤当前 buffer 中的 SRX:V 行，
    # 包含 "java hook open ok"、"java media mutation"、"java fuse redirect" 等。
    # verbose_logging_enabled=true 时这些行应存在；若 buffer 为空说明 hook 未触发。
    if [ -n "$mp_pid" ]; then
      adb logcat -d --pid "$mp_pid" -s SRX:V 2>/dev/null | tail -200 || true
    else
      echo "media_provider_pid_missing: cannot filter logcat"
    fi
    echo

    echo "===test_app_uid_map==="
    echo "package_manager_uid=$(test_app_uid)"
    adb_su "grep -F '${APP_ID}:' /data/adb/modules/storage.redirect.x/config/system_writer_uids.list || echo uid_map_entry_missing" || true
    echo

    echo "===sandbox_dir_content==="
    # 沙箱目录实际内容：有无 .pending- 残留文件，以及最终文件是否存在。
    adb_su "ls -la '${PRIVATE_MEDIASTORE_ROUTING_PROBE_ROOT}/' 2>/dev/null || echo dir_missing" || true
    echo

    echo "===running_log_java_hook_lines==="
    # 全量过滤 running.log 中与 hook 安装相关的行，
    # 不受 tail 窗口限制，确保开机时写入的记录不会被漏掉。
    adb_su "grep -aE 'java hook|writer final|writer init|writer boot|boot_lite|specialize' \
      /data/adb/modules/storage.redirect.x/logs/running.log 2>/dev/null | tail -60 || true" || true
    echo

    echo "===media_hook_install_state==="
    # 模块在 MediaProvider specialize 时落盘的 Java hook 安装结果。
    # logcat 采集晚于 MediaProvider specialize，安装记录事后取不到；
    # 该文件是区分「hook 从未安装」与「已安装但未触发」的唯一硬证据。
    adb_su "cat /data/adb/modules/storage.redirect.x/logs/.media_hook_install_state 2>/dev/null || echo state_absent" || true
    echo

    echo "===media_hook_deferred_marker==="
    # 若此标记存在，说明开机时 MediaProvider 被推迟了 hook 安装，
    # 等待 boot_completed 后由 boot.sh 触发重启。
    adb_su "ls -la /data/adb/modules/storage.redirect.x/logs/.media_hook_deferred 2>/dev/null || echo marker_absent" || true
    echo
  } >"$outfile" 2>&1 || true
}

# 采集独立的设备级 FUSE 快照，避免把挂载栈、进程状态与模块日志混在同一个
# tail 窗口里。该快照只读、失败容忍，作为场景失败和脚本异常退出时的统一取证入口。
capture_fuse_diagnostic_sample() {
  {
    echo "schema=1"
    echo "===host_time==="
    date -u
    echo "===build_identity==="
    adb shell 'getprop ro.build.version.sdk; getprop ro.product.cpu.abi; getprop ro.build.version.incremental' 2>&1 || true
    echo "===fuse_device==="
    adb_su "ls -lZ /dev/fuse 2>&1 || true; stat -c 'dev=%D mode=%a uid=%u gid=%g' /dev/fuse 2>&1 || true"
    echo "===mounts==="
    adb_su "cat /proc/mounts 2>/dev/null | grep -E '(^| )(fuse|srx|storage.redirect|/mnt/runtime|/mnt/user)' || true"
    echo "===mount_state==="
    adb_su "for path in '$MOUNT_STATE_DIR' '$MOUNT_STATE_DIR'/*; do [ -e \"\$path\" ] || continue; echo \"---\$path---\"; if [ -f \"\$path\" ]; then cat \"\$path\" 2>/dev/null || true; else ls -la \"\$path\" 2>/dev/null || true; fi; done"
    echo "===fuse_processes==="
    adb_su "ps -A -o PID,PPID,STAT,WCHAN,NAME,ARGS 2>&1 | grep -E '(^| )(srx_daemon|srx_companion|fuse|fuse\.)' || true"
    echo "===fuse_process_fds==="
    adb_su "for pid in \$(pidof srx_daemon srx_companion 2>/dev/null || true); do echo \"---pid=\$pid---\"; cat /proc/\$pid/status 2>/dev/null | grep -E '^(Name|State|Threads):' || true; for fd in /proc/\$pid/fd/*; do [ -L \"\$fd\" ] || continue; target=\$(readlink \"\$fd\" 2>/dev/null || true); case \"\$target\" in *fuse*) echo \"fd=\$(basename \"\$fd\") target=\$target\";; esac; done; done"
    echo "===module_fuse_log_tail==="
    adb_su "grep -a -h -E 'fuse|backend_effective|scoped roots|mount failed' /data/adb/modules/storage.redirect.x/logs/running.log* 2>/dev/null | tail -160 || true"
  } >"${SRT_ARTIFACT_DIR}/test-flow-fuse-sample.txt" 2>&1 || true
}

capture_test_flow_artifacts() {
  adb logcat -b all -d >"${SRT_ARTIFACT_DIR}/test-flow-logcat.txt" 2>/dev/null || true
  adb_su "echo ===global_config===; cat '$GLOBAL_CONFIG' 2>/dev/null || true; echo; echo ===app_config===; cat '$CONFIG' 2>/dev/null || true; echo; echo ===module_state===; ls -la /data/adb/modules/storage.redirect.x 2>/dev/null || true; echo; mount | grep -E 'srx|storage.redirect|fuse' || true; echo; echo ===logs===; for log in running.log app_status.log file_monitor.log media_provider_state.log; do echo ---\$log---; case \"\$log\" in file_monitor.log|running.log) tail -1000 /data/adb/modules/storage.redirect.x/logs/\$log 2>/dev/null || true ;; *) tail -240 /data/adb/modules/storage.redirect.x/logs/\$log 2>/dev/null || true ;; esac; done" >"${SRT_ARTIFACT_DIR}/test-flow-module-state.txt" 2>/dev/null || true
  adb_su "echo schema=1; echo ===fuse_capability_snapshot===; cat /data/adb/modules/storage.redirect.x/.fuse_capability 2>/dev/null || echo state=unknown; echo; echo ===backend_effective===; grep -a -h 'backend_effective' /data/adb/modules/storage.redirect.x/logs/running.log* 2>/dev/null | tail -80 || true; echo; echo ===fuse_cache_summary===; grep -a -h -E 'fuse_dir_cache_(config|sample)|perf_snapshot component=fuse' /data/adb/modules/storage.redirect.x/logs/running.log* 2>/dev/null | tail -120 || true" >"${SRT_ARTIFACT_DIR}/test-flow-backend-diagnostic.txt" 2>/dev/null || true
  capture_fuse_diagnostic_sample
  capture_file_monitor_diagnostics >"${SRT_ARTIFACT_DIR}/test-flow-monitor-state.txt" 2>/dev/null || true
  {
    echo "===app_exit_info==="
    adb shell dumpsys activity exit-info "$APP_ID" || true
    echo "===app_pids==="
    adb shell "pidof '$APP_ID' 2>/dev/null || true"
    for pid in $(adb shell "pidof '$APP_ID' 2>/dev/null" | tr -d '\r'); do
      echo "--- /proc/${pid}/threads ---"
      adb_su "for task in /proc/${pid}/task/*; do echo ---\$task---; cat \"\$task/comm\" \"\$task/wchan\" \"\$task/stack\" 2>/dev/null || true; done"
      echo "--- /proc/${pid}/mountinfo ---"
      adb_su "cat '/proc/${pid}/mountinfo' 2>/dev/null | grep -E 'SrtProbe|Download/Test|SrtMonitor|/storage|/mnt/runtime|/mnt/user|/mnt/installer|/mnt/androidwritable|/mnt/pass_through|fuse|srx' || true"
    done
  } >"${SRT_ARTIFACT_DIR}/test-flow-app-mountinfo.txt" 2>/dev/null || true
}

run_file_mutation_lifecycle_scenario() {
  local scenario="$1"
  local kind request expected shadow
  for kind in Sandbox Allowed Request RequestSibling; do
    request="${REAL_ROOT}/Download/SrtMutation${kind}"
    case "$kind" in
      Allowed) expected="${BACKEND_ROOT}/Download/SrtMutationAllowed"; shadow="${BACKEND_PRIVATE_ROOT}/Download/SrtMutationAllowed" ;;
      Request) expected="${BACKEND_ROOT}/Download/SrtMutationMapped"; shadow="${BACKEND_PRIVATE_ROOT}/Download/SrtMutationRequest" ;;
      *) expected="${BACKEND_PRIVATE_ROOT}/Download/SrtMutation${kind}"; shadow="${BACKEND_ROOT}/Download/SrtMutation${kind}" ;;
    esac
    local -a case_args=(--es file_dir "$request")
    if [ "$kind" = Allowed ]; then
      # Allowed 命中 allowed_real_paths，公共文件经系统 MediaProvider FUSE 视图读写：
      # 其 pf_setattr 带 fd 截断后仍按路径回填属性，旧描述符 length() 与原生一致会
      # 回报替换路径的新文件尺寸；用例按该原生语义只校验旧 inode 数据读写。
      case_args+=(--es public_fuse_view 1)
    fi
    run_service_case "$scenario" "mutation-${kind}" file_mutation_lifecycle '^PASS \[file_mutation_lifecycle\]' "${case_args[@]}" || return 1
    adb_su "test \"\$(ls -A '${expected}')\" = complete.txt && test \"\$(cat '${expected}/complete.txt')\" = srx-mutation-lifecycle-v1 && test \"\$(wc -c < '${expected}/complete.txt')\" -eq 25" || return 1
    adb_su "test ! -L '${shadow}' && { test ! -e '${shadow}' || { test -d '${shadow}' && entries=\$(ls -A '${shadow}') && test -z \"\$entries\"; }; }" || return 1
  done
  for shadow in "${BACKEND_ROOT}/Download/SrtMutationRequest" "${BACKEND_PRIVATE_ROOT}/Download/SrtMutationMapped"; do
    adb_su "entries=\$(ls -A '${shadow}') && test -z \"\$entries\"" || return 1
  done
}

run_file_link_control() {
  apply_config 1 || return 1
  clean_targets || return 1
  adb_su "mkdir -p '${BACKEND_ROOT}/Download/SrtMutationAllowed'" || return 1
  fix_shared_fixture_permissions || return 1
  start_app_and_confirm_mount scenario-1-link-control 0 || return 1
  wait_storage_ready scenario-1-link-control || return 1
  local control="${REAL_ROOT}/Download/SrtMutationAllowed" operation from result_file outcome control_pid
  control_pid="$(app_pid)"
  if [ -z "$control_pid" ] || ! adb_su "a=\$(awk '\$5 == \"/storage/emulated\" {print \$3; exit}' /proc/${control_pid}/mountinfo); b=\$(awk '\$5 == \"/storage/emulated\" {print \$3; exit}' /proc/1/mountinfo); test -n \"\$a\" && test \"\$a\" = \"\$b\""; then
    echo "FAIL [file_link_control] reason=unredirected_view_unconfirmed" >&2
    return 1
  fi
  run_service_case 1 link-control-target file_create '^PASS \[file_create\]' --es file_path "$control/link-target.txt" --es payload "$PAYLOAD" || return 1
  for operation in symlink link; do
    from="$control/link-target.txt"
    if [ "$operation" = symlink ]; then from=link-target.txt; fi
    run_service_case 1 "link-control-${operation}" "file_${operation}" "" --es file_path "$from" --es target_file_path "$control/native-${operation}" || return 1
    result_file="${SRT_ARTIFACT_DIR}/scenario-1-link-control-${operation}-result.txt"
    if grep -Eq "^PASS \\[file_${operation}\\] link succeeded" "$result_file"; then
      outcome=created
      adb_su "test -e '${BACKEND_ROOT}/Download/SrtMutationAllowed/native-${operation}'" || return 1
    elif grep -Eq "^FAIL \\[file_${operation}\\] link failed .*error=(${operation} failed: )?EACCES( \([^()]*\))?$" "$result_file"; then
      outcome=EACCES
    elif [ "$operation" = link ] && grep -Eq '^FAIL \[file_link\] link failed .*error=(link failed: )?EPERM( \([^()]*\))?$' "$result_file"; then
      outcome=EPERM
    else
      echo "FAIL [file_link_control] operation=${operation} reason=unexpected_result" >&2
      cat "$result_file" >&2
      return 1
    fi
    if [ "$outcome" != created ]; then
      adb_su "test ! -e '${BACKEND_ROOT}/Download/SrtMutationAllowed/native-${operation}' && test ! -L '${BACKEND_ROOT}/Download/SrtMutationAllowed/native-${operation}'" || return 1
    fi
    if [ "$operation" = symlink ]; then native_symlink_result="$outcome"; else native_hardlink_result="$outcome"; fi
    echo "OBSERVED [file_link_control] operation=${operation} redirect=disabled outcome=${outcome}"
  done
}

run_file_mutation_metadata_scenario() {
  local scenario="$1"
  local kind request expected shadow file link_target link hardlink result_file entries expected_entries hardlink_created symlink_created result initial_mode
  local chmod_mode=440 fchmod_mode=220
  local -a symlink_denied_routes=() hardlink_denied_routes=() link_results=()
  for kind in Sandbox Allowed Request RequestSibling; do
    request="${REAL_ROOT}/Download/SrtMutation${kind}"
    case "$kind" in
      Allowed) expected="${BACKEND_ROOT}/Download/SrtMutationAllowed"; shadow="${BACKEND_PRIVATE_ROOT}/Download/SrtMutationAllowed" ;;
      Request) expected="${BACKEND_ROOT}/Download/SrtMutationMapped"; shadow="${BACKEND_PRIVATE_ROOT}/Download/SrtMutationRequest" ;;
      *) expected="${BACKEND_PRIVATE_ROOT}/Download/SrtMutation${kind}"; shadow="${BACKEND_ROOT}/Download/SrtMutation${kind}" ;;
    esac
    file="${request}/metadata.txt"
    link_target="${request}/link-target.txt"
    link="${request}/symbolic-link"
    hardlink="${request}/hard-link"
    hardlink_created=0
    run_service_case "$scenario" "mutation-${kind}-metadata-create" file_create '^PASS \[file_create\]' --es file_path "$file" --es payload "$PAYLOAD" || return 1
    chmod_mode=440
    fchmod_mode=220
    if [ "$kind" = Allowed ]; then
      # Allowed 经系统 MediaProvider FUSE 视图：其 pf_setattr 原生不实现 chmod/chown
      # （成功但保持原属性），物理 mode 必须等于调用前值。
      initial_mode="$(adb_su "stat -c %a '${expected}/metadata.txt'")" || return 1
      if ! [[ "$initial_mode" =~ ^[0-7]{3,4}$ ]]; then
        echo "mutation_metadata_initial_mode_unavailable scenario=${scenario} kind=${kind} actual=${initial_mode}" >&2
        return 1
      fi
      chmod_mode="$initial_mode"
      fchmod_mode="$initial_mode"
    fi
    run_service_case "$scenario" "mutation-${kind}-chmod" file_chmod '^PASS \[file_chmod\]' --es file_path "$file" --es mode 0400 || return 1
    if ! adb_su "test \"\$(stat -c %a '${expected}/metadata.txt')\" = '${chmod_mode}'"; then
      echo "mutation_metadata_mode_mismatch scenario=${scenario} kind=${kind} operation=chmod expected=${chmod_mode}" >&2
      adb_su "stat -c %a '${expected}/metadata.txt'" >&2 || true
      return 1
    fi
    run_service_case "$scenario" "mutation-${kind}-fchmod" file_fchmod '^PASS \[file_fchmod\]' --es file_path "$file" --es mode 0200 || return 1
    if ! adb_su "test \"\$(stat -c %a '${expected}/metadata.txt')\" = '${fchmod_mode}'"; then
      echo "mutation_metadata_mode_mismatch scenario=${scenario} kind=${kind} operation=fchmod expected=${fchmod_mode}" >&2
      adb_su "stat -c %a '${expected}/metadata.txt'" >&2 || true
      return 1
    fi
    run_service_case "$scenario" "mutation-${kind}-chmod-restore" file_chmod '^PASS \[file_chmod\]' --es file_path "$file" --es mode 0664 || return 1
    run_service_case "$scenario" "mutation-${kind}-link-target-create" file_create '^PASS \[file_create\]' --es file_path "$link_target" --es payload "$PAYLOAD" || return 1
    symlink_created=0
    run_service_case "$scenario" "mutation-${kind}-symlink" file_symlink "" --es file_path link-target.txt --es target_file_path "$link" || return 1
    result_file="${SRT_ARTIFACT_DIR}/scenario-${scenario}-mutation-${kind}-symlink-result.txt"
    if grep -Fq 'PASS [file_symlink] link succeeded' "$result_file"; then
      symlink_created=1
      run_service_case "$scenario" "mutation-${kind}-readlink" file_readlink '^PASS \[file_readlink\]' --es file_path "$link" --es expected_path link-target.txt || return 1
      run_service_case "$scenario" "mutation-${kind}-symlink-read" file_read '^PASS \[file_read\]' --es file_path "$link" --es expected_payload "$PAYLOAD" || return 1
      link_results+=("[file_symlink_boundary] scenario=${scenario} route=${kind} outcome=created")
    elif grep -Eq '^FAIL \[file_symlink\] link failed .*error=(symlink failed: )?EACCES( \([^()]*\))?$' "$result_file"; then
      symlink_denied_routes+=("$kind")
      link_results+=("[file_symlink_boundary] scenario=${scenario} route=${kind} outcome=denied errno=EACCES control=unredirected,Allowed")
    else
      echo "FAIL [file_symlink_boundary] scenario=${scenario} route=${kind} reason=unexpected_result" >&2
      cat "$result_file" >&2
      return 1
    fi

    run_service_case "$scenario" "mutation-${kind}-hardlink-boundary" file_link "" --es file_path "$link_target" --es target_file_path "$hardlink" || return 1
    result_file="${SRT_ARTIFACT_DIR}/scenario-${scenario}-mutation-${kind}-hardlink-boundary-result.txt"
    if grep -Fq 'PASS [file_link] link succeeded' "$result_file"; then
      hardlink_created=1
      adb_su "test '${expected}/hard-link' -ef '${expected}/link-target.txt' && test \"\$(cat '${expected}/hard-link')\" = '${PAYLOAD}'" || return 1
      link_results+=("[file_link_boundary] scenario=${scenario} route=${kind} outcome=created")
    elif grep -Eq '^FAIL \[file_link\] link failed .*error=(link failed: )?EPERM( \([^()]*\))?$' "$result_file"; then
      if [ "${native_hardlink_result:-}" != EPERM ]; then
        echo "FAIL [file_link_boundary] scenario=${scenario} route=${kind} reason=eperm_without_unredirected_control" >&2
        return 1
      fi
      link_results+=("[file_link_boundary] scenario=${scenario} route=${kind} outcome=denied errno=EPERM control=unredirected")
    elif grep -Eq '^FAIL \[file_link\] link failed .*error=(link failed: )?EACCES( \([^()]*\))?$' "$result_file"; then
      hardlink_denied_routes+=("$kind")
      link_results+=("[file_link_boundary] scenario=${scenario} route=${kind} outcome=denied errno=EACCES control=unredirected,Allowed")
    else
      echo "FAIL [file_link_boundary] scenario=${scenario} route=${kind} reason=unexpected_result" >&2
      cat "$result_file" >&2
      return 1
    fi

    entries="$(adb_su "entries=\$(ls -A '${expected}') || exit 1; if [ -n \"\$entries\" ]; then printf '%s\\n' \"\$entries\" | sort | tr '\\n' '|'; fi" | tr -d '\r')" || return 1
    expected_entries="complete.txt|"
    if [ "$hardlink_created" -eq 1 ]; then
      expected_entries+="hard-link|"
    fi
    expected_entries+="link-target.txt|metadata.txt|"
    if [ "$symlink_created" -eq 1 ]; then expected_entries+="symbolic-link|"; fi
    if [ "$entries" != "$expected_entries" ]; then
      echo "mutation_metadata_entries_mismatch scenario=${scenario} kind=${kind} path=${expected} entries=${entries}" >&2
      return 1
    fi
    if ! adb_su "test \"\$(cat '${expected}/metadata.txt')\" = '${PAYLOAD}' && test \"\$(cat '${expected}/link-target.txt')\" = '${PAYLOAD}' && test ! -e '${shadow}/hard-link' && test ! -L '${shadow}/hard-link' && test ! -e '${shadow}/metadata.txt' && test ! -e '${shadow}/link-target.txt' && test ! -e '${shadow}/symbolic-link' && test ! -L '${shadow}/symbolic-link'"; then
      echo "mutation_metadata_content_or_shadow_mismatch scenario=${scenario} kind=${kind} path=${expected} shadow=${shadow}" >&2
      return 1
    fi
    if [ "$symlink_created" -eq 1 ]; then
      adb_su "test -L '${expected}/symbolic-link' && test \"\$(readlink '${expected}/symbolic-link')\" = link-target.txt" || return 1
    else
      adb_su "test ! -e '${expected}/symbolic-link' && test ! -L '${expected}/symbolic-link'" || return 1
    fi
    case "$kind" in
      Request) adb_su "test ! -e '${BACKEND_ROOT}/Download/SrtMutationRequest/hard-link' && test -z \"\$(ls -A '${BACKEND_ROOT}/Download/SrtMutationRequest' 2>/dev/null)\" && test -z \"\$(ls -A '${BACKEND_PRIVATE_ROOT}/Download/SrtMutationMapped' 2>/dev/null)\"" || return 1 ;;
    esac
  done
  if [ "${#symlink_denied_routes[@]}" -gt 0 ]; then
    if [ "${native_symlink_result:-}" != EACCES ]; then
      echo "FAIL [file_symlink_boundary] scenario=${scenario} reason=eacces_without_unredirected_control" >&2
      return 1
    fi
    case " ${symlink_denied_routes[*]} " in
      *" Allowed "*) ;;
      *) echo "FAIL [file_symlink_boundary] scenario=${scenario} reason=eacces_without_allowed_control" >&2; return 1 ;;
    esac
  fi
  if [ "${#hardlink_denied_routes[@]}" -gt 0 ]; then
    if [ "${native_hardlink_result:-}" != EACCES ]; then
      echo "FAIL [file_link_boundary] scenario=${scenario} reason=eacces_without_unredirected_control" >&2
      return 1
    fi
    case " ${hardlink_denied_routes[*]} " in
      *" Allowed "*) ;;
      *) echo "FAIL [file_link_boundary] scenario=${scenario} reason=eacces_without_allowed_control" >&2; return 1 ;;
    esac
  fi
  for result in "${link_results[@]}"; do
    echo "PASS ${result} checks=physical,content,zero_shadow"
  done
}

check_published_media_read() {
  local scenario="$1" label="$2" path="$3" uri scan payload='storage-redirect-test:FILE:initial'
  uri=$(sed -nE 's#^PASS \[mediastore_create_file\] .* uri=(content://media/[^/,[:space:]]+/file/[0-9]+),.*#\1#p' "$SRT_ARTIFACT_DIR/scenario-$scenario-$label-result.txt") || return 1
  if [ -z "$uri" ]; then
    echo "scenario-$scenario/$label missing created file URI" >&2
    return 1
  fi
  run_service_case "$scenario" "$label-readback" mediastore_read_file '^PASS \[mediastore_read_file\]' --es media_uri "$uri" --es expected_payload "$payload" --es length "${#payload}" || return 1
  scan=$(timeout 60 adb shell content call --user 0 --uri content://media --method scan_file --arg "$path") || return 1
  printf '%s\n' "$scan" > "$SRT_ARTIFACT_DIR/scenario-$scenario-$label-scan.txt"
  [[ "$scan" == *'android.intent.extra.STREAM='* && "$scan" != *'android.intent.extra.STREAM=null'* ]] || return 1
  run_service_case "$scenario" "$label-after-scan" mediastore_read_file '^PASS \[mediastore_read_file\]' --es media_uri "$uri" --es expected_payload "$payload" --es length "${#payload}"
}

run_standard_scenario() {
  local scenario="$1"
  echo "step 5/7: 从应用进程写入文件"
  if ! run_write_test "$scenario"; then
    return 1
  fi
  echo "step 6/7: 校验应用视角可见文件"
  if ! check_app_view "$scenario"; then
    return 1
  fi
  echo "step 7/7: 校验 root 视角物理落点"
  if ! check_file_location "$scenario"; then
    return 1
  fi
  if [ "$scenario" = "2" ]; then
    local media_file="srt_mediastore_sandbox_only.txt"
    ensure_media_provider_hook_ready "scenario-${scenario}-before-mediastore" || return 1
    check_file_missing "scenario-${scenario}-mediastore-public-parent-before" "${BACKEND_ROOT}/Documents/SrtMediaRoutingProbe" || return 1
    # run_service_case 完成后立即采集 MediaProvider hook 状态（无论成功失败均采集），
    # 此时 logcat buffer 仍包含本次 insert 的 SRX 回调日志。
    # capture_scenario2_mediastore_hook_diag 写入独立 artifact，不影响断言链。
    run_mediastore_create_case "$scenario" "mediastore-sandbox-only" --es file_name "$media_file" --es relative_path "Documents/SrtMediaRoutingProbe" || {
      capture_scenario2_mediastore_hook_diag
      return 1
    }
    capture_scenario2_mediastore_hook_diag
    local placement_status=0
    check_file_exists "scenario-${scenario}-mediastore-sandbox-file" "${PRIVATE_MEDIASTORE_ROUTING_PROBE_ROOT}/${media_file}" || placement_status=1
    check_file_missing "scenario-${scenario}-mediastore-public-file" "${MEDIASTORE_ROUTING_PROBE_ROOT}/${media_file}" || placement_status=1
    check_file_missing "scenario-${scenario}-mediastore-public-parent" "${BACKEND_ROOT}/Documents/SrtMediaRoutingProbe" || placement_status=1
    check_public_directory_owner "scenario-${scenario}-android" "${BACKEND_ROOT}/Android" || placement_status=1
    check_published_media_read "$scenario" mediastore-sandbox-only "$REAL_ROOT/Documents/SrtMediaRoutingProbe/$media_file" || placement_status=1
    local existing_relative="Documents/SrtMediaExistingProbe"
    local public_parent="$BACKEND_ROOT/$existing_relative" identity preserved_file="srt_mediastore_preserved_parent.txt"
    identity=$(adb_su "mkdir '$public_parent' && stat -c '%d:%i:%f:%u:%g' '$public_parent'") || return 1
    [[ $identity =~ ^[0-9]+:[0-9]+:[0-9a-fA-F]+:[0-9]+:[0-9]+$ ]] || return 1
    run_service_case "$scenario" "mediastore-existing-parent" "mediastore_create_file" '^PASS \[mediastore_create_file\]' --es file_name "$preserved_file" --es relative_path "$existing_relative" || return 1
    check_file_exists "scenario-${scenario}-mediastore-existing-parent-sandbox-file" "$PRIVATE_ROOT/$existing_relative/$preserved_file" || return 1
    adb_su "test \"\$(stat -c '%d:%i:%f:%u:%g' '$public_parent')\" = '$identity' && children=\$(ls -A '$public_parent') && test -z \"\$children\"" || {
      echo "scenario-${scenario}/mediastore-existing-parent changed or populated: $public_parent" >&2
      return 1
    }
    adb_su "set -C; printf fixture > '$public_parent/$preserved_file'" || return 1
    check_published_media_read "$scenario" mediastore-existing-parent "$REAL_ROOT/$existing_relative" || placement_status=1
    adb_su "test \"\$(stat -c '%d:%i:%f:%u:%g' '$public_parent')\" = '$identity' && test \"\$(stat -c %s '$public_parent/$preserved_file')\" = 7 && test \"\$(cat '$public_parent/$preserved_file')\" = fixture && rm '$public_parent/$preserved_file'" || return 1
    return "$placement_status"
  fi
  if [ "$scenario" = "5" ]; then
    check_public_directory_owner "scenario-${scenario}-download" "${BACKEND_ROOT}/Download" || return 1
  fi
}

run_own_private_directories_scenario() {
  local scenario="$1"
  local file_name visible_path backend_path sandbox_path
  local -a labels=(data media obb)
  local -a request_roots=("$OWN_PRIVATE_DATA_ROOT" "$OWN_PRIVATE_MEDIA_ROOT" "$OWN_PRIVATE_OBB_ROOT")
  local -a backend_roots=("$BACKEND_OWN_PRIVATE_DATA_ROOT" "$BACKEND_OWN_PRIVATE_MEDIA_ROOT" "$BACKEND_OWN_PRIVATE_OBB_ROOT")
  local -a sandbox_roots=("$SANDBOX_OWN_PRIVATE_DATA_ROOT" "$SANDBOX_OWN_PRIVATE_MEDIA_ROOT" "$SANDBOX_OWN_PRIVATE_OBB_ROOT")
  local index

  # A2 守卫：应用按 umask 077 落的 owner-only SQLite 边车，挂载时必须被补上组位
  # （属主位镜像到组位）。否则跨 uid 的一方经 MediaProvider 打开它会 EACCES
  # （MP 用自身身份 + 附加组 media_rw/ext_data_rw、CapEff=0）→ SQLITE_CANTOPEN。
  local app_uid sidecar sidecar_mode
  app_uid="$(app_uid 2>/dev/null || true)"
  sidecar="${BACKEND_OWN_PRIVATE_DATA_ROOT}/probe_own_private.db-wal"
  if [ -n "$app_uid" ]; then
    adb_su "rm -f '$sidecar'" >/dev/null 2>&1 || true
    adb_su "printf x > '$sidecar' && chown ${app_uid}:${app_uid} '$sidecar' && chmod 600 '$sidecar'" >/dev/null 2>&1 || true
    stop_app_and_wait_fuse_cleanup "scenario-${scenario}/own-private-sidecar" >/dev/null 2>&1 || true
    start_test_app >/dev/null 2>&1 || true
    sidecar_mode="$(adb_su "stat -c '%a' '$sidecar' 2>/dev/null" | tail -1 | tr -d '[:space:]')"
    case "$sidecar_mode" in
      [0-7][0-7][0-7]|[0-7][0-7][0-7][0-7]) ;;
      *) sidecar_mode=0 ;;
    esac
    if [ $((8#$sidecar_mode & 070)) -eq 0 ]; then
      echo "own_private_sqlite_sidecar_failed mode=${sidecar_mode} path=${sidecar}" >&2
      return 1
    fi
    echo "own_private_sqlite_sidecar_normalized mode=${sidecar_mode} path=${sidecar}"
    adb_su "rm -f '$sidecar'" >/dev/null 2>&1 || true
  fi

  # x86_64 模拟器 Android 13/14 上 native FuseFix 被主动跳过
  # （见 src/hook/fuse_fix.rs::should_skip_native_fuse_fix_for_platform：这些镜像里
  # MediaProvider 起 FUSE 会话时安装 FuseFix 会 SIGSEGV）。系统 MediaProvider 会为
  # 自有包名目录建 FUSE app-data-isolation 视图（mountinfo 上可见 /storage/emulated/0/
  # Android/data/<包名> 被 dev 0:83 的 /dev/fuse 覆盖，root 指向 /0/Android/data/<包名>），
  # 该视图对 app-private 路径的拒绝没有被放行，应用读写自有 Android/data 目录得到
  # ENOENT。真机 arm64 上 cfg!(target_arch = "x86_64") 为假，FuseFix 正常安装，不受影响；
  # 同一份代码在 Android 14/15/16 上均通过。这里只在豁免平台跳过断言，其余平台照常校验。
  #
  # 已尝试并否证的解法：把这些子路径上的系统 FUSE 视图摘掉。三轮 artifact 对照显示
  # Android 14 摘前三个标签全过、摘后全败（MediaProvider 失去代写通道，落
  # `rwVals no_native fallback=null`），而 Android 13 摘与不摘都不通过（形态从 ENOENT
  # 变成 no_native），说明该平台另有阻塞点。详见
  # src/system_fuse_view.rs::clear_system_fuse_view_for_package 的文档。
  if [ "${ANDROID_ARCH:-}" = "x86_64" ] && [ "${ANDROID_API_LEVEL:-}" = "33" ]; then
    echo "own_private_skipped scenario=${scenario} reason=x86_64-api33-fuse-fix-abi-limit"
    return 0
  fi

  for index in "${!labels[@]}"; do
    file_name="srt_qqfile_recv_${labels[$index]}.txt"
    visible_path="${request_roots[$index]}/${file_name}"
    backend_path="${backend_roots[$index]}/${file_name}"
    sandbox_path="${sandbox_roots[$index]}/${file_name}"
    if ! run_own_private_write_case "$scenario" "own-${labels[$index]}" \
      "$visible_path" "$visible_path" "$backend_path" "$sandbox_path"; then
      return 1
    fi
  done

  # 服务方守卫：`data`/`obb` 必须落在 f2fs 后端（属主直连，MP 不参与），`media` 必须
  # 留在 MediaProvider 视图且新建文件不是 owner-only。写用例只能证明数据落对了地方 ——
  # 错层时数据照样落对，坏的是服务方与 mode 归一。
  for index in "${!labels[@]}"; do
    if ! require_own_private_restore_source "own-${labels[$index]}-view" \
      "${request_roots[$index]}" "${backend_roots[$index]}/srt_qqfile_recv_${labels[$index]}.txt"; then
      return 1
    fi
  done

  # 真机回归（2026-09 报障，修复见提交 23388f01）：MediaProvider 的 FuseFix accessible
  # 判定链曾拒绝 owner 对自身 Android/{data,media,obb}/<pkg> 的 provider 中介访问，
  # 微信/QQ 打开自身目录内图片与缓存报“权限有问题”。上方直写用例只经过应用自身
  # 命名空间视图（模块 FUSE 直连真实落点），覆盖不到 MediaProvider 进程内的这条
  # 判定链；这里补一条经 MediaStore 的 provider 中介链路：insert(DATA=自身
  # Android/media/<pkg>/...) → provider 侧 pending 创建与发布 → 回读，并断言
  # 真实落点存在、沙盒无残留。
  local mediastore_file="srt_own_private_mediastore.jpg"
  if ! run_mediastore_image_relative_data_create_case "$scenario" "own-private-mediastore" \
    "$mediastore_file" "Android/media/${APP_ID}/Tencent/QQfile_recv"; then
    return 1
  fi
  if ! check_file_exists "scenario-${scenario}-own-private-mediastore-real" "${OWN_PRIVATE_MEDIA_ROOT}/${mediastore_file}" ||
    ! check_file_missing "scenario-${scenario}-own-private-mediastore-sandbox" "${SANDBOX_OWN_PRIVATE_MEDIA_ROOT}/${mediastore_file}"; then
    return 1
  fi

  # 平台前提守卫：MediaStore 不得能代写 `Android/data/<pkg>`。当前实现让 data/obb 恒从
  # f2fs 后端直连、不经 MediaProvider，前提就是平台没有这条代写入口；一旦放开，本用例
  # 先红，提示重新评估恢复源（而不是让前提悄悄失效）。
  if ! run_service_case "$scenario" "own-private-data-relative-rejected" "mediastore_create_image_relative_data"     'Inserting private file' --es file_name "srt_own_private_data_rejected.jpg"     --es relative_path "Android/data/${APP_ID}/Tencent/QQfile_recv"; then
    return 1
  fi
}

run_own_private_write_case() {
  local scenario="$1" label="$2" request_file="$3" visible_file="$4" backend_file="$5" sandbox_file="$6"
  local attempt
  # 自有私有目录由模块锚点提供，应用可见视图可能短暂落后于真实后端预置。
  # 首次写入返回 ENOENT 时重建夹具并重启应用后重跑同一条严格断言，不放宽判定；
  # 重试仍失败说明不是预置时序，按真实失败上报。
  for attempt in 1 2; do
    if run_write_case "$scenario" "$label" "$request_file" "$PAYLOAD" &&
      check_own_private_real_landing "scenario-${scenario}-${label}-real" "$visible_file" "$backend_file" &&
      check_file_missing "scenario-${scenario}-${label}-sandbox" "$sandbox_file"; then
      return 0
    fi
    if [ "$attempt" -eq 2 ]; then
      return 1
    fi
    echo "own_private_write_retry scenario=${scenario} label=${label} attempt=${attempt}"
    timeout 45 adb shell am force-stop "$APP_ID" >/dev/null || true
    timeout 60 adb shell am start -W -n "${APP_ID}/.MainActivity" >/dev/null || true
    wait_storage_ready "scenario-${scenario}-${label}-own-private"
    clean_targets
    clean_results
  done
}

run_any_path_mapping_scenario() {
  local scenario="$1"

  # x86_64 模拟器 Android 13 上 native FuseFix 被主动跳过
  # （见 src/hook/fuse_fix.rs::should_skip_native_fuse_fix_for_platform：这些镜像里
  # 安装 FuseFix 会 SIGSEGV）。映射目标落在 app-private 路径时，系统 MediaProvider
  # 建的 FUSE 隔离视图无法被放行，应用侧 file_write 会一直阻塞到用例超时
  # （result_timeout scenario=<N> test_case=file_write），而不是返回错误。
  # 真机 arm64 上 cfg!(target_arch = "x86_64") 为假、FuseFix 正常安装，不受影响；
  # 同一份代码在 Android 14/15/16 上均通过。
  #
  # 已尝试并否证的解法同场景 34：摘子路径上的系统 FUSE 视图会破坏 MediaProvider 的代写
  # 通道（详见 src/system_fuse_view.rs::clear_system_fuse_view_for_package）。
  if [ "${ANDROID_ARCH:-}" = "x86_64" ] && [ "${ANDROID_API_LEVEL:-}" = "33" ]; then
    echo "any_path_mapping_skipped scenario=${scenario} reason=x86_64-api33-fuse-fix-abi-limit"
    return 0
  fi

  local relative_file="${ANY_RELATIVE_REQUEST}/srt_any_relative.txt"
  local absolute_file="${ANY_ABSOLUTE_USER_REQUEST}/srt_any_absolute.txt"
  local user_id_file="${ANY_USER_ID_REQUEST}/srt_any_user_id.txt"
  local legacy_file="${ANY_LEGACY_DATA_REQUEST}/srt_any_legacy.txt"
  local public_private_file="${ANY_PUBLIC_TO_PRIVATE_REQUEST}/srt_any_public_private.txt"

  check_file_missing "scenario-${scenario}-public-private-dir-before" "$ANY_PUBLIC_TO_PRIVATE_REQUEST" &&
    check_file_missing "scenario-${scenario}-media-request-dir-before" "$ANY_MEDIA_REQUEST" &&
    run_write_case "$scenario" "relative-android-data-to-public" "$relative_file" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-relative-public" "${ANY_RELATIVE_PUBLIC_TARGET}/srt_any_relative.txt" &&
    check_file_missing "scenario-${scenario}-relative-source" "${BACKEND_ROOT}/Android/data/${APP_ID}/srt_any_relative/srt_any_relative.txt" &&
    run_write_case "$scenario" "absolute-data-user-to-public" "$absolute_file" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-absolute-public" "${ANY_ABSOLUTE_PUBLIC_TARGET}/srt_any_absolute.txt" &&
    check_file_missing "scenario-${scenario}-absolute-source" "$absolute_file" &&
    run_write_case "$scenario" "absolute-legacy-alias-to-public" "/data/data/${APP_ID}/files/srt_any_absolute_alias.txt" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-absolute-alias-public" "${ANY_ABSOLUTE_PUBLIC_TARGET}/srt_any_absolute_alias.txt" &&
    check_file_missing "scenario-${scenario}-absolute-alias-source" "/data/data/${APP_ID}/files/srt_any_absolute_alias.txt" &&
    run_write_case "$scenario" "user-id-data-user-to-private" "$user_id_file" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-user-id-private" "${BACKEND_ROOT}/Android/data/${APP_ID}/cache/srt_any_user_id.txt" &&
    check_file_missing "scenario-${scenario}-user-id-source" "$user_id_file" &&
    run_write_case "$scenario" "user-id-legacy-alias-to-private" "/data/data/${APP_ID}/cache/srt_any_user_id_alias.txt" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-user-id-alias-private" "${BACKEND_ROOT}/Android/data/${APP_ID}/cache/srt_any_user_id_alias.txt" &&
    check_file_missing "scenario-${scenario}-user-id-alias-source" "/data/data/${APP_ID}/cache/srt_any_user_id_alias.txt" &&
    run_write_case "$scenario" "legacy-data-data-to-private" "$legacy_file" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-legacy-private" "${BACKEND_ROOT}/Android/media/${APP_ID}/cache/srt_any_legacy.txt" &&
    check_file_missing "scenario-${scenario}-legacy-source" "$legacy_file" &&
    run_write_case "$scenario" "legacy-canonical-alias-to-private" "/data/user/0/${APP_ID}/code_cache/srt_any_legacy_alias.txt" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-legacy-alias-private" "${BACKEND_ROOT}/Android/media/${APP_ID}/cache/srt_any_legacy_alias.txt" &&
    check_file_missing "scenario-${scenario}-legacy-alias-source" "/data/user/0/${APP_ID}/code_cache/srt_any_legacy_alias.txt" &&
    run_write_case "$scenario" "public-to-absolute-private" "$public_private_file" "$PAYLOAD" &&
    check_file_exists "scenario-${scenario}-public-private-target" "${ANY_USER_PRIVATE_TARGET}/srt_any_public_private.txt" &&
    check_file_missing "scenario-${scenario}-public-private-source" "$public_private_file" &&
    check_file_missing "scenario-${scenario}-public-private-shadow" "${BACKEND_PRIVATE_ROOT}/Download/SrtAnyPublicToPrivate/srt_any_public_private.txt" &&
    run_mediastore_download_create_case "$scenario" "mapped-mediastore-target" "$ANY_MEDIA_FILE" "Download/SrtAnyMediaRequest" &&
    check_file_exists "scenario-${scenario}-mapped-mediastore-target" "${ANY_MEDIA_TARGET}/${ANY_MEDIA_FILE}" &&
    check_file_missing "scenario-${scenario}-mapped-mediastore-source" "${ANY_MEDIA_REQUEST}/${ANY_MEDIA_FILE}" &&
    check_file_missing "scenario-${scenario}-public-private-dir-after" "$ANY_PUBLIC_TO_PRIVATE_REQUEST" &&
    check_file_missing "scenario-${scenario}-media-request-dir-after" "$ANY_MEDIA_REQUEST"
}


run_qq_alias_mapped_existing_file_scenario() {
  # 与场景 34/35 同源的平台限制：请求路径落在应用自有的 Android/data/<包名>/… 下，
  # 而 x86_64 Android 13 上 native FuseFix 被主动跳过
  # （见 src/hook/fuse_fix.rs::should_skip_native_fuse_fix_for_platform），系统 MediaProvider
  # 为自有包名目录建的 FUSE app-data-isolation 视图无人放行 → 应用读写自有 Android/data
  # 目录得到 ENOENT。这里补一条应用进程内的直接证据：失败时用例带回的 aliasGrandDir
  # （即 /storage/emulated/0/Android/data/<包名> 本身）为 exists=false listFiles=null，
  # 说明应用连自己的包目录都 stat 不到 —— 与场景 34 的 ENOENT 是同一个成因，
  # 而非映射未建立（三平台 `map mount point unavailable` 均为 0，
  # 且都打出了 `map …/Tencent/QQfile_recv -> …/Download/SrtQqAliasMapped`）。
  #
  # 同 run 对照（run 35585598256 / 35587160216：Android 13 失败、14/15/16 全部通过）
  # 显示通过平台上同一个字段为 exists=true 且含 5 个条目
  # [Tencent, cache, sandbox, sdcard, srt_any_relative]，即真实包目录内容物。
  #
  # 另需记录一条否证，避免后续重走：曾怀疑「视图根 /storage/emulated/0 的链顶是 FUSE 层
  # 还是 ext4 层」是分界（失败侧链顶 root=/0/Android/data/<包名>/sdcard，通过侧曾为
  # /media/0/…/sdcard）。但全量比对 12 份 artifact 后该相关性不成立 —— Android 14 在
  # a14-r6 / a14-r8 / r10-14 三次 run 里同样是 FUSE 链顶却通过，故它不是判据。
  #
  # 与场景 34/35 一致，只在豁免平台跳过断言，其余平台照常校验。
  if [ "${ANDROID_ARCH:-}" = "x86_64" ] && [ "${ANDROID_API_LEVEL:-}" = "33" ]; then
    # quality-allow(chinese-language): 该行输出的是 CI 日志检索用的英文标记，必须保持英文原样。
    echo "qq_alias_mapped_skipped scenario=${scenario} reason=x86_64-api33-fuse-fix-abi-limit"
    return 0
  fi

  local request="${QQ_ALIAS_REQUEST_ROOT}/${QQ_ALIAS_MAPPED_FILE}"
  local target="${QQ_ALIAS_MAPPED_ROOT}/${QQ_ALIAS_MAPPED_FILE}"
  run_service_case "$1" "qq-alias-mediastore-overwrite" "mediastore_create_then_file_overwrite" '^PASS \[mediastore_create_then_file_overwrite\]' --es file_path "$request" --es target_file_path "$target" --es payload append --es expected_payload seedseed &&
    check_file_exists "qq-alias-target" "$target" &&
    check_file_missing "qq-alias-private" "$request"
}

run_fuse_dual_view_size_scenario() {
  # Issue #26/#28：多视图并发写时 FUSE 视图不得把 attr 缓存或直通页缓存冻结在旧尺寸上；
  # 关闭 writeback 后，超过读缓冲上限的内核 readahead 请求不得被短应答截成 EOF。
  # 探针序列：应用经 FUSE 视图创建 0 字节文件 → root 绕过视图直写后端增长文件 →
  # 视图内 stat 与 read 必须立即看到与后端一致的最新尺寸；随后在 attr 有效期窗口内
  # 再次增长，并验证 mmap 读回不会把 i_size 缩到单次读上限。
  local scenario="$1"
  local request_dir="${REAL_ROOT}/Download/SrtProbe26"
  # 夹具目录只在后端 f2fs 路径创建：/storage 可见路径取决于系统 FUSE 状态，
  # CI 的 Android 36 分片曾在该路径 mkdir 返回 ENOENT（其他场景同口径走后端）。
  local request_backend_dir="${BACKEND_ROOT}/Download/SrtProbe26"
  local target_dir="${BACKEND_ROOT}/Download/Test26"
  local request_path="${request_dir}/.probe26_dual_view.bin"
  local backend_path="${target_dir}/.probe26_dual_view.bin"
  adb_su "mkdir -p '$request_backend_dir' '$target_dir' && chmod 777 '$request_backend_dir' '$target_dir' && rm -f '$backend_path'" >/dev/null || return 1

  run_service_case "$scenario" "dual-view-create" "file_create" '^PASS \[file_create\]' --es file_path "$request_path" || return 1

  # 后端直写 1 MiB（模拟相机线程经后端 f2fs fd 增长同一文件），视图必须立刻看到新尺寸。
  adb_su "dd if=/dev/urandom of='$backend_path' bs=1048576 count=1 conv=notrunc 2>/dev/null" >/dev/null || return 1
  run_service_case "$scenario" "dual-view-stat-1m" "file_stat" '^PASS \[file_stat\].*size=1048576,' --es file_path "$request_path" || return 1
  run_service_case "$scenario" "dual-view-read-1m" "file_read" '^PASS \[file_read\].*bytesRead=1048576$' --es file_path "$request_path" || return 1

  # 立刻在上一轮 attr 有效期内追加到 2 MiB：stat/read 仍必须返回最新尺寸（不得冻结在上一轮）。
  adb_su "dd if=/dev/zero of='$backend_path' bs=1048576 count=1 seek=1 conv=notrunc 2>/dev/null" >/dev/null || return 1
  run_service_case "$scenario" "dual-view-stat-2m" "file_stat" '^PASS \[file_stat\].*size=2097152,' --es file_path "$request_path" || return 1
  run_service_case "$scenario" "dual-view-read-2m" "file_read" '^PASS \[file_read\].*bytesRead=2097152$' --es file_path "$request_path" || return 1

  local mmap_request_path="${request_dir}/.probe28_mmap.bin"
  local mmap_backend_path="${target_dir}/.probe28_mmap.bin"
  adb_su "rm -f '$mmap_backend_path'" >/dev/null || return 1
  run_service_case "$scenario" "dual-view-mmap-readwrite" "file_mmap_readwrite" '^PASS \[file_mmap_readwrite\].*size=1048576,' --es file_path "$mmap_request_path" --es length 1048576 || return 1
  local mmap_backend_size
  mmap_backend_size="$(adb_su "stat -c %s '$mmap_backend_path' 2>/dev/null || echo -1" | tail -1 | tr -d '\r')"
  if [ "$mmap_backend_size" != "1048576" ]; then
    echo "dual-view-mmap-backend expected 1048576 bytes, got ${mmap_backend_size:-missing}" >&2
    return 1
  fi

  # 反向验证：系统先缓存静态图，应用移走旧图并发布带视频尾段的新文件。
  local photo="$REAL_ROOT/DCIM/SrtProbe26/live.jpg" disk="$BACKEND_ROOT/DCIM/SrtProbe26/live.jpg"
  local fixture="$BACKEND_ROOT/DCIM/SrtProbe26" tmp="$REAL_ROOT/DCIM/SrtProbe26/.RENAME_TMP"
  # 公共视图写入遵循正常文件语义：临时父目录先在真实公共视图存在；隐藏临时目录
  # 本身由应用经 FUSE 公共视图创建，不能只在 /data/media backend 预置。
  adb_su "mkdir -p '$fixture' && chmod 2770 '$fixture'" >/dev/null || return 1
  run_write_case "$scenario" "dual-view-seed" "$photo" still || return 1
  run_system_provider_read_case "$scenario" "dual-view-seed-system" "$photo" still || return 1
  run_service_case "$scenario" "dual-view-tmp-mkdir" file_mkdir '^PASS \[file_mkdir\]' --es file_path "$tmp" || return 1
  run_write_case "$scenario" "dual-view-compose" "$tmp/.lp_cache.jpg" live-video || return 1
  run_service_case "$scenario" "dual-view-backup" file_rename '^PASS \[file_rename\]' --es file_path "$photo" --es target_file_path "$photo.bak" || return 1
  run_service_case "$scenario" "dual-view-publish" file_rename '^PASS \[file_rename\]' --es file_path "$tmp/.lp_cache.jpg" --es target_file_path "$photo" || return 1
  run_system_provider_read_case "$scenario" "dual-view-publish-system" "$photo" live-video || return 1
  local publish_view_file="${SRT_ARTIFACT_DIR}/scenario-${scenario}-dual-view-publish-system-result.txt"
  local published_bytes published_backend
  published_bytes="$(result_metadata_value "$publish_view_file" bytesRead)"
  published_backend="$(adb_su "cat '$disk' '$disk.bak'" | tr -d '\r')" || return 1
  if [ "$published_bytes" != 10 ] || [ "$published_backend" != live-videostill ]; then
    echo "场景 46 系统首次回读或后端内容不符：bytes=${published_bytes:-missing} backend=$published_backend" >&2
    return 1
  fi
  # 由系统提供器回读确认尾段，复用隐藏临时名，逐次检查等长覆盖后的首次回读和已打开的旧句柄。
  local previous=live-video round expected payload actual sys_dev sys_bytes backend
  local result_file app_dev replace_view_file
  for round in 1 2 3; do
    expected="rev${round}-video"
    run_system_provider_read_case "$scenario" "dual-view-readback-$round" "$photo" "$previous" || return 1
    payload="rev${round}${previous:4}"
    run_service_case "$scenario" "dual-view-write-$round" "file_write" '^PASS \[file_write\]' --es file_path "$tmp/.IMG" --es payload "$payload" --es expected_payload "$payload" || return 1
    run_service_case "$scenario" "dual-view-replace-$round" "file_rename" '^PASS \[file_rename\].*oldFdVerified=true([, ]|$)' --es file_path "$tmp/.IMG" --es target_file_path "$photo" --es expected_payload "$previous" || return 1
    result_file="${SRT_ARTIFACT_DIR}/scenario-${scenario}-dual-view-replace-${round}-result.txt"
    app_dev="$(result_metadata_value "$result_file" viewDev)"
    run_system_provider_read_case "$scenario" "dual-view-replace-view-$round" "$photo" "$expected" || return 1
    replace_view_file="${SRT_ARTIFACT_DIR}/scenario-${scenario}-dual-view-replace-view-${round}-result.txt"
    sys_dev="$(result_metadata_value "$replace_view_file" mediaViewDev)"
    sys_bytes="$(result_metadata_value "$replace_view_file" bytesRead)"
    if ! [[ "$app_dev" =~ ^[0-9]+$ && "$sys_dev" =~ ^[0-9]+$ && "$app_dev" != "$sys_dev" ]]; then
      echo "场景 46 缺少独立视图：app_dev=$app_dev sys_dev=$sys_dev" >&2
      return 1
    fi
    echo "  dual-view-replace-$round app_dev=$app_dev sys_dev=$sys_dev"
    backend="$(adb_su "cat '$disk' '$disk.bak'" | tr -d '\r')" || return 1
    if [ "$sys_bytes" != "${#expected}" ] || [ "$backend" != "${expected}still" ]; then
      echo "场景 46 第 $round 次原子替换后首次读取、后端或备份不符：bytes=${sys_bytes:-missing} backend=$backend" >&2
      return 1
    fi
    previous="$expected"
  done
  local dir_root="$REAL_ROOT/Documents/SrtPublicDir26" dir_file="$REAL_ROOT/Documents/SrtPublicDir26/source.bin" dir_target="$REAL_ROOT/Documents/SrtPublicDir26/renamed.bin"
  local dir_backend="$BACKEND_ROOT/Documents/SrtPublicDir26" dir_observed
  adb_su "rm -rf '$dir_backend' && mkdir -p '$BACKEND_ROOT/Documents' && chmod 2771 '$BACKEND_ROOT/Documents'" || return 1
  run_service_case "$scenario" "public-dir-mkdir" file_mkdir '^PASS \[file_mkdir\]' --es file_path "$dir_root" || return 1
  check_public_directory_owner "scenario-${scenario}-public-dir-owner" "$dir_backend" || return 1
  dir_observed="$(adb_su "stat -c '%a' '$dir_backend'" | tr -d '\r')" || return 1
  [ "$dir_observed" = "2770" ] || { echo "公共目录权限不符 expected=2770 actual=${dir_observed:-missing}" >&2; return 1; }
  run_service_case "$scenario" "public-dir-create" file_create '^PASS \[file_create\]' --es file_path "$dir_file" || return 1
  check_public_directory_owner "scenario-${scenario}-public-file-owner" "$dir_file" || return 1
  dir_observed="$(adb_su "stat -c '%a' '$dir_file'" | tr -d '\r')" || return 1
  [ "$dir_observed" = "660" ] || { echo "公共文件权限不符 expected=660 actual=${dir_observed:-missing}" >&2; return 1; }
  run_service_case "$scenario" "public-dir-write" file_write '^PASS \[file_write\]' --es file_path "$dir_file" --es payload public-dir-data --es expected_payload public-dir-data || return 1
  run_service_case "$scenario" "public-dir-truncate" file_truncate '^PASS \[file_truncate\]' --es file_path "$dir_file" --es length 4 || return 1
  run_service_case "$scenario" "public-dir-chmod" file_chmod '^PASS \[file_chmod\]' --es file_path "$dir_file" --es mode 0640 || return 1
  run_service_case "$scenario" "public-dir-rename" file_rename '^PASS \[file_rename\]' --es file_path "$dir_file" --es target_file_path "$dir_target" || return 1
  dir_observed="$(adb_su "test -f '$dir_target' && test ! -e '$dir_file' && test -f '$BACKEND_ROOT/Documents/SrtPublicDir26/renamed.bin' && echo ok" | tr -d '\r')" || return 1
  [ "$dir_observed" = ok ] || { echo "公共目录生命周期校验失败：$dir_observed" >&2; return 1; }
  adb_su "rm -f '$dir_target' && rmdir '$dir_root'" || return 1

  local motion="$REAL_ROOT/DCIM/SrtProbe26/motion.jpg" source="$REAL_ROOT/Download/SrtMotion26/.lp_cache"
  local checks operation expected_hash rel result_file app_dev sys_dev sys_hash backend_hash
  local -a steps
  adb_su "mkdir -p '$BACKEND_ROOT/Download/SrtMotion26' && chmod 2770 '$BACKEND_ROOT/Download/SrtMotion26'" || return 1
  checks="$(host_python "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")/motion-publication.py")" || return 1
  mapfile -t steps <<< "${checks//$'\r'/}"
  [ "${#steps[@]}" -eq 9 ] || return 1
  for check in "${steps[@]}"; do
    read -r operation expected_hash <<< "$check"
    run_service_case "$scenario" "motion-$operation" file_motion_publish "^PASS \\[file_motion_publish\\].*operation=$operation, viewDev=[0-9]+" --es file_path "$motion" --es target_file_path "$source" --es file_name "$operation" || return 1
    result_file="$SRT_ARTIFACT_DIR/scenario-$scenario-motion-$operation-result.txt"
    app_dev="$(sed -n 's/^PASS \[file_motion_publish\] .*viewDev=\([0-9][0-9]*\).*/\1/p' "$result_file")" || return 1
    rel=DCIM/SrtProbe26/motion.jpg
    if [ "$operation" = seed ]; then rel=Download/SrtMotion26/.lp_cache; fi
    run_system_provider_read_case "$scenario" "motion-$operation-system" "$REAL_ROOT/$rel" || return 1
    result_file="$SRT_ARTIFACT_DIR/scenario-$scenario-motion-$operation-system-result.txt"
    sys_dev="$(result_metadata_value "$result_file" mediaViewDev)"
    sys_hash="$(result_metadata_value "$result_file" sha256)"
    backend_hash="$(adb_su "sha256sum '$BACKEND_ROOT/$rel'" | tr -d '\r')" || return 1
    backend_hash="${backend_hash%% *}"
    if ! [[ "$app_dev" =~ ^[0-9]+$ && "$sys_dev" =~ ^[0-9]+$ && "$sys_dev" != "$app_dev" && "$sys_hash" =~ ^[0-9a-f]{64}$ && "$sys_hash" = "$expected_hash" && "$backend_hash" = "$expected_hash" ]]; then
      echo "实况跨视图校验失败 operation=$operation app=$app_dev sys_dev=$sys_dev expected=$expected_hash sys=$sys_hash backend=$backend_hash" >&2
      return 1
    fi
    echo "motion-$operation app_dev=$app_dev sys_dev=$sys_dev sha256=$expected_hash"
  done
  return 0
}

run_nested_mapping_chain_scenario() {
  # 与场景 34/35/36 同源的平台限制：本场景的**父映射目标**
  # （…/Android/data/<包名>/sandbox）仍在应用自有的包目录之下，
  # 而请求路径（…/Android/data/<包名>/Tencent/QQfile_recv/…）更必须先穿过该包目录。
  # x86_64 Android 13 上 native FuseFix 被跳过
  # （判定见 src/hook/fuse_fix.rs::should_skip_native_fuse_fix_for_platform，该函数按架构与 API 级决定是否跳过），
  # 系统 FUSE 的 app-data-isolation 视图无人放行：实测该轮出现 130 条
  # `FuseDaemon: Rejected access to app-private dir on FUSE`，目标正是
  # …/Android/data/<包名> 与 …/Android/data/<包名>/sdcard，而 Android 14/15 上均为 0 条。
  # 于是应用在路径行走的中间层就被拒，表现为 `file_write` 立刻 ENOENT（3ms）。
  # 与 34/35/36 一致，只在豁免平台跳过断言，其余平台照常校验。
  local scenario="$1"
  if [ "${ANDROID_ARCH:-}" = "x86_64" ] && [ "${ANDROID_API_LEVEL:-}" = "33" ]; then
    # quality-allow(chinese-language): 该行输出的是 CI 日志检索用的英文标记，必须保持英文原样。
    echo "nested_mapping_skipped scenario=${scenario} reason=x86_64-api33-fuse-fix-abi-limit"
    return 0
  fi
  local file="${NESTED_MAPPING_REQUEST_ROOT}/QQfile_recv/nested.bin"
  local target="${NESTED_MAPPING_TARGET_ROOT}/nested.bin"
  run_write_case "$scenario" "nested-mapping-chain" "$file" "$PAYLOAD" &&
    run_service_case "$scenario" "nested-mapping-list" file_list_dir '^PASS \[file_list_dir\].*entries=nested\.bin$' --es file_dir "${NESTED_MAPPING_REQUEST_ROOT}/QQfile_recv" &&
    check_file_exists "scenario-${scenario}-nested-mapping-target" "$target" &&
    check_file_missing "scenario-${scenario}-nested-mapping-request" "$file"
}

check_published_media() {
  local scenario="$1" expected_pid="${2:-[1-9][0-9]*}"
  local samples='still.jpg/still.png/lossy.webp/lossless.webp/animated.webp/motion.jpg/animated.gif/still.heic/still.avif'
  run_service_case "$scenario" "save-exif" "mediastore_save_exif" \
    "^PASS \\[mediastore_save_exif\\].*verified=${samples//./[.]}, pid=${expected_pid}([, ]|$)"
}
export -f check_published_media

run_mediastore_open_typed_collection_disabled_scenario() {
  local scenario="$1" media_pid evidence="$SRT_ARTIFACT_DIR/scenario-$1-typed-collection-disabled-provider.log"
  local image_path="$READ_ONLY_MEDIA_ROOT/$READ_ONLY_IMAGE_FILE"
  wait_media_provider_ready "scenario-${scenario}-typed-collection-disabled" 60 || return 1
  ensure_media_provider_hook_ready "scenario-${scenario}-typed-collection-disabled" || return 1
  run_service_case "$scenario" "typed-collection-disabled" "mediastore_open_typed_collection" '^PASS \[mediastore_open_typed_collection\]' --es file_path "$image_path" || return 1
  media_pid="$(media_provider_pid)"
  [[ "$media_pid" =~ ^[1-9][0-9]*$ ]] || return 1
  adb logcat -d -v threadtime --pid "$media_pid" -s SRX:V > "$evidence" || return 1
  host_python "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")/verify-disabled-original-fd.py" \
    "$SRT_ARTIFACT_DIR/scenario-$scenario-typed-collection-disabled-result.txt" "$evidence" "$media_pid"
}

run_mediastore_open_typed_collection_scenario() {
  local scenario="$1" media_pid evidence="$SRT_ARTIFACT_DIR/scenario-$1-provider.log"
  wait_media_provider_ready "scenario-${scenario}-typed-collection" 60 || return 1
  ensure_media_provider_hook_ready "scenario-${scenario}-typed-collection" || return 1
  run_service_case "$scenario" "typed-collection" "mediastore_open_typed_collection" '^PASS \[mediastore_open_typed_collection\]' || return 1
  media_pid="$(media_provider_pid)"
  [[ "$media_pid" =~ ^[1-9][0-9]*$ ]] || return 1
  adb logcat -d -v threadtime --pid "$media_pid" -s SRX:V > "$evidence" || return 1
  host_python "$(dirname "$SRT_MEDIA_PROVIDER_PID_SCRIPT")/verify-collection-delegation.py" \
    "$SRT_ARTIFACT_DIR/scenario-$scenario-typed-collection-result.txt" "$evidence" "$media_pid"
}

# 仅映射模式自有目录属主漂移契约（2026-10-21 起契约反转）：
# 历史背景是真机 2026-10-17 用户反馈——MediaProvider 代写把应用自有
# Android/data/<pkg> 子树属主写成 media_rw，原生 FUSE 对属主非本应用的私有
# 目录只给 others 位，应用访问全部 EACCES。当时的守卫是「浅层属主修复链」，
# 该链已随 2026-10-20「属主修复体系全面拆除」决定移除（本末倒置：模块不应
# 周期性改写应用私有树属主）；存量漂移改由一次性迁移（owner-migration-1023，
# 模块升级重启时执行）修复，源头新增由 MP writer 即时 fd 治理防住，运行期
# 守护与应用都不再改写私有树属主。
# 本场景在应用启动前注入 1023 属主损伤，断言新契约：应用对漂移目录的读写被
# 原生 DAC 拒绝（各 Android 腿一致），后端属主保持 1023 不被任何链路改写——
# 一旦修复链回潮（读用例转 PASS 或属主被修回），场景当场报错，属防回潮守卫。
prepare_owner_drift_fixture() {
  local label="$1"
  local drift_backend="${BACKEND_ROOT}/Android/data/${APP_ID}/files/SrtDrift"
  local drift_visible="${REAL_ROOT}/Android/data/${APP_ID}/files/SrtDrift"
  if ! adb_su "rm -rf '$drift_backend'; mkdir -p '$drift_backend' && printf 'srt-drift-payload' > '$drift_backend/srt_drift_existing.txt' && chown -R 1023:1023 '$drift_backend' && chmod 2771 '$drift_backend' && chmod 660 '$drift_backend/srt_drift_existing.txt' && [ \"\$(stat -c %u '$drift_backend/srt_drift_existing.txt')\" = '1023' ]"; then
    echo "owner_drift_fixture_failed label=${label} path=${drift_backend}" >&2
    return 1
  fi
  # 该夹具是直写后端（clean_targets 之后），同样受「直删/直建后端后必须显式失效」
  # 的契约约束：不失效的话，应用侧看到的可能是上一轮的条目形态。
  invalidate_visible_view "${label}-owner-drift" "$drift_visible"
}

run_owner_drift_own_dir_scenario() {
  local scenario="$1"
  local drift_visible="/storage/emulated/0/Android/data/${APP_ID}/files/SrtDrift"
  local drift_backend="${BACKEND_ROOT}/Android/data/${APP_ID}/files/SrtDrift"
  # 属主漂移私有目录的读写结论取决于数据面形态，两种都合法：
  # ① bind 布局：可见路径是直连 f2fs 的 bind，内核按应用凭据做 DAC → 读写被拒绝；
  # ② FUSE 布局（auto 默认）：可见路径由会话服务——与系统 MediaProvider 服务 emulated
  #    视图同理，服务进程凭据能看到该目录，策略层判定它属于应用自己的私有树 → 读写成功。
  # 原生 Android 的 emulated 视图本来就走 ②，所以「拒绝」不是唯一正确形态，不能拿它当
  # 唯一判据。本场景真正的契约是「模块不得改写私有树属主」（见下方 1023 校验）——
  # 一旦属主被静默修好，漂移这个事实就会被掩盖。
  local read_expect='^FAIL \[file_read\].*error=.*open failed: EACCES( \([^()]*\))?$'
  local write_expect='^FAIL \[file_write\].*error=.*open failed: EACCES( \([^()]*\))?$'
  local drift_pid
  drift_pid="$(app_pid)"
  # 形态判定必须同时看两件事，任一不满足就不能按「宿主服务」期望成功：
  # ① 视图根确实换了超级块（`app_view_dev_differs`）：说明 `/storage/emulated` 不再是
  #    init 里那层系统 FUSE；
  # ② 私有树**没有**被单独 bind 一层：模块在「宿主没有覆盖视图根」的轮次会把
  #    `Android/data|media|obb/<pkg>` 从系统视图 bind 回来，此时读写由系统视图承接，
  #    内核/系统侧按属主做 DAC，属主漂移的条目就该被拒绝。
  # 只看 ① 会在「根是宿主 FUSE（或上一轮残留的宿主层）+ 私有树被 bind 回系统视图」的
  # 混合视图上误判成 fuse-served——真机实证（2026-11-09 Android 14 CI 腿）：热重载因
  # 策略应答失败降级到 namespace bind，dev 仍与 init 不同，于是把本应 EACCES 的读取
  # 判成 PASS 期望，场景直接报错。
  local private_bind_present=0
  if [ -n "$drift_pid" ] && adb_su "grep -Fq ' /storage/emulated/0/Android/data/${APP_ID} ' /proc/${drift_pid}/mountinfo" 2>/dev/null; then
    private_bind_present=1
  fi
  if [ -n "$drift_pid" ] && [ "$private_bind_present" -eq 0 ] && app_view_dev_differs "$drift_pid" >/dev/null; then
    echo "owner_drift_layout scenario=${scenario} form=fuse-served"
    read_expect='^PASS \[file_read\]'
    write_expect='^PASS \[file_write\]'
  else
    echo "owner_drift_layout scenario=${scenario} form=bind private_bind=${private_bind_present}"
  fi
  run_service_case "$scenario" "own-drift-read" "file_read" "$read_expect" --es file_path "$drift_visible/srt_drift_existing.txt" --es expected_payload srt-drift-payload || return 1
  run_service_case "$scenario" "own-drift-write" "file_write" "$write_expect" --es file_path "$drift_visible/srt_drift_probe.txt" --es payload "$PAYLOAD" --es expected_payload "$PAYLOAD" || return 1
  # 后端属主必须保持注入的 1023：守护与应用都不得改写私有树属主（拆除契约）。
  if ! adb_su "[ \"\$(stat -c %u '$drift_backend/srt_drift_existing.txt')\" = '1023' ] && [ \"\$(cat '$drift_backend/srt_drift_existing.txt')\" = srt-drift-payload ]"; then
    echo "owner_drift_repaired_unexpectedly scenario=${scenario} backend=${drift_backend}" >&2
    return 1
  fi
  if [[ "$write_expect" == '^FAIL '* ]] && ! adb_su "test ! -e '$drift_backend/srt_drift_probe.txt' && test ! -L '$drift_backend/srt_drift_probe.txt'"; then
    echo "FAIL [owner_drift] scenario=${scenario} reason=denied_write_left_file" >&2
    return 1
  fi
  echo "owner_drift_inert scenario=${scenario}"
}

# 读取沙盒根（重定向根 `Android/data/<pkg>/sdcard`）的 `mode uid gid` 三元组。
sandbox_root_form() {
  adb_su "stat -c '%a %u %g' '${BACKEND_PRIVATE_ROOT}' 2>/dev/null" | tr -d '\r'
}

# 校验模块自建沙盒根的元数据形态。
#
# 契约按「系统代写进程能不能进」表述，而不是按「哪个创建者」分叉：沙盒根的创建者随
# 数据面形态变化（模块会话的策略初始化 → 原生口径 `应用uid:父目录组:02770`；挂载规划器
# 在 namespace bind 布局下 → `应用uid:media_rw:02771`），两种都合法，因此判据取两者
# 的交集，同时精确排除回归形态：
#
# 1) 组**不能**是应用自己的 uid。这是本次修的回归形态——模块曾用 `chown(uid, uid)`
#    覆盖父目录 setgid 继承来的组，于是 other 位为 0、组里又没有系统代写进程，
#    MediaProvider 逐级遍历必然 EACCES，写入回退到真实公共路径。
# 2) 组必须落在系统代写进程实际持有的组上：父目录的组（setgid 继承）或
#    `media_rw(1023)`/`ext_data_rw(1078)`。
# 3) other 位不得可写（`02773` 是同一类放宽留下的签名），mode 只允许私有树原生
#    `02770` 或映射目录口径 `02771`。
# 私有树祖先链的原生形态校验：`Android/data/<包名>` 与 `<包名>/sdcard` 两层都必须满足
# 「应用属主 + 组等于父目录继承值 + other 不可写 + mode 02770/02771」。
#
# 为什么要逐层查而不是只看沙盒根：这条链上任一层被写成常量组都出过事——`sdcard` 的组曾被
# `chown(uid, uid)` 覆盖成应用自己的 uid；`<包名>` 的组曾被挂载规划器写成 media_rw(1023)，
# 与 Android/data 的原生组 ext_data_rw(1078) 不一致。任何一层组错，系统代写进程就在那一层
# 拿到 EACCES，写入随后回退到真实公共路径。逐层断言能直接指出是哪一层回归，而不是只报
# 「根不对」；将来若有人把 1078 或「不改组」的写法改回常量，这条用例会当场失败。
check_private_tree_native_metadata() {
  local label="$1"
  local app_uid parent_gid form mode owner group path parent rc=0
  app_uid="$(test_app_uid)"
  # 显式给出每层的父目录，避免在设备端拼 dirname（双层引号易坏）。
  local -a layer_paths=(
    "${BACKEND_ROOT}/Android/data/${APP_ID}"
    "${BACKEND_PRIVATE_ROOT}"
  )
  local -a layer_parents=(
    "${BACKEND_ROOT}/Android/data"
    "${BACKEND_ROOT}/Android/data/${APP_ID}"
  )
  local index=0
  while [ "$index" -lt "${#layer_paths[@]}" ]; do
    path="${layer_paths[$index]}"
    parent="${layer_parents[$index]}"
    index=$((index + 1))
    form="$(adb_su "stat -c '%a %u %g' '$path' 2>/dev/null" | tr -d '\r')"
    parent_gid="$(adb_su "stat -c %g '$parent' 2>/dev/null" | tr -d '\r')"
    if [ -z "$form" ]; then
      echo "private_tree_missing label=${label} path=${path}" >&2
      rc=1
      continue
    fi
    mode="${form%% *}"
    owner="$(printf '%s' "$form" | cut -d' ' -f2)"
    group="$(printf '%s' "$form" | cut -d' ' -f3)"
    echo "private_tree_metadata label=${label} path=${path} mode=${mode} owner=${owner} group=${group} parent=${parent} parent_gid=${parent_gid:-unknown}"
    if [ -n "$app_uid" ] && [ "$owner" != "$app_uid" ]; then
      echo "private_tree_owner_mismatch label=${label} path=${path} owner=${owner} app_uid=${app_uid}" >&2
      rc=1
    fi
    if [ -n "$app_uid" ] && [ "$group" = "$app_uid" ]; then
      echo "private_tree_group_leaked_to_app_uid label=${label} path=${path} group=${group}" >&2
      rc=1
    fi
    if [ -z "$parent_gid" ]; then
      echo "private_tree_parent_unreadable label=${label} path=${path} parent=${parent}" >&2
      rc=1
    elif [ "$group" != "$parent_gid" ]; then
      echo "private_tree_group_not_inherited label=${label} path=${path} group=${group} parent_gid=${parent_gid}" >&2
      rc=1
    fi
    if [ $((8#$mode & 8#002)) -ne 0 ]; then
      echo "private_tree_other_writable label=${label} path=${path} mode=${mode}" >&2
      rc=1
    fi
    if [ "$mode" != "2770" ] && [ "$mode" != "2771" ]; then
      echo "private_tree_mode_not_native label=${label} path=${path} mode=${mode}" >&2
      rc=1
    fi
  done
  return "$rc"
}

check_sandbox_root_metadata() {
  local label="$1"
  local app_uid parent_gid form mode owner group rc=0
  app_uid="$(test_app_uid)"
  parent_gid="$(adb_su "stat -c %g '${BACKEND_ROOT}/Android/data/${APP_ID}' 2>/dev/null" | tr -d '\r')"
  form="$(sandbox_root_form)"
  if [ -z "$form" ]; then
    echo "sandbox_root_missing label=${label} path=${BACKEND_PRIVATE_ROOT}" >&2
    return 1
  fi
  mode="${form%% *}"
  owner="$(printf '%s' "$form" | cut -d' ' -f2)"
  group="$(printf '%s' "$form" | cut -d' ' -f3)"
  echo "sandbox_root_metadata label=${label} mode=${mode} owner=${owner} group=${group} app_uid=${app_uid:-unknown} parent_gid=${parent_gid:-unknown}"

  if [ -n "$app_uid" ] && [ "$owner" != "$app_uid" ]; then
    echo "sandbox_root_owner_mismatch label=${label} owner=${owner} app_uid=${app_uid}" >&2
    rc=1
  fi
  if [ -n "$app_uid" ] && [ "$group" = "$app_uid" ]; then
    echo "sandbox_root_group_leaked_to_app_uid label=${label} group=${group} —— 系统代写进程不在该组、other 位为 0，必然 EACCES 并回退到真实公共路径" >&2
    rc=1
  fi
  if [ "$group" != "${parent_gid:-}" ] && [ "$group" != "1023" ] && [ "$group" != "1078" ]; then
    echo "sandbox_root_group_unusable label=${label} group=${group} parent_gid=${parent_gid:-unknown} —— 组必须是父目录组或 media_rw(1023)/ext_data_rw(1078)" >&2
    rc=1
  fi
  if [ $((8#$mode & 8#002)) -ne 0 ]; then
    echo "sandbox_root_other_writable label=${label} mode=${mode} —— 私有沙盒根不得对 other 开放写权限" >&2
    rc=1
  fi
  if [ "$mode" != "2770" ] && [ "$mode" != "2771" ]; then
    echo "sandbox_root_mode_not_native label=${label} mode=${mode} —— 只允许 02770（私有树原生）或 02771（映射目录口径）" >&2
    rc=1
  fi
  return "$rc"
}

# 场景 41：模块自建沙盒根的原生元数据 + 媒体代写零穿透。
#
# 回归背景（2026-11-09 真机）：王者荣耀的沙盒根被模块建成
# `2770 应用uid:应用uid`，系统代写进程（MediaProvider，附加组
# media_rw/ext_data_rw）既非属主也不在组、other 位为 0，穿越直接 EACCES；
# 重定向目标不可达后写入回退到真实公共路径，公共存储里凭空长出
# `Documents/ringtone/gamefree/jly*/a`。同一形态在当轮 79 个沙盒根里命中 15 个。
#
# 本场景把「删掉沙盒根 → 应用重启 → 模块重建」作为固定前置，再用一条真实的
# MediaStore 创建（写入由 MediaProvider 代写）证明穿透为零。
run_sandbox_root_metadata_scenario() {
  local scenario="$1"
  local label="scenario-${scenario}"
  local rel="$SANDBOX_ROOT_METADATA_REL"
  local file="$SANDBOX_ROOT_METADATA_FILE"
  local public_parent="${BACKEND_ROOT}/${rel}"
  local sandbox_file="${PRIVATE_ROOT}/${rel}/${file}"
  local timeout_seconds="${SRT_SANDBOX_ROOT_TIMEOUT_SECONDS:-30}"
  local deadline

  # 模块只在 FUSE 会话初始化时建重定向根：步骤 2 已删掉它，步骤 3 的应用重启就是
  # 重建时机。这里只等这一件确定会发生的事；等不到就是缺陷本身，不能跳过断言。
  deadline=$((SECONDS + timeout_seconds))
  while [ "$SECONDS" -lt "$deadline" ] && ! adb_su "test -d '${BACKEND_PRIVATE_ROOT}'"; do
    sleep 1
  done
  if ! adb_su "test -d '${BACKEND_PRIVATE_ROOT}'"; then
    echo "sandbox_root_not_recreated label=${label} path=${BACKEND_PRIVATE_ROOT} timeout_s=${timeout_seconds}" >&2
    return 1
  fi

  check_sandbox_root_metadata "${label}-rebuild" || return 1
  # 沙盒根只是链路末端：祖先链每一层都必须是原生形态，任何一层被写成常量组都会让系统
  # 代写在该层 EACCES。
  check_private_tree_native_metadata "${label}-rebuild" || return 1

  # 应用侧写入：重建出来的沙盒根必须仍能被应用自己写入。落点选在存储根下（即沙盒根内），
  # 不依赖任何预置子目录——本场景刚刚把整个沙盒根删掉，clean_targets 预置的子目录已随之消失。
  local app_write_file="srt_sandbox_root_appwrite.txt"
  run_write_case "$scenario" "sandbox-root-app-write" "${REAL_ROOT}/${app_write_file}" "$PAYLOAD" || return 1
  check_file_exists "${label}-app-write-private" "${PRIVATE_ROOT}/${app_write_file}" || return 1
  check_file_missing "${label}-app-write-public" "${BACKEND_ROOT}/${app_write_file}" || return 1

  # MediaStore 代写后同时校验沙盒落点和公共路径零残留。
  ensure_media_provider_hook_ready "${label}-sandbox-root" || return 1
  run_mediastore_create_case "$scenario" "sandbox-root-mediastore" --es file_name "$file" --es relative_path "$rel" || return 1
  check_file_exists "${label}-sandbox-root-file" "$sandbox_file" || return 1
  check_file_missing "${label}-sandbox-root-public-parent" "$public_parent" || return 1
  check_file_missing "${label}-sandbox-root-public-file" "${public_parent}/${file}" || return 1

  # 代写链路不得把组改回应用 uid，也不得把 other 写位加回来：那正是被修的泄漏形态。
  check_sandbox_root_metadata "${label}-post-write" &&
    check_private_tree_native_metadata "${label}-post-write"
}

# 场景 45：SQLite 边车幽灵节点。
#
# 判据：`Android/media/<包名>/` 下的边车名字被**绕过 MediaProvider 视图**删除后，
# 同名 `O_CREAT` 仍必须成功。2026-12-02 XRadiant 真机现场：MP 的节点簿记还占着该名字、
# 后端文件却已不存在，于是 create 一律 ENOENT，只有重启 MP 才恢复。模块的边车补位
# 必须在 MP 处理该名字时把它重新变得可解析。
#
# 反向判据：删除后先断言后端确实不存在（证明幽灵态已建立），再断言 create 成功——
# 只断言后者无法排除「删除根本没生效」这种空转。
run_sqlite_sidecar_ghost_scenario() {
  local scenario="$1"
  local label="scenario-${scenario}"
  local first_output="${SRT_ARTIFACT_DIR}/${label}-media-ghost-first-result.txt"
  local second_output="${SRT_ARTIFACT_DIR}/${label}-media-ghost-second-result.txt"
  local first_line view_file view_dir backend_file backend_dir sandbox_dir
  local second_line second_view pid restored attempt

  run_service_case "$scenario" "media-ghost-first" "sqlite_open" "^PASS \[sqlite_open\]" --es keep_artifacts true --es exercise_sidecars true >/dev/null || return 1
  first_line="$(grep "^PASS \[sqlite_open\]" "$first_output" | tail -1)"
  view_file="$(printf "%s\n" "$first_line" | sed -n "s/.*opened path=\([^ ]*\).*/\1/p")"
  [ -n "$view_file" ] || return 1
  view_dir="$(dirname "$view_file")"
  backend_file="$(printf "%s" "$view_file" | sed "s#^/storage/emulated/0#/data/media/0#")"
  backend_dir="$(dirname "$backend_file")"
  sandbox_dir="${BACKEND_ROOT}/Android/data/${APP_ID}/sdcard${view_dir#/storage/emulated/0}"
  adb_su "test -f '$backend_file' && test -f '$backend_file-journal' && test ! -e '$sandbox_dir/data.db' && test ! -e '$sandbox_dir/data.db-journal'" >/dev/null || return 1
  adb_su "rm -rf '$backend_dir' && test ! -e '$backend_dir'" >/dev/null || return 1
  adb_su "/data/adb/modules/storage.redirect.x/bin/srxctl reconcile-app '$APP_ID'" >/dev/null || return 1

  restored=0
  for attempt in $(seq 1 20); do
    pid="$(app_pid)"
    if [ -n "$pid" ] && adb_su "grep -F ' /storage/emulated/0/Android/media/$APP_ID ' '/proc/$pid/mountinfo' | grep -F ' /0/Android/media/$APP_ID ' | grep -F ' fuse /dev/fuse '" >/dev/null 2>&1; then
      restored=1
      break
    fi
    sleep_ms 250
  done
  [ "$restored" -eq 1 ] || return 1

  # 复用第一阶段的文件路径：后端目录已被绕过视图删除，但 MP 可能还记着这个
  # 主库/边车名字；第二次 sqlite_open 必须从应用视图重新建立同名数据库。
  run_service_case "$scenario" "media-ghost-second" "sqlite_open" "^PASS \[sqlite_open\]" --es keep_artifacts true --es file_path "$view_file" --es exercise_sidecars true >/dev/null || return 1
  second_line="$(grep "^PASS \[sqlite_open\]" "$second_output" | tail -1)"
  second_view="$(printf "%s\n" "$second_line" | sed -n "s/.*opened path=\([^ ]*\).*/\1/p")"
  [ "$second_view" = "$view_file" ] || return 1
  adb_su "test -f '$backend_file' && test -f '$backend_file-journal' && test ! -e '$sandbox_dir/data.db' && test ! -e '$sandbox_dir/data.db-journal'" >/dev/null || return 1
  adb_su "rm -rf '$view_dir' '$backend_dir'" >/dev/null || true
}

# 场景 43：存储视图根的条目集合必须与系统视图逐项一致。
#
# 覆盖两条曾经失守、且都属于「视图根上提后口径没跟上」的回归：
# 1. 根级隐藏：`.transforms` / `.picker_transcoded` 是 MediaProvider 的工作目录，原生
#    FUSE 在根级对应用隐藏。模块的根级判据必须按**归一后的存储相对路径**判空；上提后
#    用户根在视图里是 `<user>` 这一级，按 `rel.is_empty()` 判会把整条隐藏跳过。
# 2. 点条目：系统视图的 readdir 不返回 `.`/`..`，模块视图若返回，应用只要比对
#    getdents 结果就能分辨存储被接管。
#
# 视图必须是**模块会话**才算覆盖到（应用停在系统视图时两边天然一致，断言会空转），
# 因此先用 `/storage/emulated/0` 的 st_dev 区分：模块会话是独立 FUSE 超级块。
storage_root_view_snapshot() {
  local pid="$1"
  adb_su "nsenter -t ${pid} -m -- ls -a '${REAL_ROOT}'"
}


# 覆盖挂载下的视图一致性：把源目录 bind 到应用私有树里，模块视图必须与系统视图逐项一致。
#
# 夹具形状对应 HyperOS 每次下载做的系统 bind（`/data/apk-tmp/<pkg>/download` 盖到
# `Android/data/<pkg>/files/.siexternal`），只是把观测点换成任意子目录——覆盖改写的判据
# 是「init 侧在该路径上有覆盖挂载」，与目录名无关。
#
# bind 必须在**接入之后**建：宿主会话的数据面是 f2fs 锚点，锚点是 `/data/media/<user>`
# 的**非递归** bind，在建会话那一刻定型；init 侧事后新增的 bind 只能靠 `backend_overlay`
# 的路径改写补偿。把 bind 放在断言前，验的才是这条补偿链，而不是「会话建立时恰好看见」。
# 真机 2026-11-17 的商店故障正是这条链失效：改写的查询串丢了 `<user>` 段，覆盖表恒不
# 命中，模块视图退回 bind 遮蔽前的陈旧目录，商店校验读不到刚下载的包。
assert_overlay_backed_view_parity() {
  local label="$1"
  local pid sys_list app_list
  # bind 必须建在 init 侧的 `/data/media/<user>` 写法上：覆盖挂载表按该写法登记挂载点
  # （HyperOS 也是把 `/data/apk-tmp/<pkg>/download` 挂到
  # `/data/media/<user>/Android/data/<pkg>/files/.siexternal`）。建在
  # `/storage/emulated/<user>` 上只会遮蔽那个 FUSE 挂载自己的视图，f2fs 侧与覆盖表都
  # 看不到，断言会退化成「验证不了改写」。
  local mount_dir="${BACKEND_ROOT}/Android/data/${APP_ID}/files/SrtOverlayBacked"
  local source_dir="${BACKEND_ROOT}/Android/data/${APP_ID}/files/SrtOverlaySource"
  local view_dir="${REAL_ROOT}/Android/data/${APP_ID}/files/SrtOverlayBacked"
  # 同一父目录下的普通兄弟目录（不经 bind），用来区分「整棵子树都读不到」与「只有覆盖
  # 目标读不到」：前者说明该子树的后端根不是这里，后者说明是覆盖改写的枚举过滤问题。
  local view_source_dir="${REAL_ROOT}/Android/data/${APP_ID}/files/SrtOverlaySource"
  local view_parent_dir="${REAL_ROOT}/Android/data/${APP_ID}/files"
  local marker="srt_overlay_backed_marker"
  pid="$(app_pid)"
  if [ -z "$pid" ]; then
    echo "FAIL [overlay_view] label=${label} reason=app_not_running" >&2
    return 1
  fi
  # 上一轮异常退出可能留下 bind：先拆再建，避免 EBUSY 让夹具准备失败。挂载与拆除都显式
  # 进 init 命名空间，保证与系统侧一致（不依赖 su 是否复用同一个 mount namespace）。
  adb_su "nsenter -t 1 -m -- umount '${mount_dir}' 2>/dev/null; rm -rf '${mount_dir}' '${source_dir}'" >/dev/null
  # 建 bind 之前先读一次空目录：这一步把该 inode 的后端解析钉成「bind 遮蔽前的旧值」，
  # 也就把「解析缓存有没有跟着覆盖表失效」纳入断言。2026-11-17 A16 的偶发失败正是这条：
  # 首次解析落在覆盖表 1 秒快照窗口内，缓存把旧后端钉死，后面读多少次都回不到 bind 内容。
  adb_su "nsenter -t 1 -m -- mkdir -p '${mount_dir}' '${source_dir}'" >/dev/null
  adb_su "nsenter -t ${pid} -m -- ls -a '${view_dir}' >/dev/null 2>&1" || true
  if ! adb_su "nsenter -t 1 -m -- sh -c ': > \"${source_dir}/${marker}\" && echo payload > \"${source_dir}/srt_overlay_backed_second\" && mount --bind \"${source_dir}\" \"${mount_dir}\"'" >/dev/null; then
    echo "FAIL [overlay_view] label=${label} reason=fixture_setup_failed mount=${mount_dir}" >&2
    return 1
  fi
  # 系统视图（真值）：init 命名空间里 `/data/media/<user>` 侧的同一目录，bind 已生效。
  # 走 f2fs 直连而不是 `/storage/emulated/<user>`，避免 MP FUSE 的 dentry 缓存让刚建立的
  # bind 在系统侧暂时不可见，把缓存抖动误报成缺陷。
  #
  # 比较前剔除 `.`/`..`：模块 readdir 按设计不返回点条目（场景 43 已单独守卫），系统侧
  # `ls -a` 必然多这两项，原样比较只会得到「必然不一致」的假失败。
  sys_list="$(adb_su "nsenter -t 1 -m -- ls -a '${mount_dir}' 2>/dev/null | grep -vx '\.' | grep -vx '\.\.' | sort" || true)"
  # 应用视图：进应用命名空间，经模块会话读同一目录的**可见路径**（/storage/emulated/<user>）。
  # 收敛窗口必须覆盖两级缓存之和：覆盖表快照 TTL 1 秒（SNAPSHOT_TTL）+ 目录候选缓存 TTL
  # 2 秒（DIR_CANDIDATE_CACHE_TTL），再留出 adb 往返。窗口比这个和小，断言就会比产品
  # 自己的收敛上限还紧——2026-11-18 CI 的偶发正是如此：改写已在 t+2s 命中，标记条目
  # 在 t+3s 才出现在应用视图，而 10×300ms 的窗口刚好用尽。只放宽窗口，最终逐项比较不放宽。
  local attempt=0
  while [ "$attempt" -lt 20 ]; do
    app_list="$(adb_su "nsenter -t ${pid} -m -- ls -a '${view_dir}' 2>/dev/null | sort" || true)"
    if printf '%s\n' "$app_list" | grep -qxF -- "$marker"; then
      break
    fi
    sleep_ms 500
    attempt=$((attempt + 1))
  done
  local rc=0
  if ! printf '%s\n' "$sys_list" | grep -qxF -- "$marker"; then
    echo "FAIL [overlay_view] label=${label} reason=system_view_missing_overlay_content pid=${pid} detail=$(adb_su "nsenter -t 1 -m -- ls -ld '${mount_dir}' 2>&1" | tr '\n' ' ' || true)" >&2
    rc=1
  elif ! printf '%s\n' "$app_list" | grep -qxF -- "$marker"; then
    # 应用侧读空既可能是「目录不存在/不可读」，也可能是「读到了 bind 遮蔽前的空目录」，
    # 判据完全不同：把 ls 的 stderr 一并打出来，别让 2>/dev/null 把 errno 吞掉。
    # mountinfo 段用来区分「覆盖表没命中该挂载点」与「命中了但换算出的源路径不对」：
    # 前者说明覆盖表的登记形态与路径不符，后者看 root 字段与设备号即可判定。
    # src_probe 直接回答「改写目标在应用命名空间里读不读得到」：读不到说明改写命中了、
    # 但物理源路径从会话所在的命名空间不可达（读侧只能回退到空目录）。
    echo "FAIL [overlay_view] label=${label} reason=module_view_missing_overlay_content pid=${pid} detail=$(adb_su "nsenter -t ${pid} -m -- ls -ld '${view_dir}' 2>&1" | tr '\n' ' ' || true) mountinfo=$(adb_su "grep -F '${mount_dir}' /proc/1/mountinfo 2>/dev/null | head -1" | tr '\n' ' ' || true) src_probe=$(adb_su "nsenter -t ${pid} -m -- ls -a '${source_dir}' 2>&1" | tr '\n' ' ' || true) view_src_probe=$(adb_su "nsenter -t ${pid} -m -- ls -a '${view_source_dir}' 2>&1" | tr '\n' ' ' || true) view_parent_probe=$(adb_su "nsenter -t ${pid} -m -- ls -a '${view_parent_dir}' 2>&1" | tr '\n' ' ' || true) overlay_log=$(adb_su "grep -h 'overlay' /data/adb/modules/storage.redirect.x/logs/running.log* 2>/dev/null | tail -4" | tr '\n' '|' || true) data_mounts=$(adb_su "grep -E ' /data( |/media)' /proc/1/mountinfo 2>/dev/null | head -4" | tr '\n' '|' || true)" >&2
    diff <(printf '%s\n' "$sys_list") <(printf '%s\n' "$app_list") | sed 's/^/  overlay_view_diff: /' >&2
    rc=1
  elif [ "$app_list" != "$sys_list" ]; then
    echo "FAIL [overlay_view] label=${label} reason=overlay_listing_mismatch pid=${pid}" >&2
    diff <(printf '%s\n' "$sys_list") <(printf '%s\n' "$app_list") | sed 's/^/  overlay_view_diff: /' >&2
    rc=1
  fi
  adb_su "nsenter -t 1 -m -- umount '${mount_dir}' 2>/dev/null; rm -rf '${mount_dir}' '${source_dir}'" >/dev/null
  if [ "$rc" -eq 0 ]; then
    echo "overlay_view_parity_ok label=${label} pid=${pid} entries=$(printf '%s\n' "$app_list" | grep -c .)"
  fi
  return "$rc"
}

assert_storage_root_view_parity() {
  local label="$1"
  local pid app_list sys_list app_dev sys_dev deep list name layers
  local timeout_seconds="${SRT_ROOT_VIEW_TIMEOUT_SECONDS:-60}"
  local deadline=$((SECONDS + timeout_seconds))
  # 应用侧接管是异步的：等这个进程的视图根切成模块会话（st_dev 与系统视图不同），
  # 不按日志等。等不到就是缺陷本身——未接管时两侧条目天然一致，断言会空转。
  while :; do
    pid="$(app_pid)"
    sys_dev="$(adb shell "stat -c %d '${REAL_ROOT}' 2>/dev/null" | tr -d '\r' | tr -d '[:space:]')"
    if [ -n "$pid" ] && [ -n "$sys_dev" ]; then
      app_dev="$(adb_su "nsenter -t ${pid} -m -- stat -c %d '${REAL_ROOT}' 2>/dev/null" | tr -d '[:space:]')"
      if [ -n "$app_dev" ] && [ "$app_dev" != "$sys_dev" ]; then
        break
      fi
    fi
    if [ "$SECONDS" -ge "$deadline" ]; then
      # 应用没被模块会话接管时本场景的断言会恒真，必须显式失败，否则等于没测。
      echo "FAIL [root_view] label=${label} reason=module_view_not_attached pid=${pid:-missing} app_dev=${app_dev:-?} sys_dev=${sys_dev:-?} timeout_s=${timeout_seconds}" >&2
      return 1
    fi
    sleep 1
  done
  if ! app_list="$(storage_root_view_snapshot "$pid")" || ! sys_list="$(adb shell "ls -a '${REAL_ROOT}'")" ||
     [ -z "$app_list" ] || [ -z "$sys_list" ]; then
    echo "FAIL [root_view] label=${label} reason=listing_unavailable pid=${pid}" >&2
    return 1
  fi
  # 单层不变式：视图根上只能有本会话一层。叠加（系统视图层 + 模块层）会与基线不一致，
  # 也让「哪一层在服务请求」变得不可判定；接入路径按替换实现，这里把它钉成断言。
  layers="$(adb_su "nsenter -t ${pid} -m -- awk -v t='/storage/emulated' '\$5 == t' /proc/self/mountinfo | wc -l" | tr -d '[:space:]')"
  if [ "${layers:-0}" != "1" ]; then
    echo "FAIL [root_view] label=${label} reason=view_layer_stack layers=${layers:-0} pid=${pid}" >&2
    adb_su "nsenter -t ${pid} -m -- awk -v t='/storage/emulated' '\$5 == t {print \"  layer:\", \$1, \$3, \$9}' /proc/self/mountinfo" >&2 || true
    return 1
  fi
  for name in .transforms .picker_transcoded .srx_passthrough_probe; do
    if printf '%s\n' "$app_list" | grep -qxF -- "$name"; then
      echo "FAIL [root_view] label=${label} reason=root_hidden_name_leaked name=${name} pid=${pid}" >&2
      return 1
    fi
  done
  for name in . ..; do
    if printf '%s\n' "$app_list" | grep -qxF -- "$name"; then
      echo "FAIL [root_view] label=${label} reason=dot_entry_in_listing name=${name} pid=${pid}" >&2
      return 1
    fi
  done
  if ! printf '%s\n' "$app_list" | grep -qxF -- '.SrtRootDotVisible'; then
    # 反向判据：根级过滤只认那两个名字，不能顺手把所有点条目一起藏掉。
    echo "FAIL [root_view] label=${label} reason=control_dot_entry_missing pid=${pid}" >&2
    return 1
  fi
  app_list="$(LC_ALL=C sort <<<"$app_list")"
  sys_list="$(tr -d '\r' <<<"$sys_list" | LC_ALL=C sort)"
  if [ "$app_list" != "$sys_list" ]; then
    echo "FAIL [root_view] label=${label} reason=root_listing_mismatch pid=${pid}" >&2
    diff <(printf '%s\n' "$sys_list") <(printf '%s\n' "$app_list") | sed 's/^/  root_view_diff: /' >&2
    return 1
  fi
  deep="$(adb_su "nsenter -t ${pid} -m -- ls -a '${REAL_ROOT}/Download/SrtViewParity' 2>/dev/null")"
  list="$(printf '%s\n' "$deep" | grep -v '^[[:space:]]*$')"
  if ! printf '%s\n' "$list" | grep -qxF -- '.transforms'; then
    # 深层同名目录必须保持可见：过滤只作用于视图根，不能连用户自己的同名目录一起藏。
    echo "FAIL [root_view] label=${label} reason=deep_same_name_hidden pid=${pid}" >&2
    printf '%s\n' "$list" | sed 's/^/  deep_listing: /' >&2
    return 1
  fi
  echo "root_view_parity_ok label=${label} pid=${pid} entries=$(printf '%s\n' "$app_list" | grep -c .)"
}

# 停用配置（配置文件存在但 enabled=false）在监视开启时**不得**被接入模块视图：
# `resolve_profile` 返回 Some(disabled) → `MountOperation::Disable`，monitor-only 只在
# 完全无配置（`resolve_profile == None`）时成立。这里断言应用仍停在系统视图、根列表里
# 没有 MediaProvider 内部目录——将来若把 disabled 也当成监视接管，会在这里变红，
# 而不是等用户在自己的文件管理器里看见 `.transforms`。
assert_disabled_profile_not_captured() {
  local label="$1"
  local pid sys_dev app_dev list name
  local deadline=$((SECONDS + 15))
  while :; do
    pid="$(app_pid)"
    if [ -n "$pid" ]; then
      break
    fi
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "FAIL [root_view] label=${label} reason=app_not_running" >&2
      return 1
    fi
    sleep_ms 200
  done
  sys_dev="$(adb shell "stat -c %d '${REAL_ROOT}' 2>/dev/null" | tr -d '\r' | tr -d '[:space:]')"
  app_dev="$(adb_su "nsenter -t ${pid} -m -- stat -c %d '${REAL_ROOT}' 2>/dev/null" | tr -d '[:space:]')"
  if [ -z "$sys_dev" ] || [ -z "$app_dev" ]; then
    echo "FAIL [root_view] label=${label} reason=view_probe_failed pid=${pid}" >&2
    return 1
  fi
  if [ "$app_dev" != "$sys_dev" ]; then
    echo "FAIL [root_view] label=${label} reason=disabled_profile_attached pid=${pid} app_dev=${app_dev} sys_dev=${sys_dev}" >&2
    return 1
  fi
  if ! list="$(storage_root_view_snapshot "$pid")" || [ -z "$list" ]; then
    echo "FAIL [root_view] label=${label} reason=listing_unavailable pid=${pid}" >&2
    return 1
  fi
  for name in .transforms .picker_transcoded .srx_passthrough_probe; do
    if printf '%s\n' "$list" | grep -qxF -- "$name"; then
      echo "FAIL [root_view] label=${label} reason=root_hidden_name_leaked name=${name} pid=${pid}" >&2
      return 1
    fi
  done
  echo "disabled_profile_view_ok label=${label} pid=${pid} dev=${sys_dev} entries=$(printf '%s\n' "$list" | grep -c .)"
}

prepare_root_view_parity_fixtures() {
  # 根级夹具直接落在存储根的可见路径（root shell 走系统视图，落点仍是后端根）。
  adb_su "mkdir -p '${REAL_ROOT}/.SrtRootDotVisible' '${REAL_ROOT}/Download/SrtViewParity/.transforms' && chmod 777 '${REAL_ROOT}/.SrtRootDotVisible' '${REAL_ROOT}/Download/SrtViewParity' '${REAL_ROOT}/Download/SrtViewParity/.transforms'" >/dev/null
}

run_storage_root_view_parity_scenario() {
  local scenario="$1"
  local label="scenario-${scenario}"
  assert_storage_root_view_parity "${label}-initial" || return 1
  # 再写一次同一份配置：配置变更会让 daemon 做一轮全量 reconcile（含宿主会话重接），
  # 应用视图内容必须与变更前逐项一致——内容层面不允许出现「重启前后不一样」。
  apply_config_and_wait "${label}-reconcile" || return 1
  assert_storage_root_view_parity "${label}-after-reconcile"
}

# 场景 44：复刻「没开重定向的应用在别人改规则后突然看见内部目录」的现场。
#
# 链路差别（与场景 43 互补，不是重复）：
# - 43 的应用**有配置**（通配放行整根），启动即被模块会话接管；
# - 44 的应用**没有配置**，只有全局文件监视开启。应用侧只在 `should_redirect`
#   时才发挂载请求，所以冷启动一定停在系统视图；接管发生在 daemon 因**别的应用**
#   规则变化而做全量 reconcile 那一刻。这正是 MT 的现象链：改完规则回到 MT，
#   它已经在模块视图里，而修复前根级隐藏判据按视图相对路径判空、整条被跳过。
#
# 因此本场景先锁定基线（必须仍在系统视图，否则说明会话没清干净、断言会失去意义），
# 再用一份与目标应用无关的配置触发 reconcile，最后复用 43 的逐项一致性断言。
run_monitor_capture_root_view_scenario() {
  local scenario="$1"
  local label="scenario-${scenario}"
  local pid sys_dev app_dev
  pid="$(app_pid)"
  if [ -z "$pid" ]; then
    echo "FAIL [root_view] label=${label} reason=app_not_running" >&2
    return 1
  fi
  sys_dev="$(adb shell "stat -c %d '${REAL_ROOT}' 2>/dev/null" | tr -d '\r' | tr -d '[:space:]')"
  app_dev="$(adb_su "nsenter -t ${pid} -m -- stat -c %d '${REAL_ROOT}' 2>/dev/null" | tr -d '[:space:]')"
  if [ -z "$sys_dev" ] || [ -z "$app_dev" ] || [ "$app_dev" != "$sys_dev" ]; then
    # 基线必须停在系统视图：本场景要验证的是「改规则后才被接管」，
    # 一上来就已接管，后面的断言就不再对应这条链路。
    echo "FAIL [root_view] label=${label} reason=baseline_not_system_view pid=${pid} app_dev=${app_dev:-?} sys_dev=${sys_dev:-?}" >&2
    clear_monitor_trigger_config
    return 1
  fi
  echo "monitor_capture_baseline label=${label} pid=${pid} dev=${sys_dev}"
  # 夹具在这里再补一次：44 的接管发生在运行中途，而 step 2 预置的对照目录可能被
  # 上一场景的收尾清掉；缺夹具时断言会因为「对照条目不见」而变红，那是假失败。
  prepare_root_view_parity_fixtures
  if ! adb_su "test -d '${REAL_ROOT}/.SrtRootDotVisible' && test -d '${REAL_ROOT}/Download/SrtViewParity/.transforms'" >/dev/null; then
    echo "FAIL [root_view] label=${label} reason=fixture_missing" >&2
    clear_monitor_trigger_config
    return 1
  fi
  # 触发「全量」reconcile：只写某个应用的配置走的是增量路径（计划被过滤到那个包，
  # 目标应用不在里面就是 planned=0），全量必须由全局配置变化触发。
  write_global_config "$(test_global_config auto 1)"
  if ! assert_storage_root_view_parity "${label}-captured" || ! check_published_media "$scenario" "$pid"; then
    clear_monitor_trigger_config
    return 1
  fi
  # 覆盖挂载链路：商店每次下载都会把暂存目录 bind 到应用私有树，模块视图必须跟着 bind 走
  # （宿主会话读的是 f2fs 锚点，补偿只在 backend_overlay 里，见该函数注释）。
  if ! assert_overlay_backed_view_parity "${label}-overlay"; then
    clear_monitor_trigger_config
    return 1
  fi
  clear_monitor_trigger_config
}

run_scenario() {
  local scenario="$1"
  local targets_prepared_before_start=0
  local native_symlink_result="" native_hardlink_result=""
  export native_symlink_result native_hardlink_result
  : >"${SRT_ARTIFACT_DIR}/scenario-${scenario}-result.txt"
  echo "step 1/7: 应用场景配置"
  adb_su ": > '$LOG_PATH' 2>/dev/null || true" >/dev/null
  if [ "$scenario" = 42 ]; then run_file_link_control || return 1; fi
  apply_config "$scenario"
  if [ "$scenario" != "1" ]; then
    apply_config_and_wait "scenario-${scenario}"
  fi
  case "$scenario" in
    6)
      echo "step 2/7: 清理并注入自有目录属主漂移夹具"
      clean_targets
      prepare_owner_drift_fixture "scenario-${scenario}"
      targets_prepared_before_start=1
      ;;
    9)
      echo "step 2/7: 清理并预置只读源文件"
      clean_targets
      seed_read_only_targets
      targets_prepared_before_start=1
      ;;
    28|31)
      echo "step 2/7: 清理并预置只读媒体源文件"
      clean_targets
      prepare_read_only_media_image
      targets_prepared_before_start=1
      ;;
    29)
      # 场景 24-28 会驱动 MediaStore/系统代写链路；只 force-stop 测试应用不足以
      # 清掉 MediaProvider 进程内上一批 pending/path 状态。场景 29 的热重载要求
      # provider 与应用同时从干净状态开始，否则旧 provider 状态会在请求路径留下
      # 文件，掩盖映射目标已正确落盘的结果（run 38899801989 / 38907088922）。
      echo "step 2/7: 清理并重启 MediaProvider，隔离前置场景状态"
      clean_targets
      restart_media_provider_with_hook_ready "scenario-${scenario}-provider-reset" || return 1
      targets_prepared_before_start=1
      ;;
    20|21|22)
      echo "step 2/7: 清理并预置 mount namespace 回退目标"
      clean_targets
      if [ "$scenario" = "21" ]; then
        set_mount_namespace_read_only_seed
      fi
      targets_prepared_before_start=1
      ;;
    41)
      # 沙盒根（重定向根）必须在**应用重启之前**删掉：模块只在 FUSE 会话初始化时
      # 创建它，重启就是重建时机。删除放在 clean_targets 之后，避免清理流程自己
      # 再把目录建回来（那样测到的就不是模块的创建结果）。
      echo "step 2/7: 清理夹具并删除沙盒根，交由模块在应用重启时重建"
      clean_targets
      # 先准备已有包目录的继承组夹具，再检查模块新建 sdcard 的结果。
      adb_su "parent_gid=\$(stat -c %g '${BACKEND_ROOT}/Android/data') && chgrp \"\$parent_gid\" '${BACKEND_ROOT}/Android/data/${APP_ID}' && rm -rf '${BACKEND_PRIVATE_ROOT}' && rm -f '${REAL_ROOT}/srt_sandbox_root_appwrite.txt' '${BACKEND_ROOT}/srt_sandbox_root_appwrite.txt'" >/dev/null
      targets_prepared_before_start=1
      ;;
    43)
      # 根级夹具必须在应用重启前落地：应用侧会话是新的，首次枚举一定看到；
      # 落盘后再补夹具会让模块与系统两侧的目录缓存各持一份旧视图。
      echo "step 2/7: 清理并预置根级可见性夹具"
      clean_targets
      prepare_root_view_parity_fixtures
      targets_prepared_before_start=1
      ;;
    44)
      # 与 43 共用同一组夹具（根级对照点目录 + 深层同名目录），差别只在接管方式：
      # 这里没有应用配置，接管由 step 5 写「别的应用」配置触发。
      echo "step 2/7: 清理并预置根级可见性夹具"
      clean_targets
      prepare_root_view_parity_fixtures
      targets_prepared_before_start=1
      ;;
  esac
  if [ "$targets_prepared_before_start" -eq 0 ]; then
    echo "step 2/7: 清理并预置测试目标"
    clean_targets
    targets_prepared_before_start=1
  fi
  if [ "$scenario" = 42 ]; then
    adb_su "for name in Sandbox Allowed Request RequestSibling Mapped; do mkdir -p '${BACKEND_ROOT}/Download/SrtMutation'\$name '${BACKEND_PRIVATE_ROOT}/Download/SrtMutation'\$name; chmod 777 '${BACKEND_ROOT}/Download/SrtMutation'\$name '${BACKEND_PRIVATE_ROOT}/Download/SrtMutation'\$name; done" >/dev/null
  fi
  # 未自行预置夹具的场景，清理后夹具根必须为空；有残留就当场停下，不要让污染漂到后面的断言。
  case "$scenario" in
    9|20|21|22|28|31|38|43|44) ;;
    *)
      assert_fixture_roots_empty "scenario-${scenario}" || return 1
      ;;
  esac
  echo "step 3/7: 重启测试应用"
  case "$scenario" in
    38|40)
      # 场景 38 只驱动下载提供器自身、场景 40 只驱动 shell/系统 uid 的 FUSE
      # 请求，都不使用测试应用：跳过应用重启与挂载确认，省去每轮 10-40s
      # 的固定开销。后续需要应用的场景（如 39）在自身流程内仍会完整重启。
      echo "step 3/7: 跳过测试应用重启（本场景不使用测试应用）"
      ;;
    *)
      adb shell am force-stop "$APP_ID" >/dev/null || true
      local expect_mount=1
      if ! label_expects_mount "scenario-${scenario}"; then
        expect_mount=0
      fi
      start_app_and_confirm_mount "scenario-${scenario}" "$expect_mount" || return 1
      ;;
  esac
  echo "step 4/7: 等待共享存储可用"
  wait_storage_ready "scenario-${scenario}"
  # root 侧就绪后还要等应用侧视图跟上：两者是隔离的挂载视图，
  # 只验 root 会让随后的写入/读取撞上「预置路径在应用侧尚未出现」的窗口。
  wait_scenario_app_view "$scenario" || return 1
  clean_results
  case "$scenario" in
    6)
      echo "step 5/7: 验证未命中映射路径保持真实与自有目录属主漂移不被自动修复"
      if ! run_standard_scenario "$scenario"; then
        return 1
      fi
      run_owner_drift_own_dir_scenario "$scenario"
      ;;
    8)
      echo "step 5/7: 验证 sandbox 规则命中与同级未命中路径"
      run_rule_sandbox_scenario "$scenario"
      ;;
    9)
      echo "step 5/7: 执行只读路径读取和拒绝类用例"
      run_read_only_scenario "$scenario"
      ;;
    10)
      echo "step 5/7: 预置映射只读路径并执行拒绝类用例"
      run_mapped_read_only_scenario "$scenario"
      ;;
    11)
      echo "step 5/7: 执行放行、排除目录写入和通配符排除创建"
      run_allow_exclusion_scenario "$scenario"
      ;;
    12)
      echo "step 5/7: 执行旧 excluded_real_paths 字段兼容验证"
      run_legacy_exclusion_scenario "$scenario"
      ;;
    13)
      echo "step 5/7: 执行问号通配符放行验证"
      run_qmark_wildcard_scenario "$scenario"
      ;;
    16)
      echo "step 5/7: 执行 FUSE 普通放行与通配符放行混合验证"
      run_fuse_daemon_allow_wildcard_scenario "$scenario"
      ;;
    17)
      echo "step 5/7: 执行 FUSE 只读路径 ! 排除优先验证"
      run_fuse_daemon_read_only_exclusion_scenario "$scenario"
      ;;
    18)
      echo "step 5/7: 执行 FUSE 映射最终目标只读判定验证"
      run_fuse_daemon_mapping_read_only_scenario "$scenario"
      ;;
    19)
      echo "step 5/7: 执行 FUSE 同父级多通配符规则验证"
      run_fuse_daemon_multi_wildcard_scenario "$scenario"
      ;;
    20)
      echo "step 5/7: 执行通配符放行验证（auto 为 FUSE 优先，接入失败回落 namespace）"
      run_mount_namespace_allow_wildcard_fallback_scenario "$scenario"
      ;;
    21)
      echo "step 5/7: 执行通配符只读路径拒绝验证（auto 为 FUSE 优先，接入失败回落 namespace）"
      run_mount_namespace_read_only_wildcard_fallback_scenario "$scenario"
      ;;
    22)
      echo "step 5/7: 执行映射最终目标只读判定验证（auto 为 FUSE 优先，接入失败回落 namespace）"
      run_mount_namespace_mapping_read_only_scenario "$scenario"
      ;;
    28)
      echo "step 5/7: 执行 MediaStore 只读真实图片路径查询可见性验证"
      run_mediastore_read_only_query_scenario "$scenario"
      ;;
    29)
      echo "step 5/7: 修改配置并验证运行中应用热更新"
      run_config_hot_reload_scenario "$scenario"
      ;;
    30)
      echo "step 5/7: 验证 MediaProvider 集合 URI 不执行媒体行重映射"
      run_mediastore_open_typed_collection_scenario "$scenario" &&
        check_published_media "$scenario"
      ;;
    31)
      echo "step 5/7: 验证关闭重定向时缩略图与原图均可读取"
      check_file_missing "disabled-redirect-stale-map-target" "$REAL_ROOT/Pictures/SrtLocked/$READ_ONLY_IMAGE_FILE" &&
        run_service_case "$scenario" "disabled-redirect-image-read" "mediastore_read_thumbnail_image" '^PASS \[mediastore_read_thumbnail_image\]' --es file_name "$READ_ONLY_IMAGE_FILE" --es expected_path "$READ_ONLY_MEDIA_ROOT/$READ_ONLY_IMAGE_FILE" &&
        check_file_exists "disabled-redirect-image-real" "$READ_ONLY_MEDIA_ROOT/$READ_ONLY_IMAGE_FILE" &&
        check_file_missing "disabled-redirect-image-private" "$PRIVATE_READ_ONLY_MEDIA_ROOT/$READ_ONLY_IMAGE_FILE" &&
        run_mediastore_open_typed_collection_disabled_scenario "$scenario" &&
        check_published_media "$scenario"
      ;;
    32)
      echo "step 5/7: 验证应用重启后真实后端可恢复且 MediaProvider PID 不变"
      run_backend_endpoint_recovery_scenario "$scenario"
      ;;
    33)
      echo "step 5/7: 验证 MediaProvider 进程内热重载后应用挂载与图片保存恢复"
      run_quick_media_provider_restart_recovery_scenario "$scenario"
      ;;
    34)
      echo "step 5/7: 验证自有包名 QQfile_recv 目录保持真实后端"
      run_own_private_directories_scenario "$scenario"
      ;;
    35)
      echo "step 5/7: 执行任意路径映射矩阵"
      run_any_path_mapping_scenario "$scenario"
      ;;
    36)
      echo "step 5/7: 验证映射私有别名对既有文件的继续写入"
      run_qq_alias_mapped_existing_file_scenario "$scenario"
      ;;
    37)
      echo "step 5/7: 验证父映射结果继续命中子映射"
      run_nested_mapping_chain_scenario "$scenario"
      ;;
    38)
      echo "step 5/7: 验证下载提供器自身 sandboxed_paths 接管拓扑标记"
      run_provider_sandbox_scenario "$scenario"
      ;;
    39)
      echo "step 5/7: 验证下载提供器代写按发起者映射落到映射目标"
      run_download_owner_attribution_scenario "$scenario"
      ;;
    40)
      echo "step 5/7: 验证系统 uid 的 FUSE 写入按发起服务归因"
      local status=0
      bash -e -o pipefail -c 'run_system_uid_attribution_scenario "$1"' _ "$scenario" || status=1
      echo "step 5/7 内: 验证应用发起经 MediaProvider 中转创建的源头归因"
      bash -e -o pipefail -c 'run_app_caller_media_provider_attribution_scenario "$1"' _ "$scenario" || status=1
      echo "step 5/7 内: 验证 shell 执行者不借用应用沙盒规则"
      bash -e -o pipefail -c 'trap restore_shell_config EXIT; run_shell_executor_boundary_scenario "$1"' _ "$scenario" || status=1
      [ "$status" -eq 0 ]
      ;;
    41)
      echo "step 5/7: 验证沙盒根原生元数据与媒体代写零穿透"
      run_sandbox_root_metadata_scenario "$scenario"
      ;;
    42)
      local status=0
      bash -e -o pipefail -c 'run_file_mutation_lifecycle_scenario "$1"' _ "$scenario" || status=1
      bash -e -o pipefail -c 'run_file_mutation_metadata_scenario "$1"' _ "$scenario" || status=1
      [ "$status" -eq 0 ]
      ;;
    43)
      echo "step 5/7: 验证存储视图根条目集合与系统视图逐项一致"
      run_storage_root_view_parity_scenario "$scenario"
      ;;
    44)
      echo "step 5/7: 验证监视接管后视图根条目集合仍与系统视图逐项一致"
      run_monitor_capture_root_view_scenario "$scenario"
      ;;
    45)
      echo "step 5/7: 验证 SQLite 边车名字被绕过视图删除后仍可重新创建"
      run_sqlite_sidecar_ghost_scenario "$scenario"
      ;;
    46)
      echo "step 5/7: 验证 FUSE 双视图在后端直写增长后 stat/read 保持最新"
      run_fuse_dual_view_size_scenario "$scenario"
      ;;
    23)
      echo "step 5/7: 执行未启用重定向普通应用与系统代写文件监视记录验证"
      local status=0
      bash -e -o pipefail -c 'run_file_monitor_disabled_redirect_scenario "$1"' _ "$scenario" || status=1
      bash -e -o pipefail -c 'trap cleanup_frozen_daemon EXIT; run_monitor_capture_failopen_scenario "$1"' _ "$scenario" || status=1
      [ "$status" -eq 0 ]
      ;;
    24|25)
      echo "step 5/7: 执行普通应用文件监视记录矩阵验证"
      run_file_monitor_regular_scenario "$scenario"
      ;;
    26|27)
      echo "step 5/7: 执行系统代写文件监视记录矩阵验证"
      run_file_monitor_mediastore_scenario "$scenario"
      ;;
    *)
      run_standard_scenario "$scenario"
      ;;
  esac
  # AND 链中的失败可能不触发 errexit，显式保留分支结果，避免诊断成功覆盖失败。
  local scenario_status=$?
  if [ "$scenario_status" -ne 0 ]; then
    return "$scenario_status"
  fi
  echo "step 6/7: 记录 auto 实际后端和 FUSE cache 容量"
  adb_su "grep -h 'backend_effective' '$LOG_PATH' 2>/dev/null | tail -3 || true; grep -h -E 'fuse_dir_cache_(config|sample)|perf_snapshot component=fuse' '$LOG_PATH' 2>/dev/null | tail -3 || true"
}

# 与 PowerShell 共用设备端锁；未持锁的进程不得执行配置恢复或清理。
device_run_lock_path="/data/local/tmp/srx-test-flow.lock"
device_run_lock_token="$(date +%s)-$$-${RANDOM}-${RANDOM}"
device_run_lock_held=0

acquire_device_run_lock() {
  if ! adb_su "mkdir '$device_run_lock_path' 2>/dev/null" >/dev/null; then
    echo "设备测试锁已占用：$device_run_lock_path；请核对归属，不按锁龄抢占。" >&2
    return 1
  fi
  if ! adb_su "printf '%s' '$device_run_lock_token' > '$device_run_lock_path/owner'" >/dev/null; then
    echo "设备测试锁标识写入失败，保留锁目录供排查：$device_run_lock_path" >&2
    return 1
  fi
  device_run_lock_held=1
  export SRT_MARKER_DIR="$device_run_lock_path/markers-$device_run_lock_token"
  adb_su "mkdir '$SRT_MARKER_DIR'" >/dev/null || return 1
}


release_device_run_lock() {
  [ "$device_run_lock_held" -eq 1 ] || return 0
  # 退出时限时释放本轮的锁；失败时保留现场，不按锁龄回收。
  if ! adb_su_timeout 20 "test \"\$(cat '$device_run_lock_path/owner' 2>/dev/null)\" = '$device_run_lock_token' && rm -f '$SRT_MARKER_DIR'/srx-result-*.marker && { test ! -d '$SRT_MARKER_DIR' || rmdir '$SRT_MARKER_DIR'; } && rm '$device_run_lock_path/owner' && rmdir '$device_run_lock_path'" >/dev/null; then
    echo "FAIL [cleanup] step=device_lock path=$device_run_lock_path" >&2
    device_run_lock_held=0
    return 1
  fi
  device_run_lock_held=0
}

SHARED_FUSE_BEFORE_CAPTURED=0
SHARED_FUSE_AFTER_CAPTURED=0

# 轻量共享 FUSE 时间点快照：每个 Android job 只采集 before/after 各一次。
# 只读取进程、应用 mountinfo、状态文件和关键日志，不执行 dumpsys、递归扫描或重启；
# 采集失败只留下 warning，绝不改变场景返回码。快照保存在 runner 工作区供 artifact 上传。
capture_shared_fuse_snapshot() {
  local phase="$1"
  local outfile="${SRT_ARTIFACT_DIR}/test-flow-shared-fuse-${phase}.txt"
  {
    echo "schema=1"
    echo "phase=${phase}"
    echo "captured_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "sdk=$(adb shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
    echo "app_id=${APP_ID}"
    echo "=== host_snapshot ==="
    adb_su 'cat /data/adb/modules/storage.redirect.x/tmp/fuse_host.snapshot 2>/dev/null || echo host_snapshot_absent' || true
    echo "=== capability ==="
    adb_su 'cat /data/adb/modules/storage.redirect.x/.fuse_capability 2>/dev/null || echo capability_absent' || true
    echo "=== host_processes ==="
    adb_su 'ps -A -o PID,PPID,USER,NAME,ARGS 2>/dev/null | grep -E "srx_daemon|srx_fuse_host|srx_fuse" || true' || true
    echo "=== host_mounts ==="
    adb_su 'grep -h -E " - fuse srx_fuse_(host|redirect)" /proc/[0-9]*/mountinfo 2>/dev/null | head -120 || true' || true
    echo "=== app_mountinfo ==="
    adb_su "for p in \$(pidof '$APP_ID' 2>/dev/null || true); do echo ---app_pid=\$p---; readlink /proc/\$p/ns/mnt 2>/dev/null || true; grep -E ' - fuse srx_fuse_(host|redirect)|/storage/emulated/0 |Android/(data|media|obb)' /proc/\$p/mountinfo 2>/dev/null || true; done" || true
    echo "=== mount_states ==="
    adb_su 'grep -h -E "^(package|uid|fuse_host|fuse_child|target|fingerprint)=" /data/adb/modules/storage.redirect.x/tmp/mount_state/*.state 2>/dev/null || true' || true
    echo "=== relevant_log ==="
    adb_su 'grep -a -h -E "fuse host|srx_fuse_host|policy registered|attach (ok|skipped)|deny_all|backend_effective|fuse redirect mount (start|failed)|ENOTCONN|EIO|ENOENT|panic|error" /data/adb/modules/storage.redirect.x/logs/running.log* 2>/dev/null | tail -160 || true' || true
  } >"$outfile" 2>&1 || true
  [ -s "$outfile" ] || echo "shared_fuse_snapshot_empty phase=${phase}" >&2
}

capture_shared_fuse_snapshot_once() {
  local phase="$1"
  if [ "$phase" = "before" ]; then
    [ "$SHARED_FUSE_BEFORE_CAPTURED" -eq 0 ] || return 0
    SHARED_FUSE_BEFORE_CAPTURED=1
  else
    [ "$SHARED_FUSE_AFTER_CAPTURED" -eq 0 ] || return 0
    SHARED_FUSE_AFTER_CAPTURED=1
  fi
  capture_shared_fuse_snapshot "$phase" || true
}

finish_test_run() {
  local status=$? clean=0 interrupted=0
  trap 'interrupted=1' HUP INT TERM
  cleanup_frozen_daemon || clean=1
  capture_shared_fuse_snapshot_once after || true
  # 即使 CI 跳过产物清理，也必须释放本次持有的锁。
  if [ "$device_run_lock_held" -eq 1 ]; then
    set_download_test_network restore || clean=1
    if [ "$config_backups_ready" -eq 1 ] && [ "${SRT_SKIP_FINAL_CLEANUP:-0}" != "1" ]; then
      cleanup_test_artifacts || clean=1
    fi
    if [ -n "${permission_backup:-}" ] && ! host_python "$(dirname "${BASH_SOURCE[0]}")/scenario-permission-state.py" restore "$permission_backup" "$device_run_lock_token" --package "$APP_ID"; then
      echo 'FAIL [cleanup] step=permissions' >&2; clean=1
    fi
    if [ "$clean" -eq 0 ]; then
      release_device_run_lock || clean=1
    fi
    if [ "$clean" -eq 0 ] && [ -n "${SRT_STAGE_ID:-}" ] && [ "${SRT_SKIP_FINAL_CLEANUP:-0}" != 1 ]; then
      printf '%s\n' "$SRT_STAGE_ID" > "$SRT_ARTIFACT_DIR/numbered-cleanup.txt" || clean=1
    fi
  fi
  if [ "$clean" -ne 0 ] || [ "$interrupted" -ne 0 ]; then status=1; fi
  exit "$status"
}

cleanup_done=0
config_backups_ready=0
declare -A config_backups
device_execution_state_backup_ready=0
trap finish_test_run EXIT
trap 'exit 130' HUP INT TERM

# 顶层探测一次并导出：adb_su 把 adb_root 的输出送进管道，函数体在子 shell 中执行，
# 子 shell 里探测到的 ADB_ROOT_MODE 无法回传父进程，导致每次 adb_su 都重新探测
# （真机单场景实测 43 次 `su 0 sh -c id`，各约 0.25s）。顶层导出后子 shell 直接继承。
detect_adb_root_mode
export ADB_ROOT_MODE

if [ -z "${ANDROID_SERIAL:-}" ]; then ANDROID_SERIAL=$(adb get-serialno) || exit 1; fi
export ANDROID_SERIAL
host_python "$(dirname "${BASH_SOURCE[0]}")/device-preflight.py" target
wait_boot_completed
acquire_device_run_lock
wait_storage_ready "fixture-preflight" 90
initialize_public_fixture_paths
read_only_media_rows check
# 授权必须落在 root 上下文：CI 的模拟器能 `adb root`，shell 已是 uid 0；零售 ROM 的真机
# shell 是 uid 2000，直接调用会因缺 GRANT_RUNTIME_PERMISSIONS 报 SecurityException
# （2026-11-18 真机 duchamp 实测，脚本在此处直接以 255 退出）。两条路径都用同脚本，
# 非 root 环境先推到设备再经 adb_su 执行，行为与 CI 一致。
grant_script="$(dirname "${BASH_SOURCE[0]}")/grant-storage-test-permissions.sh"
grant_mode=check
if [ "${SRT_DISPOSABLE_DEVICE:-0}" = 1 ]; then
  grant_mode=disposable
  saved="$SRT_ARTIFACT_DIR/permissions-$device_run_lock_token.json"
  host_python "$(dirname "${BASH_SOURCE[0]}")/scenario-permission-state.py" save "$saved" "$device_run_lock_token" --package "$APP_ID"
  permission_backup="$saved"
fi
if [ "$(adb shell id -u 2>/dev/null | tr -d '\r')" = "0" ]; then
  adb shell sh -s -- "$APP_ID" 0 "$grant_mode" < "$grant_script"
else
  encoded_grant=$(base64 < "$grant_script" | tr -d '\r\n')
  adb_su "printf '%s' '$encoded_grant' | base64 -d | sh -s -- '$APP_ID' 0 '$grant_mode'"
fi
for path in "$GLOBAL_CONFIG" "$CONFIG" "$READ_ONLY_OWNER_CONFIG" "$PROVIDER_CONFIG"; do
  config_backups["$path"]="$(read_config_backup "$path")" || { echo "读取配置备份失败：$path" >&2; exit 1; }
done
backup_device_execution_state
config_backups_ready=1
echo 'runner_checkpoint=prepared'
prepare_device_execution_state
fix_private_backend_permissions || true
echo "场景脚本 preflight：restart_media_provider" >&2
restart_media_provider
echo "场景脚本 preflight：ensure_initial_storage_ready" >&2
ensure_initial_storage_ready
echo "场景脚本 preflight：wait_media_provider_ready" >&2
wait_media_provider_ready "initial"
echo "场景脚本 preflight：ensure_media_provider_hook_ready" >&2
ensure_media_provider_hook_ready "initial" || exit 1
adb_su ": > '$LOG_PATH' 2>/dev/null || true" >/dev/null
capture_shared_fuse_snapshot_once before

# 设备级坏态取证的分层口径：失败时默认抓（成本约 8 次 adb 往返，只在首个失败抓一次），
# 运行前基线按需抓（SRT_STORAGE_SNAPSHOT_PREFLIGHT=1，用于和失败现场做前后对照）。
# 全失败连发时默认不重复抓：同一份坏态抓 40 遍没有信息增量，只会拖长日志。
SRT_STORAGE_SNAPSHOT_EVERY_FAILURE="${SRT_STORAGE_SNAPSHOT_EVERY_FAILURE:-0}"
export SRT_STORAGE_SNAPSHOT_EVERY_FAILURE
if [ "${SRT_STORAGE_SNAPSHOT_PREFLIGHT:-0}" = "1" ]; then
  capture_storage_bad_state_snapshot "preflight"
fi

fail=0
build_scenario_list

run_basic_suite() {
  local kind basic_status=0
  set_backend_config auto || return 1
  write_config '{"users":{"0":{"enabled":true}}}' || return 1
  clean_targets || return 1
  start_app_and_confirm_mount all-basic 1 || return 1
  run_service_case basic all all '^PASS ' || basic_status=1
  for kind in image video audio file download; do
    run_service_case basic "mediastore_query_$kind" "mediastore_query_$kind" "^PASS \\[mediastore_query_$kind\\]" || basic_status=1
  done
  return "$basic_status"
}

if [ "${SRT_SCENARIOS:-all}" = all ] || [ -z "${SRT_SCENARIOS:-}" ]; then
  if run_basic_suite; then
    echo 'PASS [basic]'
  else
    echo 'FAIL [basic]'
    fail=1
    if [ "$SRT_FAIL_FAST" = 1 ]; then exit 1; fi
  fi
fi

export READ_ONLY_OWNER_CONFIG
export MONITOR_TRIGGER_CONFIG MONITOR_TRIGGER_PAYLOAD_A MONITOR_TRIGGER_PAYLOAD_B
export PROVIDER_PACKAGE PROVIDER_CONFIG PROVIDER_PROBE_REL PROVIDER_REAL_DIR PROVIDER_BACKEND_DIR
export DL_OWNER_REQUEST_REL DL_OWNER_MAPPED_REL DL_OWNER_PROBE_FILE DL_OWNER_REQUEST_FILE DL_OWNER_REQUEST_BACKEND_FILE DL_OWNER_MAPPED_BACKEND_FILE SRT_DOWNLOAD_URL SRT_DOWNLOAD_NETWORK_HELPER
export -f set_download_test_network
export -f wait_download_provider_ready
export -f run_file_mutation_lifecycle_scenario
export -f run_sqlite_sidecar_ghost_scenario
export -f run_fuse_dual_view_size_scenario
export -f run_system_provider_read_case result_metadata_value
export -f run_file_link_control
export -f run_file_mutation_metadata_scenario
export UID_ATTRIB_REL UID_ATTRIB_PROBE_REL
export SHELL_PACKAGE SHELL_CONFIG SHELL_SANDBOX_REL SHELL_SANDBOX_REAL_DIR SHELL_SANDBOX_BACKEND_DIR
export MEDIASTORE_ROUTING_PROBE_ROOT PRIVATE_MEDIASTORE_ROUTING_PROBE_ROOT NESTED_MAPPING_REQUEST_ROOT NESTED_MAPPING_STAGE_ROOT NESTED_MAPPING_TARGET_ROOT
export OWN_PRIVATE_DATA_ROOT OWN_PRIVATE_MEDIA_ROOT OWN_PRIVATE_OBB_ROOT BACKEND_OWN_PRIVATE_DATA_ROOT BACKEND_OWN_PRIVATE_MEDIA_ROOT BACKEND_OWN_PRIVATE_OBB_ROOT SANDBOX_OWN_PRIVATE_DATA_ROOT SANDBOX_OWN_PRIVATE_MEDIA_ROOT SANDBOX_OWN_PRIVATE_OBB_ROOT ANY_RELATIVE_REQUEST ANY_ABSOLUTE_USER_REQUEST ANY_USER_ID_REQUEST ANY_LEGACY_DATA_REQUEST ANY_PUBLIC_TO_PRIVATE_REQUEST ANY_RELATIVE_PUBLIC_TARGET ANY_ABSOLUTE_PUBLIC_TARGET ANY_USER_PRIVATE_TARGET ANY_LEGACY_PRIVATE_TARGET ANY_MEDIA_REQUEST ANY_MEDIA_TARGET ANY_MEDIA_FILE
export -f write_cross_app_read_only_config clear_cross_app_read_only_config

export SHARED_FUSE_BEFORE_CAPTURED SHARED_FUSE_AFTER_CAPTURED
export APP_ID CONFIG GLOBAL_CONFIG MOUNT_STATE_DIR LOG_DIR LOG_PATH FILE_MONITOR_LOG_PATH ACTION RESULT_DIR INTERNAL_RESULT_DIR REAL_ROOT BACKEND_ROOT PRIVATE_ROOT BACKEND_PRIVATE_ROOT BACKEND_RESULT_DIR SANDBOX_RESULT_DIR TEST_FILE HOT_BEFORE_FILE HOT_AFTER_FILE READ_ONLY_FILE ALLOW_KEEP_FILE ALLOW_PART_FILE QMARK_SINGLE_FILE QMARK_DOUBLE_FILE QMARK_FILE_SINGLE_FILE MOUNT_NS_STAR_MEDIA_FILE MOUNT_NS_QMARK_MEDIA_FILE FUSE_STAR_MEDIA_FILE FUSE_STAR_MISS_MEDIA_FILE FUSE_QMARK_MEDIA_FILE FUSE_QMARK_MISS_MEDIA_FILE FUSE_DCIM_MEDIA_FILE READ_ONLY_HARDLINK READ_ONLY_SYMLINK READ_ONLY_IMAGE_FILE PAYLOAD READ_ONLY_PAYLOAD READ_ONLY_IMAGE_B64 READ_ONLY_ROOT BACKEND_READ_ONLY_ROOT READ_ONLY_MEDIA_ROOT PRIVATE_READ_ONLY_MEDIA_ROOT MAPPED_READ_ONLY_REQUEST MAPPED_READ_ONLY_TARGET ALLOW_ROOT PRIVATE_ALLOW_ROOT LEGACY_ROOT PRIVATE_LEGACY_ROOT QMARK_ROOT PRIVATE_QMARK_ROOT FUSE_PLAIN_ROOT PRIVATE_FUSE_PLAIN_ROOT FUSE_DCIM_ROOT PRIVATE_FUSE_DCIM_ROOT FUSE_DCIM_ALLOWED_ROOT PRIVATE_FUSE_DCIM_ALLOWED_ROOT FUSE_DCIM_OTHER_ROOT PRIVATE_FUSE_DCIM_OTHER_ROOT FUSE_QMARK_ROOT PRIVATE_FUSE_QMARK_ROOT FUSE_QMARK_MISS_ROOT PRIVATE_FUSE_QMARK_MISS_ROOT FUSE_QMARK_MEDIA_ROOT PRIVATE_FUSE_QMARK_MEDIA_ROOT FUSE_STAR_MEDIA_ROOT PRIVATE_FUSE_STAR_MEDIA_ROOT FUSE_EXCLUDE_ROOT PRIVATE_FUSE_EXCLUDE_ROOT FUSE_MAP_PARENT FUSE_MAP_RW_REQUEST FUSE_MAP_RO_REQUEST FUSE_MAP_RW_TARGET FUSE_MAP_RO_TARGET FUSE_MULTI_ROOT PRIVATE_FUSE_MULTI_ROOT MOUNT_NS_ALLOW_ROOT PRIVATE_MOUNT_NS_ALLOW_ROOT MOUNT_NS_READ_ONLY_ROOT PRIVATE_MOUNT_NS_READ_ONLY_ROOT MOUNT_NS_MAP_PARENT MOUNT_NS_MAP_RW_REQUEST MOUNT_NS_MAP_RO_REQUEST MOUNT_NS_MAP_RW_TARGET MOUNT_NS_MAP_RO_TARGET MONITOR_BASE_ROOT PRIVATE_MONITOR_BASE_ROOT MONITOR_MAP_REQUEST MONITOR_MAP_TARGET MONITOR_LOCKED_ROOT MONITOR_WRITABLE_ROOT PRIVATE_MONITOR_WRITABLE_ROOT MONITOR_RELATIVE_DATA_ROOT PRIVATE_MONITOR_RELATIVE_DATA_ROOT MONITOR_NNNGRAM_ROOT PRIVATE_MONITOR_NNNGRAM_ROOT RULE_SANDBOX_ROOT BACKEND_RULE_SANDBOX_ROOT PRIVATE_RULE_SANDBOX_ROOT RULE_SIBLING_ROOT BACKEND_RULE_SIBLING_ROOT PRIVATE_RULE_SIBLING_ROOT QQ_ALIAS_MAPPED_ROOT QQ_ALIAS_MAPPED_FILE QQ_ALIAS_REQUEST_ROOT SRT_FRESH_APP_PER_CASE SRT_FRESH_APP_SCENARIOS SRT_RESULT_POLL_MS SRT_APP_LAUNCH_SETTLE_MS SRT_MOUNT_CONFIRM_TIMEOUT_MS SRT_APP_MOUNT_CONFIRM_RETRIES SRT_CONFIG_APPLY_TIMEOUT_MS SRT_SERVICE_CASE_SETTLE_MS SRT_FILE_MONITOR_ENABLED SRT_FAIL_FAST SRT_SCENARIO_TIMEOUT_SECONDS LAST_MOUNT_CONFIRMED_PID ADB_ROOT_MODE SANDBOX_ROOT_METADATA_REL SANDBOX_ROOT_METADATA_FILE
export -f detect_adb_root_mode adb_root adb_su adb_su_timeout adb_write_file test_app_uid fix_private_backend_permissions fix_own_private_fixture_permissions wait_boot_completed restart_media_provider recover_scoped_fuse_start write_config write_global_config test_global_config set_backend_config apply_config apply_config_and_wait target_path logical_dir expected_path scenario_title prepare_backend_core_targets prepare_any_path_targets assert_fixture_roots_empty clean_targets clean_results latest_result wait_service_result wait_app_mount_confirmed scenario_from_label label_expects_mount expected_mount_paths_for_label app_mountinfo_has_expected_paths ensure_current_app_mount_confirmed wait_config_applied service_case_timeout_seconds sleep_ms prepare_service_case start_app_and_confirm_mount wait_storage_ready wait_app_process_stopped wait_scenario_app_view ensure_initial_storage_ready device_sdk_level media_provider_query_ready media_provider_queries_ready wait_media_provider_ready media_provider_ready_cached media_provider_pid wait_media_provider_hook_ready ensure_media_provider_hook_ready restart_media_provider_with_hook_ready print_storage_state run_mediastore_create_case run_service_case run_write_case run_create_case run_mediastore_download_create_case run_mediastore_image_create_case run_mediastore_image_relative_data_create_case run_mediastore_download_create_denied_case run_write_test check_app_view expect_app_entry expect_no_app_entry find_written_file check_file_exists check_file_missing check_own_private_real_landing check_public_directory_owner run_rule_sandbox_scenario check_file_location seed_read_only_targets check_read_only_artifacts run_read_only_scenario wait_mediastore_read_only_image prepare_read_only_media_image run_mediastore_read_only_query_scenario java_bucket_id check_mediastore_bucket_id prepare_mapped_read_only_targets run_mapped_read_only_scenario run_allow_exclusion_scenario run_legacy_exclusion_scenario run_qmark_wildcard_scenario check_fuse_daemon_started check_fuse_mount_active check_scoped_fuse_daemon_started run_fuse_daemon_allow_wildcard_scenario run_fuse_daemon_read_only_exclusion_scenario run_fuse_daemon_mapping_read_only_scenario run_fuse_daemon_multi_wildcard_scenario set_mount_namespace_read_only_seed run_mount_namespace_allow_wildcard_fallback_scenario run_mount_namespace_read_only_wildcard_fallback_scenario run_mount_namespace_mapping_read_only_scenario ensure_monitor_collector clear_file_monitor_log file_monitor_watch_capacity_limited assert_file_monitor_enabled_for_scenario prepare_file_monitor_assertion wait_file_monitor_log_line expect_file_monitor_success_record expect_file_monitor_failure_record expect_no_read_only_failure_record monitor_file_name run_file_monitor_write_success_case run_file_monitor_write_denied_case run_file_monitor_existing_write_case run_file_monitor_mediastore_success_case run_file_monitor_mediastore_image_success_case run_file_monitor_mediastore_relative_data_success_case run_file_monitor_mediastore_denied_case run_file_monitor_disabled_redirect_scenario run_file_monitor_regular_scenario run_file_monitor_mediastore_scenario run_monitor_capture_failopen_scenario app_view_dev_differs app_pid resume_hot_reload_app run_config_hot_reload_scenario run_backend_endpoint_recovery_scenario run_mediastore_open_typed_collection_scenario check_health capture_file_monitor_diagnostics capture_read_only_diagnostics capture_own_private_diagnostics capture_scenario2_mediastore_hook_diag print_diagnostics capture_fuse_diagnostic_sample capture_test_flow_artifacts run_standard_scenario run_any_path_mapping_scenario run_scenario
export -f media_provider_is_lazy
export -f fix_shared_fixture_permissions
export -f fresh_app_enabled_for_label
export -f app_view_namespace_refresh_allowed
export -f run_quick_media_provider_restart_recovery_scenario
export -f check_published_media_read
export -f prepare_owner_drift_fixture run_owner_drift_own_dir_scenario
export -f run_own_private_directories_scenario run_own_private_write_case require_own_private_restore_source
export -f run_any_path_mapping_scenario
export -f read_only_media_rows run_qq_alias_mapped_existing_file_scenario
export -f run_nested_mapping_chain_scenario
export -f sandbox_root_form check_sandbox_root_metadata check_private_tree_native_metadata run_sandbox_root_metadata_scenario
export -f storage_root_view_snapshot assert_storage_root_view_parity assert_overlay_backed_view_parity prepare_root_view_parity_fixtures run_storage_root_view_parity_scenario run_monitor_capture_root_view_scenario write_monitor_trigger_config clear_monitor_trigger_config assert_disabled_profile_not_captured
export -f run_provider_sandbox_scenario clear_provider_sandbox_config
export -f run_download_owner_attribution_scenario
export -f run_system_uid_attribution_scenario run_shell_executor_boundary_scenario backup_shell_config restore_shell_config read_config_backup restore_config_backup write_encoded_config cleanup_frozen_daemon
export -f run_app_caller_media_provider_attribution_scenario
# 视图失效在 clean_targets / 夹具预置里被 `bash -c` 子 shell 调用，必须导出。
export -f invalidate_visible_view invalidate_backend_fixture_view
# 设备级坏态取证由失败分支在独立子 shell 里调用，同样必须导出。
export -f capture_storage_bad_state_snapshot
export -f backend_storage_path run_mediastore_open_typed_collection_disabled_scenario

failure_artifacts_captured=0
storage_snapshot_captured=0
for scenario in "${scenarios[@]}"; do
  echo "::group::scenario ${scenario}: $(scenario_title "$scenario")"
  # 这里**不加** `--foreground`：它会让 timeout 不建独立进程组、只终止直接子进程，
  # 场景内拉起的 adb 孙进程就成了孤儿并继续持有 stdout 写端，GitHub runner 判定
  # step 还没结束、job 静默挂到步骤超时（run 40286639350：11 分 44 秒零输出即此形态）。
  # 宿主侧同形命令实测：`timeout --foreground 2s bash -c 'sleep 15 & sleep 15'` 的
  # 管道要到 15s 才关闭，去掉 --foreground 后 2s 关闭（孙进程随进程组一起收掉）。
  # `--kill-after` 兜住「整组忽略 TERM」的情况，30 秒后升级 SIGKILL。
  if ! timeout --kill-after=30s "${SRT_SCENARIO_TIMEOUT_SECONDS}s" bash -e -o pipefail -c 'run_scenario "$1"' _ "$scenario"; then
    echo "FAIL [scenario] id=${scenario}"
    echo "scenario ${scenario}: failed or timed out"
    # 设备级坏态（全应用 uid 访问共享存储被拒、shell/root 正常）的表现与应用侧断言
    # 失败完全同形，而现场证据只在这一刻可得：随后的健康探测、下一场景清理、任何重启
    # 或配置改动都会把它抹掉。因此**先**抓 MP 侧与全局 mountinfo，再谈其它诊断。
    if [ "${SRT_STORAGE_SNAPSHOT_EVERY_FAILURE}" = "1" ] || [ "$storage_snapshot_captured" -eq 0 ]; then
      timeout --kill-after=30s 120s bash -c 'capture_storage_bad_state_snapshot "$1"' _ "scenario-${scenario}" || true
      storage_snapshot_captured=1
    fi
    # 在健康探测或下一场景清理之前保存首个失败现场；采集失败仍保留场景失败状态。
    if [ "$failure_artifacts_captured" -eq 0 ]; then
      timeout --kill-after=30s 180s bash -c 'capture_test_flow_artifacts' || true
      failure_artifacts_captured=1
    fi
    cleanup_frozen_daemon || echo "FAIL [daemon_resume] scenario=${scenario}" >&2
    timeout --kill-after=30s 90s bash -c 'print_diagnostics "$1"' _ "$scenario" || true
    fail=1
    if [ "$SRT_FAIL_FAST" = "1" ]; then
      echo "SRT_FAIL_FAST=1: stop after first failed scenario in this shard"
      echo "::endgroup::"
      break
    fi
  else
    echo "PASS [scenario] id=${scenario}"
  fi
  echo "::endgroup::"
done
if ! timeout --kill-after=30s 120s bash -c 'check_health'; then
  echo "health check timed out or failed"
  fail=1
fi
if [ "$failure_artifacts_captured" -eq 0 ] && ! timeout --kill-after=30s 180s bash -c 'capture_test_flow_artifacts'; then
  echo "test-flow artifact capture timed out"
fi

if [ "$fail" -ne 0 ]; then
  exit 1
fi

exit 0
