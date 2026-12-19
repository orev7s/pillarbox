#!/system/bin/sh

MODDIR=${0%/*}
DIR=/data/adb/pillarbox
ENGINE=$DIR/pillarboxd
SOURCE=$MODDIR/bin/pillarboxd
CONFIG=$DIR/config.json

fail() { echo "PillarBox: $*" >&2; exit 1; }

umask 077
owner=$(id -u) || fail "cannot determine engine owner"
[ ! -L "$DIR" ] && mkdir -p "$DIR" || fail "cannot prepare engine directory"
case "$(stat -c '%u:%a' "$DIR")" in
  "$owner":[0-7][0145][0145]) chmod 0700 "$DIR" || fail "cannot protect engine directory" ;;
  *) fail "engine directory is not private to its owner" ;;
esac
[ ! -L "$CONFIG" ] || fail "config must not be a symbolic link"
if [ ! -e "$CONFIG" ]; then
  # Noclobber also preserves the user's first config if the app saves at boot.
  (set -C; printf '%s\n' '{"enabled":false,"apps":{}}' > "$CONFIG") || [ -f "$CONFIG" ] || fail "cannot initialize config"
fi
[ -f "$CONFIG" ] && [ "$(stat -c '%u:%h' "$CONFIG")" = "$owner:1" ] || fail "config is not an owned regular file"
chmod 0600 "$CONFIG" || fail "cannot protect config"

[ -s "$SOURCE" ] || fail "module engine is missing"
[ ! -L "$ENGINE" ] && { [ ! -e "$ENGINE" ] || [ -f "$ENGINE" ]; } || fail "invalid engine path"
if [ ! -f "$ENGINE" ] || [ "$(stat -c '%u:%h:%a' "$ENGINE")" != "$owner:1:700" ] || ! cmp -s "$SOURCE" "$ENGINE"; then
  # Publish on the same filesystem. ENOSPC or a failed copy must leave the
  # previous daemon intact, never half-written or executed as the new build.
  staged=$(mktemp "$DIR/.pillarboxd.XXXXXX") || fail "cannot stage engine"
  trap 'rm -f "$staged"' EXIT
  trap 'exit 1' HUP INT TERM
  cp "$SOURCE" "$staged" && chmod 0700 "$staged" && mv -f "$staged" "$ENGINE" || fail "cannot install engine"
  trap - EXIT HUP INT TERM
fi

# service.sh can run before the display service is ready. Use the actual boot
# signal instead of starting after eight seconds regardless of device speed.
attempt=0
while [ "$(getprop sys.boot_completed)" != 1 ]; do
  [ "$attempt" -lt 120 ] || fail "timed out waiting for Android to boot"
  sleep 2
  attempt=$((attempt + 1))
done
exec "$ENGINE" start
