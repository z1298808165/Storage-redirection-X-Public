#!/usr/bin/env bash
set -euo pipefail

export ANDROID_SERIAL="emulator-$EMULATOR_PORT"
if [[ "${1:-}" == --upgrade ]]; then
  : "${SRT_UPGRADE_CLONE:?}" "${ANDROID_AVD_HOME:?}" "${ADB_SERVER_SOCKET:?}"
  clone=$(realpath "$SRT_UPGRADE_CLONE")
  [[ "$(realpath "$ANDROID_AVD_HOME/$AVD_NAME.avd")" == "$clone" ]]
  [[ "$ADB_SERVER_SOCKET" =~ ^tcp:([0-9]+)$ && "${BASH_REMATCH[1]}" != 5037 ]]
  [[ "$(sed -n 's/^path=//p' "$ANDROID_AVD_HOME/$AVD_NAME.ini" | tr -d '\r')" == "$clone" ]]
  disk=$(stat -Lc '%d:%i' "$clone/userdata-qemu.img")
fi
# ADB 扫描的是控制台相邻的传输端口。启动服务前校正本轮的扫描范围。
if [[ -n "${ADB_LOCAL_TRANSPORT_MAX_PORT:-}" ]] && (( ADB_LOCAL_TRANSPORT_MAX_PORT < EMULATOR_PORT + 1 )); then
  export ADB_LOCAL_TRANSPORT_MAX_PORT=$((EMULATOR_PORT + 1))
fi
timeout 15s adb start-server
emulator_pid=""
driver=""
cleanup() {
  local status=$?
  if [ -n "$driver" ] && jobs -pr | grep -qx "$driver"; then
    kill "$driver" 2>/dev/null || true
    wait "$driver" 2>/dev/null || true
  fi
  if [ "$status" -eq 0 ] && ! timeout 30s adb -s "$ANDROID_SERIAL" shell sync; then
    echo "关闭模拟器前无法将测试清理结果写入磁盘。" >&2
    status=1
  fi
  if [ -n "$emulator_pid" ] && jobs -pr | grep -qx "$emulator_pid" &&
     [ "$(timeout 5s adb emu avd name 2>/dev/null | tr -d '\r' | head -n1)" = "$AVD_NAME" ]; then
    timeout 15s adb emu kill >/dev/null 2>&1 || true
  fi
  if [ -n "$emulator_pid" ] && jobs -pr | grep -qx "$emulator_pid"; then
    kill "$emulator_pid" >/dev/null 2>&1 || true
    for attempt in 1 2 3 4 5; do
      jobs -pr | grep -qx "$emulator_pid" || break
      sleep 1
    done
    if jobs -pr | grep -qx "$emulator_pid"; then
      kill -KILL "$emulator_pid" >/dev/null 2>&1 || true
    fi
    wait "$emulator_pid" 2>/dev/null || true
  fi
  return "$status"
}
trap 'cleanup || exit $?' EXIT

read -r -a options <<< "$EMULATOR_OPTIONS"
if [ "$DISABLE_HW_ACCEL" = true ] || { [ "$DISABLE_HW_ACCEL" = auto ] && { [ ! -r /dev/kvm ] || [ ! -w /dev/kvm ]; }; }; then
  options+=(-accel off)
fi
if command -v cygpath >/dev/null 2>&1; then
  for key in ANDROID_AVD_HOME ANDROID_USER_HOME ANDROID_EMULATOR_HOME; do
    if [[ -n "${!key:-}" ]]; then
      path=$(cygpath -am "${!key}")
      export "$key=$path"
    fi
  done
