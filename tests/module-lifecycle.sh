#!/bin/sh
# Run on a POSIX host with coreutils, not a rooted phone. All data, processes,
# display actions and module-manager dependencies are fixture-local.
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
trap 'exit 1' HUP INT TERM
case "$tmp" in *[\|\&]*) echo "Unsupported temporary directory" >&2; exit 1;; esac
state="$tmp/state"
mod="$tmp/modules/pillarbox"
mkdir -p "$mod/bin" "$tmp/magisk"
export MOCKS="$tmp/mock-functions.sh" TRACE="$tmp/trace" CPFAIL="$tmp/fail-copy" STOPFAIL="$tmp/fail-stop"
export MOCK_CONFIG="$state/config.json"
export READY="$tmp/ready" ARCHIVE="$tmp/module.zip"
touch "$TRACE" "$ARCHIVE" "$READY"
die() { echo "FAIL: $*" >&2; exit 1; }
# Inject shell functions only in the fixture copies. Standalone BusyBox ash
# prefers internal applets over PATH, so a PATH-only mount mock is not safe.
cat > "$MOCKS" <<'MOCK'
mount() { [ "$1" = /data ]; }
sleep() { :; }
getprop() { [ "$1" = sys.boot_completed ] && [ -f "$READY" ] && echo 1; }
wm() { echo "UNEXPECTED wm $*" >> "$TRACE"; return 99; }
cp() {
  if [ -f "$CPFAIL" ]; then echo truncated > "$2"; return 1; fi
  command cp "$@"
}
MOCK
fixture() {
  { printf '%s\n' '. "$MOCKS"'; sed "s|/data/adb/pillarbox|$state|g; s|/data/adb/magisk|$tmp/magisk|g" "$1"; } > "$2"
}
for f in service.sh uninstall.sh; do fixture "$root/module/$f" "$mod/$f"; done
cp "$root/module/customize.sh" "$mod/"
fixture "$root/module/META-INF/com/google/android/update-binary" "$tmp/install"
for f in "$mod"/*.sh "$tmp/install"; do sh -n "$f"; done
cat > "$mod/bin/pillarboxd" <<'MOCK'
#!/bin/sh
echo "v1 $1" >> "$TRACE"
if [ "$1" = start ] && [ ! -e "$MOCK_CONFIG" ]; then
  echo init >> "$TRACE"
  printf '%s\n' '{"enabled":false,"apps":{}}' > "$MOCK_CONFIG" || exit 1
fi
[ "$1" != stop ] || [ ! -e "$STOPFAIL" ]
MOCK

# Explicit stdout in lieu of recovery UI. Sourcing customize.sh matters:
# ui_print, set_perm and abort are manager shell functions, not subprocesses.
customize() (
  MODPATH=$mod
  ui_print() { :; }
  abort() { exit 1; }
  set_perm() { [ -f "$1" ] && [ "$2:$3" = "0:0" ] && chmod "$4" "$1"; }
  . "$mod/customize.sh"
)
customize
[ ! -e "$state" ] || die "installation touched live state"
[ -x "$mod/bin/pillarboxd" ] && [ -x "$mod/service.sh" ] && [ -x "$mod/uninstall.sh" ] || die "wrong staged permissions"
mv "$mod/bin/pillarboxd" "$tmp/daemon"
if customize; then die "missing payload accepted"; fi
mv "$tmp/daemon" "$mod/bin/pillarboxd"

if sh "$tmp/install" 3 1 "$ARCHIVE" 2>/dev/null; then die "missing recovery manager accepted"; fi
cat > "$tmp/magisk/util_functions.sh" <<'MOCK'
install_module() {
  [ "$OUTFD" = 1 ] && [ "$ZIPFILE" = "$ARCHIVE" ] || return 88
  echo manager >> "$TRACE"
  return 17
}
MOCK
rc=0
sh "$tmp/install" 3 1 "$ARCHIVE" || rc=$?
[ "$rc" = 17 ] && grep -qx manager "$TRACE" || die "recovery manager failure lost"

sh "$mod/service.sh"
grep -qx 'v1 start' "$TRACE" || die "daemon did not start"
grep -qx init "$TRACE" || die "service published config instead of its daemon"
grep -qx '{"enabled":false,"apps":{}}' "$state/config.json" || die "incorrect defaults"
for perms in '700' '700 pillarboxd' '600 config.json'; do
  set -- $perms
  [ "$(stat -c '%a' "$state/${2:-.}")" = "$1" ] || die "permissions: $perms"
done

printf 'my exact config bytes\n' > "$state/config.json"
sed 's/v1/v2/' "$state/pillarboxd" > "$mod/bin/pillarboxd"
customize
grep -q v1 "$state/pillarboxd" || die "upgrade replaced running engine"
# Staged upgrade, no reboot yet. The previous daemon is not trusted to undo
# only its own display change. Never call it, even if no journal is present.
for marker in none pid applied; do
  [ "$marker" = none ] || printf 'pending\n' > "$state/$marker"
  printf 'prior display override\n' > "$state/baseline"
  if sh "$mod/uninstall.sh" 2>/dev/null; then die "old engine accepted during uninstall ($marker)"; fi
  if grep -qx 'v1 stop' "$TRACE"; then die "old engine ran during uninstall ($marker)"; fi
  grep -qx 'prior display override' "$state/baseline" || die "prior baseline lost"
  [ -x "$state/pillarboxd" ] || die "prior engine removed"
  if [ "$marker" != none ]; then
    grep -qx pending "$state/$marker" || die "$marker evidence lost"
    rm "$state/$marker"
  fi
done
# Induce a partial write to the staging file. The live daemon and config survive.
touch "$CPFAIL"
if sh "$mod/service.sh" 2>/dev/null; then die "partial copy was accepted"; fi
grep -q v1 "$state/pillarboxd" || die "partial update replaced working daemon"
[ -z "$(find "$state" -name '.pillarboxd.*' -print)" ] || die "staging temp left behind"
rm -f "$CPFAIL"
sh "$mod/service.sh"
grep -qx 'v2 start' "$TRACE" && cmp "$mod/bin/pillarboxd" "$state/pillarboxd" || die "new daemon not installed"
grep -qx 'my exact config bytes' "$state/config.json" || die "upgrade lost configuration"

rm -f "$READY"
starts=$(grep -c ' start$' "$TRACE")
if sh "$mod/service.sh" 2>/dev/null; then die "early boot accepted"; fi
[ "$(grep -c ' start$' "$TRACE")" = "$starts" ] || die "started before Android boot"
touch "$READY"

chmod 0777 "$state"
if sh "$mod/service.sh" 2>/dev/null || sh "$mod/uninstall.sh" 2>/dev/null; then die "unsafe state permissions accepted"; fi
chmod 0700 "$state"
chmod 0777 "$state/pillarboxd"
if sh "$mod/uninstall.sh" 2>/dev/null; then die "writable executable trusted"; fi
sh "$mod/service.sh" # repairs the executable from the module package
# A fully written config can retain a second link in the protected directory
# if first-run publication was interrupted just before stage cleanup.
for staging_name in .config.aB3dE7 .stage.bK58Zp; do
  ln "$state/config.json" "$state/$staging_name"
  sh "$mod/service.sh" || die "valid published config with leftover stage blocked boot"
  grep -qx 'my exact config bytes' "$state/config.json" || die "staged config was changed"
  rm "$state/$staging_name"
done
ln "$state/config.json" "$tmp/other-hardlink"
if sh "$mod/service.sh" 2>/dev/null; then die "shared config inode accepted"; fi
rm -f "$tmp/other-hardlink"
touch "$STOPFAIL" "$state/keep-me" "$state/applied"
if sh "$mod/uninstall.sh" 2>/dev/null; then die "failed stop accepted"; fi
[ -x "$state/pillarboxd" ] && [ -f "$state/applied" ] || die "recovery information deleted"
rm -f "$STOPFAIL"
if sh "$mod/uninstall.sh" 2>/dev/null; then die "pending restoration after reported success ignored"; fi
[ -f "$state/applied" ] && [ -x "$state/pillarboxd" ] || die "pending restoration discarded"
rm -f "$state/applied"
sh "$mod/uninstall.sh"
grep -qx 'v2 stop' "$TRACE" && [ ! -f "$state/pillarboxd" ] || die "uninstall failed"
[ -f "$state/config.json" ] && [ -f "$state/keep-me" ] || die "user data lost"
sh "$mod/uninstall.sh" || die "uninstall not idempotent"
touch "$state/pid"
if sh "$mod/uninstall.sh" 2>/dev/null; then die "missing daemon with live state accepted"; fi
[ -f "$state/pid" ] || die "PID evidence lost"
if grep -q UNEXPECTED "$TRACE"; then die "lifecycle modified unrelated display settings"; fi
echo "module lifecycle fixtures passed"
