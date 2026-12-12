#!/system/bin/sh
set -eu
mode=$1 app=$2 lock=$3
case "$app" in ''|*[!a-zA-Z0-9_.]*) exit 2;; esac
parent="/storage/emulated/0/Android/media/$app"
backend="/data/media/0/Android/media/$app"
marker="$lock/sidecar-fixture"
name=""

cleanup() {
  [ -f "$marker" ] || return 0
  name=$(cat "$marker") || return 1
  case "$name" in srt_sidecar_ghost.*) ;; *) return 1;; esac
  case "$name" in *[!a-zA-Z0-9._]*) return 1;; esac
  for root in "$parent" "$backend"; do
    rm -f "$root/$name" "$root/$name-journal" || return 1
  done
  rm -f "$marker"
}

case "$mode" in cleanup) cleanup; exit;; *) exit 2;; esac
