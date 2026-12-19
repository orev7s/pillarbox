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

    const val MODULE_MISMATCH = 4

    private fun preamble(expectedDaemon: String?): String? = source?.let {
        "M=${quote(Engine.MODULE_DIR)}\nF=${quote(Engine.FALLBACK_DIR)}\n" +
            "EXPECTED_DAEMON=${quote(expectedDaemon.orEmpty())}\nMISMATCH=$MODULE_MISMATCH\n" +
            "LEGACY='/data/local/tmp/pillarbox'\nLIMIT=${Config.MAX_BYTES}\n$it\npick_home\n"
    }

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    fun probe(expectedDaemon: String?): String? = preamble(expectedDaemon)?.plus("probe")

    fun command(dir: String, body: String, expectedDaemon: String? = null): String? {
        if (dir != Engine.MODULE_DIR && dir != Engine.FALLBACK_DIR) return null
        return preamble(expectedDaemon)?.plus("[ \"\$D\" = ${quote(dir)} ] || exit 1\n$body")
    }

    const val startDaemon = "start_daemon"
    const val stopDaemon = "stop_daemon"
    const val requireDaemon = "require_daemon"
    fun initialize(json: String) = "initialize ${quote(json)}\n"
    fun replaceConfig(json: String, expectedRevision: String) = "replace_config ${quote(json)} ${quote(expectedRevision)}"
    fun installStandalone(staged: String) = "install_standalone ${quote(staged)}"
}
