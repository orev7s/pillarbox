package dev.orev7s.pillarbox

import android.app.Application
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.orev7s.pillarbox.data.AppEntry
import dev.orev7s.pillarbox.data.AppInventory
import dev.orev7s.pillarbox.data.Bridge
import dev.orev7s.pillarbox.data.Config
import dev.orev7s.pillarbox.data.Engine
import dev.orev7s.pillarbox.data.Ratios
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class Rule(val pkg: String, val label: String, val ratio: String, val icon: ImageBitmap?)

enum class Access { Loading, RootDenied, Unavailable, Ready }

data class UiState(
    val access: Access = Access.Loading,
    val moduleState: Engine.ModuleState = Engine.ModuleState.Standalone,
    val engineOn: Boolean = false,
    val running: Boolean = false,
    val dir: String = Engine.FALLBACK_DIR,
    val rules: List<Rule> = emptyList(),
    val apps: List<AppEntry> = emptyList(),
    val inventoryAvailable: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null
) {
    val root get() = access == Access.Ready
    val editable get() = root && !busy
    val canStart get() = editable && moduleState.canStart
    val canAddApps get() = canStart && inventoryAvailable
    val notice: String? get() = error ?: if (root && !inventoryAvailable)
        "Could not load installed apps. You can still change existing rules."
    else null
}

internal interface EngineAccess {
    fun hasRoot(): Boolean
    fun inspect(): Engine.Inspection
    fun ensure(dir: String, config: Config): Boolean
    fun apps(): List<AppEntry>
    fun save(dir: String, config: Config, expectedRevision: String): Engine.SaveResult
    fun start(dir: String): Boolean
    fun stop(dir: String): Boolean
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    internal val editor = RuleEditor(viewModelScope, object : EngineAccess {
        private val daemon by lazy { Engine.packagedDaemonDigest(app) }

        override fun hasRoot() = Bridge.rootAvailable()
        override fun inspect() = Engine.inspect(daemon)
        override fun ensure(dir: String, config: Config) = Engine.ensure(app, dir, config, daemon)
        override fun apps() = AppInventory.load(app)
        override fun save(dir: String, config: Config, expectedRevision: String) =
            Engine.saveConfig(dir, config, expectedRevision, daemon)
        override fun start(dir: String) = Engine.start(dir, daemon)
        override fun stop(dir: String) = Engine.stop(dir, daemon)
    }).also { it.refresh() }
}

