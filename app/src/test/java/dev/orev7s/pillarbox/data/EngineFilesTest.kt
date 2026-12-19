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
    private fun command(body: String, dir: String = Engine.FALLBACK_DIR) = run(EngineFiles.command(dir, body)!!)
    private fun snapshot(): Engine.Snapshot? {
        val r = run(requireNotNull(EngineFiles.probe))
        return Engine.parseSnapshot(r.copy(output = r.output.replace(adb.absolutePath, "/data/adb")))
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
        module.mkdirs()
        manager.mkdirs()
        File(manager, "module.prop").writeText("id=pillarbox")
        File(module, "config.json").writeText(old.toJson())
        val calls = File(module, "calls")
        File(module, "pillarboxd").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"${'$'}1\" >> '${calls.path}'\necho stopped\n")
            setExecutable(true)
        }
        assertEquals(Engine.ModuleState.Enabled, snapshot()!!.moduleState)
        File(manager, "disable").createNewFile()
        assertEquals(Engine.ModuleState.Disabled, snapshot()!!.moduleState)
        assertFalse(command(EngineFiles.startDaemon, Engine.MODULE_DIR).success)
        File(manager, "remove").createNewFile()
        val pendingRemoval = snapshot()!!
        assertEquals(Engine.ModuleState.Removing, pendingRemoval.moduleState)
        assertEquals(Engine.MODULE_DIR, pendingRemoval.dir)
        assertEquals(old, pendingRemoval.config)
        assertFalse(command(EngineFiles.startDaemon, Engine.MODULE_DIR).success)
        assertTrue(command("""require_daemon; "${'$'}D/pillarboxd" stop""", Engine.MODULE_DIR).success)
        assertEquals(listOf("status", "status", "status", "stop"), calls.readLines())
        assertFalse(app.exists())
    }

    @Test fun oldConfigIsNotUsedIfModuleIsSelected() {
        legacy.mkdir(); File(legacy, "config.json").writeText(old.toJson())
        File(adb, "modules/pillarbox/module.prop").apply { requireNotNull(parentFile).mkdirs(); writeText("id=pillarbox") }
        assertEquals(Engine.ModuleState.Enabled, snapshot()!!.moduleState)
        assertEquals(Config.EMPTY, snapshot()!!.config)
        assertFalse(command(EngineFiles.initialize(old.toJson())).success)
    }
}
