package dev.orev7s.pillarbox.data

import android.content.Context
import java.io.File
import java.io.IOException

object Engine {
    const val MODULE_DIR = "/data/adb/pillarbox"
    const val FALLBACK_DIR = "/data/adb/pillarbox-app"

    data class Snapshot(
        val dir: String,
        val moduleInstalled: Boolean,
        val running: Boolean,
        val config: Config,
        val hasAppliedMarker: Boolean = false
    )

    internal fun parseSnapshot(result: Bridge.Result): Snapshot? {
        if (!result.success) return null
        val fields = result.output.split('\n', limit = 4)
        if (fields.size != 4) return null
        val (dir, status, journal, raw) = fields
        val hasAppliedMarker = when (journal) {
            "applied" -> true
            "clear" -> false
            else -> return null
        }
        if (dir != MODULE_DIR && dir != FALLBACK_DIR) return null
        val running = when {
            status == "stopped" -> false
            Regex("running [1-9][0-9]*").matches(status) -> true
            else -> return null
        }
        val config = Config.parseOrNull(raw) ?: return null
        return Snapshot(dir, dir == MODULE_DIR, running, config, hasAppliedMarker)
    }

    fun snapshot(): Snapshot? = EngineFiles.probe?.let { parseSnapshot(Bridge.sh(it, 25)) }

    fun ensure(context: Context, dir: String, initialConfig: Config = Config.EMPTY): Boolean {
        val json = writableJson(initialConfig) ?: return false
        if (dir == MODULE_DIR) return run(dir, EngineFiles.initialize(json) + EngineFiles.requireDaemon)
        if (dir != FALLBACK_DIR) return false
        var staged: File? = null
        return try {
            val file = File.createTempFile("pillarboxd-", ".stage", context.cacheDir)
            staged = file
            context.assets.open("engine/pillarboxd").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            run(dir, EngineFiles.initialize(json) + EngineFiles.installStandalone(file.absolutePath))
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        } finally {
            staged?.delete()
        }
    }

    internal fun writableJson(config: Config): String? {
        if (!config.apps.all { (pkg, ratio) -> Config.validRule(pkg, ratio) }) return null
        return config.toJson().takeIf { it.toByteArray(Charsets.UTF_8).size <= Config.MAX_BYTES }
    }

    fun saveConfig(dir: String, config: Config): Boolean =
        writableJson(config)?.let { run(dir, EngineFiles.replaceConfig(it)) } ?: false

    fun start(dir: String): Boolean = run(dir, EngineFiles.requireDaemon + "\n\"\$D/pillarboxd\" start")
    fun stop(dir: String): Boolean = run(dir, EngineFiles.requireDaemon + "\n\"\$D/pillarboxd\" stop")
    fun resetDisplay(dir: String): Boolean = stop(dir)

    private fun run(dir: String, body: String): Boolean {
        val command = EngineFiles.command(dir, body) ?: return false
        return Bridge.sh(command, 25).success
    }
}
