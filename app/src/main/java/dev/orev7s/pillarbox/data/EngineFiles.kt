package dev.orev7s.pillarbox.data

/** Shell-side file operations are kept together so the root boundary and exit status stay explicit. */
internal object EngineFiles {
    private const val LEGACY = "/data/local/tmp/pillarbox"
    private val common = """
        set -eu
        umask 077
        trusted() {
            [ ! -L "${'$'}1" ] || return 1
            case "${'$'}(stat -c '%u:%a' "${'$'}1")" in
                0:*[0145][0145]) return 0 ;;
                *) return 1 ;;
            esac
        }
        regular() { [ -f "${'$'}1" ] && trusted "${'$'}1"; }
        directory() { [ -d "${'$'}1" ] && trusted "${'$'}1"; }
        exists() { [ -e "${'$'}1" ] || [ -L "${'$'}1" ]; }
        directory /data/adb
        D="${Engine.FALLBACK_DIR}"
        if [ -f /data/adb/modules/pillarbox/module.prop ]; then D="${Engine.MODULE_DIR}"; fi
        if exists "${'$'}D"; then directory "${'$'}D"; fi
    """.trimIndent()

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    fun command(dir: String, body: String): String? {
        if (dir != Engine.MODULE_DIR && dir != Engine.FALLBACK_DIR) return null
        return common + "\n[ \"\$D\" = " + quote(dir) + " ]\n" + body
    }

    // Never execute anything from the old shell-writable parent. Pin the working directory
    // before checking ownership so a rename of that directory cannot retarget subsequent reads.
    private val readConfig = """
        read_config() {
            regular config.json || return 1
            n=${'$'}(stat -c '%s' config.json) || return 1
            [ "${'$'}n" -le ${Config.MAX_BYTES} ] || return 1
            cat config.json
        }
        missing='{"enabled":false,"apps":{}}'
        if exists "${'$'}D/config.json"; then
            (cd -P "${'$'}D" && read_config)
        elif [ "${'$'}D" = "${Engine.FALLBACK_DIR}" ] && exists "$LEGACY"; then
            [ ! -L "$LEGACY" ]
            cd -P "$LEGACY"
            [ "${'$'}(pwd -P)" = "$LEGACY" ] && directory . || exit 1
            # A live previous worker or unrestored override needs the original installation.
            if exists applied; then exit 1; fi
            if exists pid; then
                regular pid && [ "${'$'}(stat -c '%s' pid)" -le 16 ] || exit 1
                pid=${'$'}(cat pid)
                case "${'$'}pid" in ''|0*|*[!0-9]*) exit 1 ;; esac
                if kill -0 "${'$'}pid" 2>/dev/null; then exit 1; fi
            fi
            if exists config.json; then read_config; else printf '%s' "${'$'}missing"; fi
        else
            printf '%s' "${'$'}missing"
        fi
    """.trimIndent()

    val probe: String = common + "\n" + """
        status=stopped
        if exists "${'$'}D/pillarboxd"; then
            regular "${'$'}D/pillarboxd" && [ -x "${'$'}D/pillarboxd" ] || exit 1
            status=${'$'}("${'$'}D/pillarboxd" status) || exit 1
        fi
        printf '%s\n%s\n' "${'$'}D" "${'$'}status"
    """.trimIndent() + "\n" + readConfig

    val requireDaemon = """regular "${'$'}D/pillarboxd" && [ -x "${'$'}D/pillarboxd" ] || exit 1"""

    private val temp = """
        T=${'$'}(mktemp "${'$'}D/.stage.XXXXXX")
        trap 'rm -f "${'$'}T"' EXIT
        trap 'exit 1' HUP INT TERM
    """.trimIndent()

    fun initialize(json: String): String = """
        if [ "${'$'}D" = "${Engine.FALLBACK_DIR}" ] && ! exists "${'$'}D"; then mkdir -m 700 "${'$'}D"; fi
        directory "${'$'}D"
        if exists "${'$'}D/config.json"; then
            regular "${'$'}D/config.json"
        else
            $temp
            printf '%s' ${quote(json)} > "${'$'}T"
            # A simultaneous setup must not overwrite the winning config.
            ln "${'$'}T" "${'$'}D/config.json" || regular "${'$'}D/config.json"
            rm -f "${'$'}T"
        fi
    """.trimIndent() + "\n"

    fun replaceConfig(json: String): String = """
        directory "${'$'}D"
        if exists "${'$'}D/config.json"; then regular "${'$'}D/config.json"; fi
        $temp
        printf '%s' ${quote(json)} > "${'$'}T"
        mv -f "${'$'}T" "${'$'}D/config.json"
    """.trimIndent()

    fun installStandalone(staged: String): String = """
        b="${'$'}D/pillarboxd"
        restart=0
        if exists "${'$'}b"; then
            regular "${'$'}b"
            if [ -x "${'$'}b" ]; then
                if cmp -s ${quote(staged)} "${'$'}b"; then exit 0; fi
                status=${'$'}("${'$'}b" status) || exit 1
                case "${'$'}status" in 'running '*) "${'$'}b" stop; restart=1 ;; stopped) ;; *) exit 1 ;; esac
            fi
        fi
        $temp
        cat ${quote(staged)} > "${'$'}T"
        chmod 700 "${'$'}T"
        mv -f "${'$'}T" "${'$'}b"
        if [ "${'$'}restart" = 1 ]; then "${'$'}b" start; fi
    """.trimIndent()
}
