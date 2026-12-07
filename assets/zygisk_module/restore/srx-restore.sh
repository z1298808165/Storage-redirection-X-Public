set -eu
config=$1
stage=${2:-}
mode=${3:-restore}
case "$mode" in restore|merge-apps|snapshot) ;; *) exit 2;; esac
items='apps global.json templates.json file_monitor_filters.json'
cd "$config" || exit 1
umask 077
exec 9>.srx-restore.lock
flock -n 0 <&9 || exit 75
txn=.srx-restore

if [ "$mode" = snapshot ]; then
  [ ! -e "$txn" ] && [ ! -L "$txn" ] || exit 75
  [ -d apps ] && [ ! -L apps ] && [ -r apps ] && [ -x apps ] || exit 1
  for file in global.json file_monitor_filters.json templates.json apps/*.json; do
    if [ ! -e "$file" ] && [ ! -L "$file" ]; then
      case "$file" in templates.json|'apps/*.json') continue;; esac
    fi
    [ -f "$file" ] && [ ! -L "$file" ] && [ -s "$file" ] || { echo "$file" >&2; exit 1; }
    encoded=$(base64 < "$file") || { echo "$file" >&2; exit 1; }
    printf '%s\t' "$file"
    printf '%s' "$encoded" | tr -d '\r\n'
    printf '\n'
  done
  exit 0
fi

owned() {
  [ -d "$1" ] && [ ! -L "$1" ] && [ "$(cat "$1/owner" 2>/dev/null)" = srx-config-restore-v1 ]
}

same() (
  left=$1 right=$2
  [ ! -L "$left" ] && [ ! -L "$right" ] || return 1
  left_meta=$(stat -c '%a:%u:%g' "$left") && right_meta=$(stat -c '%a:%u:%g' "$right") &&
    [ "$left_meta" = "$right_meta" ] || return 1
  if [ -f "$left" ] && [ -f "$right" ]; then
    first=$(sha256sum < "$left") && second=$(sha256sum < "$right") && [ "$first" = "$second" ]
  else
    [ -d "$left" ] && [ -d "$right" ] || return 1
    for entry in "$left"/* "$left"/.[!.]* "$left"/..?*; do
      [ -e "$entry" ] || { [ ! -L "$entry" ] && continue; return 1; }
      same "$entry" "$right/${entry##*/}" || return 1
    done
    for entry in "$right"/* "$right"/.[!.]* "$right"/..?*; do
      [ -e "$entry" ] || { [ ! -L "$entry" ] && continue; return 1; }
      [ -e "$left/${entry##*/}" ] || return 1
    done
  fi
)

recover() {
  if [ -e "$txn" ]; then owned "$txn" || return 1; fi
  if [ -f "$txn/prepared" ] && [ ! -f "$txn/committed" ]; then
    restore_items='apps global.json templates.json file_monitor_filters.json'
    if [ -f "$txn/items" ]; then [ "$(cat "$txn/items")" = apps ] || return 1; restore_items=apps; fi
    for item in $restore_items; do
      if [ -e "$txn/held/$item" ]; then
        rm -rf "$item" && mv "$txn/held/$item" "$item" || return 1
      elif [ -f "$txn/absent/$item" ]; then
        rm -rf "$item" || return 1
      fi
    done
    for item in $restore_items; do
      if [ -f "$txn/absent/$item" ]; then
        [ ! -e "$item" ] && [ ! -L "$item" ] || return 1
      else
        same "$txn/snapshot/$item" "$item" || return 1
      fi
    done
    sync || return 1
    rm "$txn/prepared" || return 1
  fi
  if [ -d "$txn" ]; then
    cat /proc/sys/kernel/random/uuid > "$txn/epoch" && chmod 644 "$txn/epoch" && mv "$txn/epoch" .srx-restore.epoch || return 1
    mv "$txn" "$txn.retired" || return 1
    owned "$txn.retired" && rm -rf "$txn.retired" || return 1
  fi
}

[ ! -L "$txn" ] && [ ! -L "$txn.retired" ] || exit 74
if [ -e "$txn.retired" ]; then owned "$txn.retired" && rm -rf "$txn.retired" || exit 74; fi
recover || exit 74
[ -n "$stage" ] || exit 0
init=$(mktemp -d .srx-restore.init.XXXXXXXX) || exit 1
if ! printf '%s\n' srx-config-restore-v1 > "$init/owner" || ! mv "$init" "$txn"; then
  rm -rf "$init"
  exit 1
fi
mkdir "$txn/snapshot" "$txn/held" "$txn/absent" "$txn/new"
finish() {
  status=$?
  trap - EXIT
  if [ -f "$txn/committed" ]; then recover || exit 76; else recover || exit 74; fi
  exit "$status"
}
trap finish EXIT
trap 'exit 1' HUP INT TERM
if [ "$mode" = merge-apps ]; then
  items=apps
  [ ! -L apps ] || exit 1
  if [ -e apps ]; then cp -a apps "$txn/new/apps"; same apps "$txn/new/apps"; fi
  mkdir -p "$txn/new/apps"
  for file in "$stage"/*.json; do
    [ -f "$file" ] && [ ! -L "$file" ] || exit 1
    dest="$txn/new/apps/${file##*/}"
    [ ! -L "$dest" ] || exit 1
    cp -a "$file" "$dest" && same "$file" "$dest" && chmod 644 "$dest" || exit 1
  done
fi
for item in $items; do
  [ ! -L "$item" ] || exit 1
  if [ "$mode" = restore ]; then
    [ ! -L "$stage/$item" ] || exit 1
    if [ "$item" = apps ]; then test -d "$stage/$item"; else test -f "$stage/$item"; fi
    cp -a "$stage/$item" "$txn/new/$item"
    same "$stage/$item" "$txn/new/$item"
  fi
  if [ -e "$item" ]; then
    cp -a "$item" "$txn/snapshot/$item"
    same "$txn/snapshot/$item" "$item"
  else
    : > "$txn/absent/$item"
  fi
done
if [ "$mode" = merge-apps ]; then
  printf '%s\n' apps > "$txn/items"
fi
if [ "$mode" = restore ]; then
  chmod 755 "$txn/new/apps"
  for item in "$txn/new"/*.json "$txn/new/apps"/*.json; do
    [ -e "$item" ] || continue
    chmod 644 "$item"
  done
elif [ ! -d apps ]; then
  chmod 755 "$txn/new/apps"
fi
sync
: > "$txn/prepared"
sync
for item in $items; do
  if [ ! -f "$txn/absent/$item" ]; then mv "$item" "$txn/held/$item"; fi
  mv "$txn/new/$item" "$item"
done
sync
: > "$txn/committed"
sync