// One ordered stream of disk and daemon operations. Derive each change from the
// last successful save *inside* the lock, not from what the caller saw on screen.
internal class RuleEditor(
    private val scope: CoroutineScope,
    private val engine: EngineAccess,
    private val io: CoroutineDispatcher = Dispatchers.IO
) {
    private val lock = Mutex()
    private val _state = MutableStateFlow(UiState())
    val state = _state.asStateFlow()
    private var config = Config.EMPTY
    private var revision = ""

    private fun serial(task: suspend () -> Unit) = scope.launch {
        lock.withLock {
            try {
                task()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unavailable("Could not read the current engine state. Check root access and retry.")
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun unavailable(message: String) {
        _state.update { it.copy(access = Access.Unavailable, error = message) }
    }

    fun refresh() = serial {
        _state.update { it.copy(access = Access.Loading, busy = true, error = null) }
        if (!withContext(io) { engine.hasRoot() }) {
            config = Config.EMPTY
            _state.value = UiState(access = Access.RootDenied)
            return@serial
        }

        val snap = when (val inspection = withContext(io) { engine.inspect() }) {
            is Engine.Inspection.Ready -> inspection.snapshot
            Engine.Inspection.ModuleMismatch -> { moduleMismatch(); return@serial }
            Engine.Inspection.Unavailable -> {
                unavailable("Could not read the existing configuration. No changes were made.")
                return@serial
            }
        }
        if (!withContext(io) { engine.ensure(snap.dir, snap.config) }) {
            unavailable("Could not prepare the engine. Check root permissions and available space.")
            return@serial
        }

        config = snap.config
        revision = snap.revision
        // A failed stop may have already released the worker. The daemon's on-disk
        // ownership record survives the screen and process; a missing PID isn't recovery.
        val running = if (!config.enabled && snap.hasAppliedMarker) {
            if (!withContext(io) { engine.stop(snap.dir) }) {
                unavailable("Rules are paused, but the display still needs recovery. Retry to restore it.")
                return@serial
            }
            false
        } else snap.running || (config.enabled && snap.moduleState.canStart && withContext(io) { engine.start(snap.dir) })
        // A package-manager failure must not prevent pausing or resetting the display.
        val inventory = withContext(io) {
            try { engine.apps() } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: RuntimeException) { null }
        }
        _state.value = UiState(
            access = Access.Ready, moduleState = snap.moduleState, dir = snap.dir,
            engineOn = config.enabled, running = running,
            rules = rules(inventory.orEmpty()), apps = inventory.orEmpty(), inventoryAvailable = inventory != null,
            error = if (config.enabled && !running && snap.moduleState.canStart) "Rules are enabled, but the engine did not start." else null
        )
    }

    // Null means this request no longer applies (e.g. an app removed by an earlier edit).
    private fun edit(
        transform: (Config) -> Config?,
        applyRuntime: Boolean = false
    ) = serial {
        val current = _state.value
        if (!current.root) return@serial
        val next = transform(config) ?: return@serial
        _state.update { it.copy(busy = true, error = null) }
        if (next != config) {
            when (withContext(io) { engine.save(current.dir, next, revision) }) {
                Engine.SaveResult.Saved -> revision = Engine.revisionOf(next.toJson())
                Engine.SaveResult.Changed -> { configChanged(); return@serial }
                Engine.SaveResult.ModuleMismatch -> { moduleMismatch(); return@serial }
                Engine.SaveResult.Failed -> {
                    unavailable("Could not confirm the configuration was saved. Refresh before editing again.")
                    return@serial
                }
            }
        } else if (applyRuntime) {
            // A reset while already paused needs no disk write, but an external
            // editor may have enabled rules since this screen was loaded.
            val now = when (val inspection = withContext(io) { engine.inspect() }) {
                is Engine.Inspection.Ready -> inspection.snapshot
                Engine.Inspection.ModuleMismatch -> { moduleMismatch(); return@serial }
                Engine.Inspection.Unavailable -> {
                    unavailable("Could not confirm the current configuration. Refresh before trying again.")
                    return@serial
                }
            }
            if (now.dir != current.dir || now.revision != revision) { configChanged(); return@serial }
        }
        config = next
        _state.update { it.copy(engineOn = next.enabled, rules = rules(current.apps)) }
        if (applyRuntime) {
            val ok = withContext(io) {
                if (next.enabled) engine.start(current.dir) else engine.stop(current.dir)
            }
            if (ok) _state.update { it.copy(running = next.enabled) }
            else unavailable(if (next.enabled) "Rules are saved, but the engine did not start."
                else "Rules are paused, but the display reset could not be confirmed.")
        }
    }

    private fun moduleMismatch() =
        unavailable("The module engine doesn't match this app. Install the matching module ZIP and reboot. This app can't stop or start the current engine.")

    private fun configChanged() =
        unavailable("The configuration changed outside this screen. Refresh before trying again.")

    fun setEngine(enabled: Boolean) = edit({
        if (enabled && !_state.value.moduleState.canStart) null else it.copy(enabled = enabled)
    }, applyRuntime = true)

    fun addApps(packages: Set<String>, ratio: String) = edit({ old ->
        val available = _state.value.apps.asSequence().map { it.pkg }
        val newPackages = available.filter {
            it in packages && it !in old.apps && Config.selectablePackage(it)
        }.toSet()
        if (newPackages.isEmpty() || !_state.value.canAddApps) null
        else old.copy(enabled = true, apps = old.apps + newPackages.associateWith { ratio })
    }, applyRuntime = true)

    fun setRatio(pkg: String, ratio: String) = edit({ old ->
        if (pkg in old.apps) old.copy(apps = old.apps + (pkg to ratio)) else null
    })

    fun removeApp(pkg: String) = edit({ old -> old.copy(apps = old.apps - pkg) })

    fun resetDisplay() = setEngine(false)

    private fun rules(apps: List<AppEntry>): List<Rule> {
        val index = apps.associateBy { it.pkg }
        return config.apps.map { (pkg, ratio) ->
            val app = index[pkg]
            Rule(pkg, app?.label ?: pkg, ratio, app?.icon)
        }.sortedWith(compareBy({ rule -> Ratios.ALL.indexOfFirst { it.value == rule.ratio } }, { it.label.lowercase() }))
    }
}
