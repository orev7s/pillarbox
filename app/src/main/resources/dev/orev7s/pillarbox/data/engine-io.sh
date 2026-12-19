# Root-side IO for the display engine. M/F/LEGACY/LIMIT are fixed by the APK.
set -eu
umask 077

trusted() {
    [ ! -L "$1" ] || return 1
    case "$(stat -c '%u:%a' "$1")" in
        0:*[0145][0145]) return 0 ;;
        *) return 1 ;;
    esac
}
regular() { [ -f "$1" ] && trusted "$1"; }
directory() { [ -d "$1" ] && trusted "$1"; }
exists() { [ -e "$1" ] || [ -L "$1" ]; }
require_daemon() {
    b=$D/pillarboxd
    if [ "$D" = "$M" ]; then
        # Older module daemons can write state even on "status". Don't invoke
        # one until the matching ZIP has installed its engine after reboot.
        [ -n "$EXPECTED_DAEMON" ] && regular "$b" && [ -x "$b" ] || exit "$MISMATCH"
        daemon_sum=$(sha256sum < "$b") || exit "$MISMATCH"
        [ "${daemon_sum%% *}" = "$EXPECTED_DAEMON" ] || exit "$MISMATCH"
    else
        regular "$b" && [ -x "$b" ] || exit 1
    fi
}

MODULE_HOME=/data/adb/modules/pillarbox

pick_home() {
    directory /data/adb
    D=$F
    if [ -f "$MODULE_HOME/module.prop" ]; then D=$M; fi
    if exists "$D"; then directory "$D"; fi
}

module_state() {
    if [ "$D" != "$M" ]; then echo standalone
    elif exists "$MODULE_HOME/remove"; then echo removing
    elif exists "$MODULE_HOME/disable"; then echo disabled
    else echo enabled
    fi
}

start_daemon() {
    require_daemon
    if [ "$D" = "$M" ]; then
        [ -f "$MODULE_HOME/module.prop" ] && [ "$(module_state)" = enabled ] || exit 1
    fi
    "$D/pillarboxd" start
}

stop_daemon() {
    require_daemon
    "$D/pillarboxd" stop
}

read_config() {
    regular config.json || return 1
    n=$(stat -c '%s' config.json) || return 1
    [ "$n" -le "$LIMIT" ] || return 1
    cat config.json
}

probe() {
    status=stopped
    if [ "$D" = "$M" ] || exists "$D/pillarboxd"; then
        require_daemon
        status=$("$D/pillarboxd" status) || exit 1
    fi
    journal=clear
    if exists "$D/applied"; then
        regular "$D/applied" || exit 1
        journal=applied
    fi
    printf '%s\n%s\n%s\n%s\n' "$D" "$status" "$journal" "$(module_state)"
    if exists "$D/config.json"; then
        printf 'existing\n'
        (cd -P "$D" && read_config)
        return
    fi
    printf 'initialize\n'
    if [ "$D" = "$F" ] && exists "$LEGACY"; then
        # Pin the working directory before checking ownership. Never use legacy executables.
        [ ! -L "$LEGACY" ]
        cd -P "$LEGACY"
        [ "$(pwd -P)" = "$LEGACY" ] && directory . || exit 1
        if exists config.json; then read_config; return; fi
    fi
    printf '%s' '{"enabled":false,"apps":{}}'
}

stage_file() {
    T=$(mktemp "$D/.stage.XXXXXX")
    trap 'rm -f "$T"' EXIT
    trap 'exit 1' HUP INT TERM
}
clear_stage() {
    rm -f "$T"
    trap - EXIT HUP INT TERM
}

initialize() {
    if [ "$D" = "$F" ] && ! exists "$D"; then mkdir -m 700 "$D" || directory "$D"; fi
    directory "$D"
    if exists "$D/config.json"; then
        regular "$D/config.json"
    else
        stage_file
        printf '%s' "$1" > "$T"
        # A simultaneous setup must not overwrite the winning config.
        ln "$T" "$D/config.json" || regular "$D/config.json"
        clear_stage
    fi
}

replace_config() {
    directory "$D"
    if [ "$D" = "$M" ]; then require_daemon; fi
    # Serialize app writers. Editors outside the app don't take this lock;
    # check the observed revision immediately before publishing the staged file.
    if exists "$D/config.lock"; then regular "$D/config.lock"; fi
    exec 9>>"$D/config.lock"
    flock -x 0 <&9
    stage_file
    printf '%s' "$1" > "$T"
    exists "$D/config.json" || exit 3
    regular "$D/config.json"
    [ "$(stat -c '%s' "$D/config.json")" -le "$LIMIT" ] || exit 3
    actual=$(sha256sum < "$D/config.json")
    [ "${actual%% *}" = "$2" ] || exit 3
    mv -f "$T" "$D/config.json"
    trap - EXIT HUP INT TERM
}

install_standalone() {
    staged=$1
    b=$D/pillarboxd
    restart=0
    if exists "$b"; then
        regular "$b"
        if [ -x "$b" ]; then
            if cmp -s "$staged" "$b"; then return 0; fi
            status=$("$b" status) || exit 1
            case "$status" in 'running '*) "$b" stop; restart=1 ;; stopped) ;; *) exit 1 ;; esac
        fi
    fi
    stage_file
    cat "$staged" > "$T"
    [ -s "$T" ]
    chmod 700 "$T"
    mv -f "$T" "$b"
    trap - EXIT HUP INT TERM
    if [ "$restart" = 1 ]; then "$b" start; fi
}
