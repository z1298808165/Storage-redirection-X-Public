#!/system/bin/sh
set -eu
mode=$1 app=$2 lock=$3
case "$app" in ''|*[!a-zA-Z0-9_.]*) exit 2;; esac
parent="/storage/emulated/0/Android/media/$app"
backend="/data/media/0/Android/media/$app"
marker="$lock/sidecar-fixture"
db=srt_sidecar_ghost.db

cleanup() {
  [ -f "$marker" ] || return 0
  name=$(cat "$marker") || return 1
  case "$name" in SrtSidecarGhost.????????) ;; *) return 1;; esac
  case "$name" in *[!a-zA-Z0-9.]*) return 1;; esac
  for dir in "$parent/$name" "$backend/$name"; do
    [ ! -L "$dir" ] || return 1
    rm -f "$dir/$db" "$dir/$db-journal" || return 1
    if [ -d "$dir" ]; then rmdir "$dir" || return 1; fi
  done
  rm -f "$marker"
}

case "$mode" in cleanup) cleanup; exit;; run) ;; *) exit 2;; esac
[ -d "$lock" ] && [ ! -e "$marker" ] || exit 1
mkdir -p "$parent"
view=$(mktemp -d "$parent/SrtSidecarGhost.XXXXXXXX")
name=${view##*/}
printf '%s\n' "$name" > "$marker" || { rmdir "$view"; exit 1; }
trap 'rc=$?; trap - EXIT; cleanup || rc=1; exit "$rc"' EXIT
trap 'exit 1' HUP INT TERM
: > "$view/$db"
: > "$view/$db-journal"
test -f "$view/$db-journal" && test -f "$backend/$name/$db-journal" || exit 1
rm "$backend/$name/$db-journal"
test ! -e "$backend/$name/$db-journal"
echo "ghost-state-established"
: > "$view/$db-journal"
test -f "$backend/$name/$db-journal"
