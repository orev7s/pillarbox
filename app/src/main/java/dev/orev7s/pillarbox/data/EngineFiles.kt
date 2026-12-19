package dev.orev7s.pillarbox.data

import java.io.IOException

/** Static shell source is shipped as a Java resource, not read from a root-writable installation. */
internal object EngineFiles {
    private val source: String? by lazy {
        try {
            EngineFiles::class.java.getResourceAsStream("engine-io.sh")
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (_: IOException) {
            null
        }
    }

    private val preamble: String?
        get() = source?.let {
            "M=${quote(Engine.MODULE_DIR)}\nF=${quote(Engine.FALLBACK_DIR)}\n" +
                "LEGACY='/data/local/tmp/pillarbox'\nLIMIT=${Config.MAX_BYTES}\n$it\npick_home\n"
        }

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    val probe: String? get() = preamble?.plus("probe")

    fun command(dir: String, body: String): String? {
        if (dir != Engine.MODULE_DIR && dir != Engine.FALLBACK_DIR) return null
        return preamble?.plus("[ \"\$D\" = ${quote(dir)} ] || exit 1\n$body")
    }

    const val startDaemon = "start_daemon"
    const val requireDaemon = "require_daemon"
    fun initialize(json: String) = "initialize ${quote(json)}\n"
    fun replaceConfig(json: String, expectedRevision: String) = "replace_config ${quote(json)} ${quote(expectedRevision)}"
    fun installStandalone(staged: String) = "install_standalone ${quote(staged)}"
}
