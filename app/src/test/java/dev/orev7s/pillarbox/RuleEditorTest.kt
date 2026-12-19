package dev.orev7s.pillarbox

import dev.orev7s.pillarbox.data.AppEntry
import dev.orev7s.pillarbox.data.Config
import dev.orev7s.pillarbox.data.Engine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuleEditorTest {
    private class MemoryEngine : EngineAccess {
        var root = true
        var readable = true
        var versionMatches = true
        var canPrepare = true
        var canSave = true
        var canStart = true
        var canStop = true
        var canList = true
        var live = false
        var hasAppliedMarker = false
        var moduleState = Engine.ModuleState.Standalone
        var stops = 0
        var disk = Config.EMPTY
        var installed = listOf("a.game", "b.game")
        var saves = 0
        var starts = 0
        var ensures = 0
        override fun hasRoot() = root
        override fun inspect(): Engine.Inspection = when {
            !versionMatches -> Engine.Inspection.ModuleMismatch
            !readable -> Engine.Inspection.Unavailable
            else -> Engine.Inspection.Ready(Engine.Snapshot("test", live, disk, hasAppliedMarker, moduleState = moduleState))
        }
        override fun ensure(dir: String, config: Config): Boolean {
            ensures++
            return canPrepare
        }
        override fun apps(): List<AppEntry> {
            check(canList) { "inventory unavailable" }
            return installed.map { AppEntry(it, it, null, false) }
        }
        override fun save(dir: String, config: Config, expectedRevision: String): Engine.SaveResult {
            saves++
            if (!canSave) return Engine.SaveResult.Failed
            if (Engine.revisionOf(disk.toJson()) != expectedRevision) return Engine.SaveResult.Changed
            disk = config
            return Engine.SaveResult.Saved
        }
        override fun start(dir: String): Boolean {
            starts++
            if (canStart) live = true
            return canStart
        }
        override fun stop(dir: String): Boolean {
            stops++
            if (canStop) { live = false; hasAppliedMarker = false }
            return canStop
        }
    }

    @Test fun deniedAndUnreadableStatesCannotOverwriteConfiguration() = runBlocking {
        val backend = MemoryEngine().apply {
            root = false
            disk = Config(false, mapOf("known.app" to "5:4"))
        }
        val editor = RuleEditor(this, backend, Dispatchers.Unconfined)
        assertEquals(Access.Loading, editor.state.value.access)
        editor.refresh().join()
        assertEquals(Access.RootDenied, editor.state.value.access)
        editor.setEngine(true).join()
        backend.root = true
        backend.readable = false
        editor.refresh().join()
        assertEquals(Access.Unavailable, editor.state.value.access)
        editor.removeApp("known.app").join()
        assertEquals(0, backend.ensures)
        assertEquals(0, backend.saves)
        backend.readable = true
        backend.canPrepare = false
        editor.refresh().join()
        assertEquals(Access.Unavailable, editor.state.value.access)
        backend.canPrepare = true
        editor.refresh().join()
        assertEquals("known.app", editor.state.value.rules.single().pkg)
    }

    @Test fun rapidEditsUseLastCommittedRuleSetAndDoNotResurrectRemovedApps() = runBlocking {
        val backend = MemoryEngine()
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        listOf(
            editor.addApps(setOf("a.game"), "4:3"),
            editor.addApps(setOf("b.game"), "5:4"),
            editor.setRatio("a.game", "1:1"),
            editor.removeApp("b.game"),
            editor.setRatio("b.game", "3:2")
        ).joinAll()
        assertEquals(mapOf("a.game" to "1:1"), backend.disk.apps)
        assertEquals("1:1", editor.state.value.rules.single().ratio)
        assertFalse(editor.state.value.busy)
    }

    @Test fun additionsMatchDaemonExclusionsButLegacyEntriesCanStillBeRemoved() = runBlocking {
        val ignored = setOf("com.android.systemui", "com.miui.home", "com.android.launcher",
            "com.android.launcher3", "com.google.android.apps.nexuslauncher", "dev.orev7s.pillarbox")
        val backend = MemoryEngine().apply {
            disk = Config(false, mapOf("com.android.launcher3" to "1:1"))
            installed = ignored.toList() + "com.android.settings"
        }
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        assertEquals("com.android.launcher3", editor.state.value.rules.single().pkg)
        editor.addApps(ignored + "not.installed", "4:3").join()
        assertEquals(0, backend.saves)
        assertEquals(0, backend.starts)
        editor.removeApp("com.android.launcher3").join()
        editor.addApps(ignored + "com.android.settings", "4:3").join()
        assertEquals(mapOf("com.android.settings" to "4:3"), backend.disk.apps)
        assertEquals(1, backend.starts)
    }

    @Test fun duplicateAddDoesNotOverrideRatioOrReenablePausedRules() = runBlocking {
        val backend = MemoryEngine().apply { disk = Config(false, mapOf("a.game" to "4:3")) }
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        editor.addApps(setOf("a.game"), "1:1").join()
        assertEquals(0, backend.saves)
        assertEquals(0, backend.starts)
        assertFalse(editor.state.value.engineOn)
        assertEquals("4:3", editor.state.value.rules.single().ratio)
    }

    @Test fun saveFailureKeepsPreviousRulesAndBlocksQueuedEditsUntilRefresh() = runBlocking {
        val backend = MemoryEngine().apply { disk = Config(false, mapOf("a.game" to "4:3")) }
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        backend.canSave = false
        listOf(
            editor.addApps(setOf("b.game"), "1:1"),
            editor.removeApp("a.game")
        ).joinAll()
        assertEquals(1, backend.saves)
        assertEquals(0, backend.starts)
        assertFalse(editor.state.value.engineOn)
        assertEquals(Access.Unavailable, editor.state.value.access)
        assertEquals(mapOf("a.game" to "4:3"), backend.disk.apps)
        backend.canSave = true
        editor.refresh().join()
        assertEquals("a.game", editor.state.value.rules.single().pkg)
    }

    @Test fun staleEditorPreservesNewerRulesAndDoesNotRestartUntilRefreshed() = runBlocking {
        val backend = MemoryEngine().apply { disk = Config(false, mapOf("a.game" to "1:1")) }
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        val external = Config(false, mapOf("a.game" to "4:3", "another.game" to "5:4"))
        backend.disk = external
        editor.addApps(setOf("b.game"), "3:2").join()
        assertEquals(external, backend.disk)
        assertEquals(0, backend.starts)
        assertEquals(Access.Unavailable, editor.state.value.access)
        assertTrue(editor.state.value.error!!.contains("changed outside"))
        editor.refresh().join()
        editor.addApps(setOf("b.game"), "3:2").join()
        assertEquals(external.apps + ("b.game" to "3:2"), backend.disk.apps)
        assertEquals(1, backend.starts)
    }

    @Test fun alreadyPausedResetDoesNotRewriteAndRejectsStaleState() = runBlocking {
        val backend = MemoryEngine()
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        backend.canSave = false
        editor.resetDisplay().join()
        assertEquals(0, backend.saves)
        assertEquals(1, backend.stops)
        backend.disk = Config(true, mapOf("another.game" to "4:3"))
        editor.resetDisplay().join()
        assertEquals(1, backend.stops)
        assertEquals(Access.Unavailable, editor.state.value.access)
        assertTrue(backend.disk.enabled)
    }

    @Test fun daemonErrorsAreNotPresentedAsSuccessfulStartsOrResets() = runBlocking {
        val backend = MemoryEngine().apply { disk = Config(true, emptyMap()); canStart = false }
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        assertTrue(editor.state.value.engineOn)
        assertFalse(editor.state.value.running)
        assertNotNull(editor.state.value.error)
        backend.canStart = true
        editor.refresh().join()
        assertTrue(editor.state.value.running)
        backend.canStop = false
        editor.resetDisplay().join()
        assertFalse(backend.disk.enabled)
        assertTrue(backend.live)
        assertEquals(Access.Unavailable, editor.state.value.access)
        assertNotNull(editor.state.value.error)
    }

    @Test fun incompatibleModuleNeverPreparesOrAppliesAndShowsRebootGuidance() = runBlocking {
        val backend = MemoryEngine().apply {
            versionMatches = false
            disk = Config(true, mapOf("a.game" to "4:3"))
        }
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        editor.resetDisplay().join()
        assertEquals(Access.Unavailable, editor.state.value.access)
        assertTrue(editor.state.value.error!!.contains("matching module ZIP and reboot"))
        assertEquals(0, backend.ensures)
        assertEquals(0, backend.starts)
        assertEquals(0, backend.stops)
        assertEquals(0, backend.saves)
    }

    @Test fun managerPauseBlocksAutomaticAndExplicitStartsButAllowsRecovery() = runBlocking {
        for (disabled in listOf(Engine.ModuleState.Disabled, Engine.ModuleState.Removing)) {
            val backend = MemoryEngine().apply {
                disk = Config(true, mapOf("a.game" to "4:3"))
                hasAppliedMarker = true
                moduleState = disabled
            }
            val editor = RuleEditor(this, backend)
            editor.refresh().join()
            assertEquals(disabled, editor.state.value.moduleState)
            assertFalse(editor.state.value.canStart)
            assertFalse(editor.state.value.canAddApps)
            editor.setEngine(true).join()
            editor.addApps(setOf("b.game"), "1:1").join()
            assertEquals(0, backend.starts)
            assertEquals(0, backend.saves)
            editor.resetDisplay().join()
            assertFalse(backend.disk.enabled)
            assertFalse(backend.hasAppliedMarker)
            assertEquals(1, backend.stops)
        }
    }

    @Test fun retryAndReopenRecoverPausedDisplayEvenWithoutAWorker() = runBlocking {
        val backend = MemoryEngine().apply {
            disk = Config(true, emptyMap())
            live = true
            hasAppliedMarker = true
            canStop = false
        }
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        editor.resetDisplay().join()
        backend.live = false // worker exited, restoration did not
        assertFalse(backend.disk.enabled)
        editor.refresh().join()
        assertEquals(Access.Unavailable, editor.state.value.access)
        assertEquals(2, backend.stops)
        val reopened = RuleEditor(this, backend)
        reopened.refresh().join()
        assertEquals(Access.Unavailable, reopened.state.value.access)
        assertTrue(reopened.state.value.error!!.contains("recovery"))
        assertEquals(3, backend.stops)
        backend.canStop = true
        reopened.refresh().join()
        assertEquals(Access.Ready, reopened.state.value.access)
        assertNull(reopened.state.value.error)
        assertFalse(reopened.state.value.running)
        assertFalse(backend.hasAppliedMarker)
        reopened.refresh().join()
        assertEquals(4, backend.stops) // Nothing to recover now; leave the display alone.
        assertEquals(0, backend.starts)
        assertEquals(1, backend.saves)
    }

    @Test fun pausedRatioEditsAndInventoryFailureNeverStartDaemon() = runBlocking {
        val backend = MemoryEngine().apply {
            disk = Config(false, mapOf("a.game" to "4:3"))
            canList = false
        }
        val editor = RuleEditor(this, backend)
        editor.refresh().join()
        assertTrue(editor.state.value.editable)
        assertFalse(editor.state.value.inventoryAvailable)
        assertNotNull(editor.state.value.notice)
        editor.addApps(setOf("b.game"), "3:2").join()
        editor.setRatio("a.game", "1:1").join()
        assertEquals(Config(false, mapOf("a.game" to "1:1")), backend.disk)
        assertEquals(0, backend.starts)
        assertFalse(editor.state.value.inventoryAvailable)
        assertTrue(editor.state.value.notice!!.contains("installed apps"))
        backend.canList = true
        editor.refresh().join()
        assertNull(editor.state.value.notice)
    }
}
