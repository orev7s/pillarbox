package dev.orev7s.pillarbox.data

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Runs the production shell in private scratch directories, never with su or a real device. */
class EngineFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val adb get() = File(temp.root, "adb")
    private val app get() = File(adb, "pillarbox-app")
    private val module get() = File(adb, "pillarbox")
    private val manager get() = File(adb, "modules/pillarbox")
    private val legacy get() = File(temp.root, "legacy")
    private val bin get() = File(temp.root, "bin")
    private val old = Config(true, mapOf("org.example.game" to "16:9"))

    @Before fun fixture() {
        assumeTrue("Linux shell fixture", System.getProperty("os.name") == "Linux")
        adb.mkdir(); bin.mkdir()
        // Real permissions and sizes; emulate only ownership for test-user-owned paths.
        File(bin, "stat").apply {
            writeText("""#!/bin/sh
                if [ "${'$'}2" = '%u:%a' ]; then echo "0:${'$'}(/usr/bin/stat -c '%a' "${'$'}3")"; else exec /usr/bin/stat "${'$'}@"; fi
            """.trimIndent())
            setExecutable(true)
        }
    }

    private fun run(script: String): Bridge.Result {
        val relocated = script.replace("/data/adb", adb.absolutePath)
            .replace("/data/local/tmp/pillarbox", legacy.absolutePath)
        val cmd = ProcessBuilder("sh", "-c", relocated)
        cmd.environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
        return Bridge.runProcess(cmd, 5, TimeUnit.SECONDS)
    }
    private fun command(body: String, dir: String = Engine.FALLBACK_DIR, digest: String? = null) =
        run(EngineFiles.command(dir, body, digest)!!)

    private fun inspect(digest: String? = null): Engine.Inspection {
        val r = run(requireNotNull(EngineFiles.probe(digest)))
        return Engine.parseInspection(r.copy(output = r.output.replace(adb.absolutePath, "/data/adb")))
    }

    private fun snapshot(digest: String? = null): Engine.Snapshot? =
        (inspect(digest) as? Engine.Inspection.Ready)?.snapshot

    private fun moduleDaemon(): File {
        module.mkdir(); manager.mkdirs()
        File(manager, "module.prop").writeText("id=pillarbox")
        val calls = File(module, "calls")
        return File(module, "pillarboxd").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"${'$'}1\" >> '${calls.path}'\necho stopped\n")
            setExecutable(true)
        }
    }

    @Test fun legacyMigrationReadsOnlyConfigAndDoesNotRunItsExecutable() {
        legacy.mkdir()
        val config = File(legacy, "config.json").apply { writeText(old.toJson()) }
        val marker = File(temp.root, "unexpected")
        File(legacy, "pillarboxd").apply {
            writeText("#!/bin/sh\ntouch '${marker.path}'\nexit 99\n"); setExecutable(true)
        }
        val snap = snapshot()!!
        assertEquals(old, snap.config)
        assertTrue(command(EngineFiles.initialize(snap.config.toJson())).success)
        assertEquals(old.toJson(), File(app, "config.json").readText())
        assertEquals(old.toJson(), config.readText())
        assertFalse(marker.exists())
    }

    @Test fun existingConfigSurvivesInitializationAndUnreadableConfigDoesNotResetToEmpty() {
        assertTrue(command(EngineFiles.initialize(old.toJson())).success)
        assertTrue(command(EngineFiles.initialize(Config.EMPTY.toJson())).success)
        assertEquals(old, snapshot()!!.config)
        File(app, "config.json").writeText("not json")
        assertNull(snapshot())
        assertEquals("not json", File(app, "config.json").readText())
    }

    @Test fun snapshotReportsDurableOwnershipEvenWithoutARunningWorker() {
        assertTrue(command(EngineFiles.initialize(Config.EMPTY.toJson())).success)
        assertFalse(snapshot()!!.hasAppliedMarker)
        File(app, "applied").writeText("2128x1600\n")
        val snap = snapshot()!!
        assertFalse(snap.running)
        assertTrue(snap.hasAppliedMarker)
    }

    @Test fun atomicSaveReturnsFailureAndPreservesPriorDataWhenRenameFails() {
        assertTrue(command(EngineFiles.initialize(old.toJson())).success)
        File(bin, "mv").apply { writeText("#!/bin/sh\nexit 1\n"); setExecutable(true) }
        assertFalse(command(EngineFiles.replaceConfig(Config.EMPTY.toJson(), snapshot()!!.revision)).success)
        assertEquals(old, snapshot()!!.config)
        assertFalse(app.list()!!.any { it.startsWith(".stage.") })
    }

    @Test fun staleVersionPreservesExternalFileAndAllowsAnEditAfterRefresh() {
        assertTrue(command(EngineFiles.initialize(old.toJson())).success)
        val path = File(app, "config.json")
        val before = snapshot()!!.revision
        // A documented manual edit can use any supported field order/whitespace.
        val manual = """{ "apps":{}, "enabled":true }""" + "\n"
        path.writeText(manual)
        val result = command(EngineFiles.replaceConfig(Config.EMPTY.toJson(), before))
        assertEquals(3, result.code)
        assertEquals(manual, path.readText())
        val current = snapshot()!!
        assertEquals(Config(true, emptyMap()), current.config)
        assertTrue(command(EngineFiles.replaceConfig(Config.EMPTY.toJson(), current.revision)).success)
        assertEquals(Config.EMPTY, snapshot()!!.config)
        assertFalse(app.list()!!.any { it.startsWith(".stage.") })
    }

    @Test fun twoEditorsCannotPublishFromTheSameObservedRevision() {
        assertTrue(command(EngineFiles.initialize(Config.EMPTY.toJson())).success)
        val observed = snapshot()!!.revision
        val candidates = listOf(old, Config(true, mapOf("org.other" to "3:2")))
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val attempts = candidates.map { cfg ->
                pool.submit<Int> {
                    start.await()
                    command(EngineFiles.replaceConfig(cfg.toJson(), observed)).code
                }
            }
            start.countDown()
            val codes = attempts.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(listOf(0, 3), codes.sorted())
            assertEquals(candidates[codes.indexOf(0)], snapshot()!!.config)
            assertFalse(app.list()!!.any { it.startsWith(".stage.") })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun importedRawJsonGetsTheRevisionOfItsInitializedRepresentation() {
        legacy.mkdir()
        File(legacy, "config.json").writeText(" \n" + old.toJson() + "\n")
        val imported = snapshot()!!
        assertTrue(command(EngineFiles.initialize(imported.config.toJson())).success)
        assertTrue(command(EngineFiles.replaceConfig(Config.EMPTY.toJson(), imported.revision)).success)
    }

    @Test fun unsafeDirectoryAndIncorrectModeFailClosed() {
        Files.setPosixFilePermissions(adb.toPath(), PosixFilePermissions.fromString("rwxrwxr-x"))
        assertNull(snapshot())
        assertFalse(command(EngineFiles.initialize(old.toJson())).success)
        assertFalse(app.exists())
    }

    @Test fun disabledOrRemovedModuleRetainsHomeAndCanStopButNotStart() {
        val digest = Engine.revisionOf(moduleDaemon().readText())
        File(module, "config.json").writeText(old.toJson())
        val calls = File(module, "calls")
        assertEquals(Engine.ModuleState.Enabled, snapshot(digest)!!.moduleState)
        assertTrue(command(EngineFiles.startDaemon, Engine.MODULE_DIR, digest).success)
        File(manager, "disable").createNewFile()
        assertEquals(Engine.ModuleState.Disabled, snapshot(digest)!!.moduleState)
        assertFalse(command(EngineFiles.startDaemon, Engine.MODULE_DIR, digest).success)
        File(manager, "remove").createNewFile()
        File(module, "applied").writeText("2128x1600\n")
        val pendingRemoval = snapshot(digest)!!
        assertTrue(pendingRemoval.hasAppliedMarker)
        assertEquals(Engine.ModuleState.Removing, pendingRemoval.moduleState)
        assertEquals(Engine.MODULE_DIR, pendingRemoval.dir)
        assertEquals(old, pendingRemoval.config)
        assertFalse(command(EngineFiles.startDaemon, Engine.MODULE_DIR, digest).success)
        assertTrue(command(EngineFiles.stopDaemon, Engine.MODULE_DIR, digest).success)
        assertEquals(listOf("status", "start", "status", "status", "stop"), calls.readLines())
        assertFalse(app.exists())
    }

    @Test fun mismatchedModuleCannotRunEvenStatusOrOverwriteConfig() {
        val program = moduleDaemon()
        val wrong = Engine.revisionOf(program.readText() + "# Different build\n")
        val cfg = File(module, "config.json").apply { writeText(old.toJson()) }
        assertEquals(Engine.Inspection.ModuleMismatch, inspect(wrong))
        assertEquals(EngineFiles.MODULE_MISMATCH, command(EngineFiles.startDaemon, Engine.MODULE_DIR, wrong).code)
        assertEquals(EngineFiles.MODULE_MISMATCH, command(EngineFiles.stopDaemon, Engine.MODULE_DIR, wrong).code)
        val revision = Engine.revisionOf(cfg.readText())
        val save = EngineFiles.replaceConfig(Config.EMPTY.toJson(), revision)
        assertEquals(EngineFiles.MODULE_MISMATCH, command(save, Engine.MODULE_DIR, wrong).code)
        assertEquals(old.toJson(), cfg.readText())
        assertFalse(File(module, "calls").exists())
        program.delete()
        assertEquals(Engine.Inspection.ModuleMismatch, inspect(wrong))
        assertFalse(app.exists())
    }

    @Test fun oldConfigIsNotUsedIfModuleIsSelected() {
        legacy.mkdir(); File(legacy, "config.json").writeText(old.toJson())
        val digest = Engine.revisionOf(moduleDaemon().readText())
        assertEquals(Engine.ModuleState.Enabled, snapshot(digest)!!.moduleState)
        assertEquals(Config.EMPTY, snapshot(digest)!!.config)
        assertFalse(command(EngineFiles.initialize(old.toJson())).success)
    }
}
