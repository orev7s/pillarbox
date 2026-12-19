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
# Both first-run writers publish complete configs by hard-linking a private
# stage. A reboot between publication and unlink may leave both names.
protect_config() {
  [ -f "$CONFIG" ] || return 1
  case "$(stat -c '%u:%h:%a' "$CONFIG")" in
    "$owner:1:600") return 0 ;;
    "$owner:1:"*) chmod 0600 "$CONFIG"; return ;;
    "$owner:2:600")
      for stage in "$DIR"/.config.?????? "$DIR"/.stage.??????; do
        if [ ! -L "$stage" ] && [ "$CONFIG" -ef "$stage" ]; then return 0; fi
      done
      # The writer may already have unlinked its stage during this check.
      [ "$(stat -c '%u:%h:%a' "$CONFIG")" = "$owner:1:600" ]; return ;;
  esac
  return 1
}
# The daemon creates a missing config. Service only checks an existing one.
if [ -e "$CONFIG" ]; then protect_config || fail "cannot protect existing config"; fi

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
