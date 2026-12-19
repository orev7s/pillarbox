#!/bin/sh
# Invoked through PATH under the names getprop, dumpsys, or wm.
set -eu
: "${FAKE_DEVICE:?}"
cd "$FAKE_DEVICE"
case "${0##*/}:$*" in
  "getprop:sys.boot_completed") printf '1\n' ;;
  "dumpsys:power") printf 'mWakefulness=Awake\n' ;;
  "dumpsys:window")
    printf 'mCurrentFocus=Window{cafebabe u0 %s/.MainActivity}\n' "$(cat focus)" ;;
  "dumpsys:activity activities")
    printf 'topResumedActivity=ActivityRecord{cafebabe u0 %s/.MainActivity t2}\n' "$(cat focus)" ;;
  "wm:size")
    printf 'Physical size: 1440x2560\n'
    size=$(cat override); [ -z "$size" ] || printf 'Override size: %s\n' "$size" ;;
  "wm:density") printf 'Physical density: 440\nOverride density: 480\n' ;;
  "wm:size "*)
    printf 'size %s\n' "$2" >> writes
    if [ -f reject ] && [ "$(cat reject)" = "$2" ]; then exit 1; fi
    if [ -f acknowledge_only ] && [ "$(cat acknowledge_only)" = "$2" ]; then exit 0; fi
    value=$2; [ "$value" != reset ] || value=''
    printf '%s\n' "$value" > "size.$$"; mv "size.$$" override ;;
  "wm:density "*)
    printf 'density %s\n' "$2" >> writes
    exit 1 ;;
  *) echo "Unsupported fixture call: ${0##*/} $*" >&2; exit 2 ;;
esac
