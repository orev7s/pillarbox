#!/system/bin/sh

DIR=/data/adb/pillarbox
ENGINE=$DIR/pillarboxd
fail() { echo "PillarBox: $*; retained engine state in $DIR" >&2; exit 1; }

[ ! -L "$DIR" ] || fail "invalid engine directory"
[ -d "$DIR" ] || exit 0
owner=$(id -u) || fail "cannot determine engine owner"
case "$(stat -c '%u:%a' "$DIR")" in
  "$owner":[0-7][0145][0145]) ;;
  *) fail "untrusted engine directory" ;;
esac
if [ -L "$ENGINE" ]; then
  fail "invalid engine path"
elif [ -f "$ENGINE" ] && [ -x "$ENGINE" ]; then
  case "$(stat -c '%u:%h:%a' "$ENGINE")" in
    "$owner":1:[0-7][0145][0145]) ;;
    *) fail "untrusted engine executable" ;;
  esac
  # Only the daemon knows whether a display change is ours to restore.
  "$ENGINE" stop || fail "cannot stop and restore the engine"
fi
if [ -e "$DIR/pid" ] || [ -e "$DIR/applied" ]; then
  # Also check the postcondition: older engines do not always propagate a
  # failed stop. Never discard a possibly needed recovery record.
  fail "cleanup is still pending"
fi

# Preserve user configuration across reinstalls. Never delete unknown files,
# and do not reset wm size/density: those overrides may belong to the user.
rm -f "$ENGINE" "$DIR/.engine" "$DIR/baseline" "$DIR/engine.log" || fail "cannot clean up generated files"
