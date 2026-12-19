#!/system/bin/sh

DIR=/data/adb/pillarbox
ENGINE=$DIR/pillarboxd
SOURCE=${0%/*}/bin/pillarboxd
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
elif [ -e "$ENGINE" ]; then
  [ -f "$ENGINE" ] && [ -x "$ENGINE" ] || fail "invalid engine executable"
  case "$(stat -c '%u:%h:%a' "$ENGINE")" in
    "$owner":1:[0-7][0145][0145]) ;;
    *) fail "untrusted engine executable" ;;
  esac
  # The manager can run the new uninstaller before service.sh activates an
  # upgrade. An older daemon's stop may reset an unrelated user override even
  # with no ownership record. Do not run it or discard its recovery state.
  [ -f "$SOURCE" ] && [ ! -L "$SOURCE" ] && cmp -s "$SOURCE" "$ENGINE" ||
    fail "cannot verify live engine against this module; activate the matching version before removal"
  # Only the matching daemon knows whether a display change is ours to restore.
  "$ENGINE" stop || fail "cannot stop and restore the engine"
fi
for record in "$DIR/pid" "$DIR/applied"; do
  # Even if the engine is absent, never discard possible recovery evidence.
  if [ -e "$record" ] || [ -L "$record" ]; then fail "cleanup is still pending"; fi
done

# Preserve user configuration across reinstalls. Never delete unknown files,
# and do not reset wm size/density: those overrides may belong to the user.
rm -f "$ENGINE" "$DIR/.engine" "$DIR/baseline" "$DIR/engine.log" || fail "cannot clean up generated files"