fi
emulator_log="$RUNNER_TEMP/avdlite-boot.log"
launch_guest() {
  "$ANDROID_HOME/emulator/emulator" -port "$EMULATOR_PORT" -avd "$AVD_NAME" "${options[@]}" </dev/null >> "$emulator_log" 2>&1 &
  emulator_pid=$!
}
launch_guest
deadline=$((SECONDS + BOOT_TIMEOUT))
while :; do
  if ! kill -0 "$emulator_pid" 2>/dev/null || [ "$SECONDS" -ge "$deadline" ]; then
    tail -100 "$emulator_log"
    timeout 10s adb devices -l >&2 || true
    if ! kill -0 "$emulator_pid" 2>/dev/null; then
      echo "AvdLite 进程提前退出。" >&2
    else
      echo "AvdLite 等待 $ANDROID_SERIAL 的 ADB 开机属性超时。" >&2
    fi
    exit 1
  fi
  if command -v cygpath >/dev/null 2>&1 && grep -qm1 'Unexpected error while creating: .*emu-last-feature-flags.protobuf.lock' "$emulator_log"; then
    tail -c 4096 "$emulator_log" >&2
    echo "模拟器无法创建 Android 用户目录锁文件。" >&2
    exit 1
  fi
  if [ "$(timeout 10s adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)" = 1 ]; then
    break
  fi
  sleep 2
done

page_size="$(timeout 15s adb shell getconf PAGE_SIZE | tr -d '\r')"
case "${AVD_PAGE_SIZE:-4k}" in
  4k) expected=4096 ;; 16k) expected=16384 ;; *) echo 'Unknown AvdLite page size' >&2; exit 1 ;;
esac
if [ "$page_size" != "$expected" ]; then
  echo "AvdLite 页大小错误：$page_size，期望 $expected。" >&2
  exit 1
fi
adb shell input keyevent 82
if [ "$DISABLE_ANIMATIONS" = true ]; then
  for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
    adb shell settings put global "$setting" 0.0
  done
fi
if [[ "${1:-}" == --upgrade ]]; then
  shift
  [[ "$(timeout 10 adb emu avd name | tr -d '\r' | head -n1)" == "$AVD_NAME" ]]
  control=$(mktemp -d "$RUNNER_TEMP/upgrade-control.XXXXXXXX")
  export SRT_UPGRADE_REBOOT_MARKER="$control/reboot"
  SRT_DISPOSABLE_DEVICE=1 python3 .github/tests/run-module-upgrade-test.py --serial "$ANDROID_SERIAL" --disposable --discard-guest-after-uninstall "$@" &
  driver=$!
  restarted=0
  pending=""
  pending_since=$SECONDS
  while kill -0 "$driver" 2>/dev/null; do
    request=$(cat "$SRT_UPGRADE_REBOOT_MARKER" 2>/dev/null || true)
    if [[ "$request" != "$pending" ]]; then
      pending=$request
      pending_since=$SECONDS
    fi
    if [[ "$restarted" == 0 && -n "$pending" && $((SECONDS - pending_since)) -ge 240 ]] &&
       kill -0 "$emulator_pid" 2>/dev/null; then
      completed=$(timeout 5 adb -s "$ANDROID_SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
      if [[ "$completed" != 1 && "$(stat -Lc '%d:%i' "$clone/userdata-qemu.img")" == "$disk" &&
            "$(cat "$SRT_UPGRADE_REBOOT_MARKER" 2>/dev/null)" == "$pending" ]]; then
        kill "$emulator_pid" || true
        for delay in {1..20}; do kill -0 "$emulator_pid" 2>/dev/null || break; sleep 1; done
        kill -KILL "$emulator_pid" 2>/dev/null || true
        wait "$emulator_pid" || true
      fi
    fi
    if ! kill -0 "$emulator_pid" 2>/dev/null; then
      if [[ "$restarted" == 1 || ! -s "$SRT_UPGRADE_REBOOT_MARKER" ||
            "$(stat -Lc '%d:%i' "$clone/userdata-qemu.img")" != "$disk" ]] ||
         timeout 5 adb -s "$ANDROID_SERIAL" get-state >/dev/null 2>&1; then
        kill "$driver" 2>/dev/null || true
        wait "$driver" || true
        exit 125
      fi
      wait "$emulator_pid" || true
      restarted=1
      cp "$SRT_UPGRADE_REBOOT_MARKER" "$control/restarted-from-boot"
      launch_guest
    fi
    sleep 1
  done
  wait "$driver"
else
  SRT_DISPOSABLE_DEVICE=1 bash .github/tests/run-android-test-flow.sh
fi
