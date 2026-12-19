package dev.orev7s.pillarbox.data

import android.content.Context
import java.io.File
import java.io.IOException
import java.security.MessageDigest

object Engine {
    const val MODULE_DIR = "/data/adb/pillarbox"
    const val FALLBACK_DIR = "/data/adb/pillarbox-app"

    enum class ModuleState(val canStart: Boolean) {
        Standalone(true), Enabled(true), Disabled(false), Removing(false)
    }

    data class Snapshot(
        val dir: String,
        val running: Boolean,
        val config: Config,
        val hasAppliedMarker: Boolean = false,
        val revision: String = revisionOf(config.toJson()),
        val moduleState: ModuleState = ModuleState.Standalone
    )

    internal fun revisionOf(raw: String): String =
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    internal fun parseSnapshot(result: Bridge.Result): Snapshot? {
        if (!result.success) return null
        val fields = result.output.split('\n', limit = 6)
        if (fields.size != 6) return null
        val (dir, status, journal, module, source) = fields
        val raw = fields[5]
        val moduleState = when (module) {
            "standalone" -> ModuleState.Standalone
            "enabled" -> ModuleState.Enabled
            "disabled" -> ModuleState.Disabled
            "removing" -> ModuleState.Removing
            else -> return null
        }
        val expectedDir = if (moduleState == ModuleState.Standalone) FALLBACK_DIR else MODULE_DIR
        if (dir != expectedDir) return null
        val hasAppliedMarker = when (journal) {
            "applied" -> true
            "clear" -> false
            else -> return null
        }
        val running = when {
            status == "stopped" -> false
            Regex("running [1-9][0-9]*").matches(status) -> true
            else -> return null
        }
        val config = Config.parseOrNull(raw) ?: return null
        // initialize() preserves an existing file byte-for-byte, but serializes
        // new/legacy configurations. Guard the exact representation it will leave.
        val revision = when (source) {
            "existing" -> revisionOf(raw)
            "initialize" -> revisionOf(config.toJson())
            else -> return null
        }
        return Snapshot(dir, running, config, hasAppliedMarker, revision, moduleState)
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

    enum class SaveResult { Saved, Changed, Failed }

    fun saveConfig(dir: String, config: Config, expectedRevision: String): SaveResult {
        val json = writableJson(config) ?: return SaveResult.Failed
        val command = EngineFiles.command(dir, EngineFiles.replaceConfig(json, expectedRevision))
            ?: return SaveResult.Failed
        return when (Bridge.sh(command, 25).code) {
            0 -> SaveResult.Saved
            3 -> SaveResult.Changed
            else -> SaveResult.Failed
        }
    }

    fun start(dir: String): Boolean = run(dir, EngineFiles.startDaemon)
    fun stop(dir: String): Boolean = run(dir, EngineFiles.requireDaemon + "\n\"\$D/pillarboxd\" stop")
    fun resetDisplay(dir: String): Boolean = stop(dir)

    private fun run(dir: String, body: String): Boolean {
        val command = EngineFiles.command(dir, body) ?: return false
        return Bridge.sh(command, 25).success
    }
}
