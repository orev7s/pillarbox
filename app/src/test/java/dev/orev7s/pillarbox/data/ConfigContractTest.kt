package dev.orev7s.pillarbox.data

import org.junit.Assert.*
import org.junit.Test

class ConfigContractTest {
    private fun raw(rule: String) = """{"enabled":true,"apps":{$rule}}"""

    @Test fun roundTripIsSortedAndAcceptsEitherFieldOrder() {
        val cfg = Config(false, mapOf("org.example" to "99:1", "android" to "4:3"))
        assertEquals("""{"enabled":false,"apps":{"android":"4:3","org.example":"99:1"}}""", cfg.toJson())
        val reversed = """{"apps": { "org.example" : "99:1", "android" : "4:3" }, "enabled":false}"""
        assertEquals(cfg, Config.parseOrNull(reversed))
        assertEquals(cfg, Config.parseOrNull("\r\n\t " + cfg.toJson()))
    }

    @Test fun invalidFileNeverBecomesAnAuthoritativeEmptyConfig() {
        for (json in listOf("", "{", "{}", "[]", "null", """{"enabled":false}""",
            """{"apps":[]}""", """{"enabled":"false","apps":{}}""", """{"enabled":false,"apps":null}""",
            """{"enabled":false,"enabled":true,"apps":{}}""", raw(""" "a":"1:1","a":"9:1" """),
            """{"enabled":true,"apps":{},"extra":3}""", raw("") + "!", raw("") + "\u0000",
            raw(""" "bad.pkg":false """), raw(""" "one..two":"1:1" """), raw(""" "com.app":"01:2" """),
            raw(""" "com.app":"0:2" """), raw(""" "com.app":"2:0" """), raw(""" "com.app":"1:100" """),
            raw(""" "9com.app":"4:3" """), raw(""" "a\u0062":"1:1" """),
            raw(""" "com.valid":"4:3","oops!":"4:3" """), """{'enabled':false,'apps':{}}""",
            " ".repeat(Config.MAX_BYTES) + raw(""))) {
            assertNull(json.take(80), Config.parseOrNull(json))
        }
    }

    @Test fun ratiosOnlyYieldFinitePositiveGeometry() {
        assertTrue(Ratios.ALL.all { Ratios.valid(it.value) && Ratios.aspect(it.value) > 0 })
        for (bad in listOf("0:0", "-1:1", "abc", "NaN:3", "5:4:3")) {
            assertEquals(4f / 3f, Ratios.aspect(bad), 0f)
        }
    }

    @Test fun invalidOrOversizedEditsAreNotWritten() {
        assertNull(Engine.writableJson(Config(true, mapOf("com.example" to "0:3"))))
        val cfg = Config(true, (0 until 4500).associate { "com.example.app$it" to "16:9" })
        assertNull(Engine.writableJson(cfg))
    }

    @Test fun snapshotRejectsUntrustedDirIncompleteAndErrorResponses() {
        val cfg = Config.EMPTY.toJson()
        fun snapshot(output: String, code: Int = 0) = Engine.parseSnapshot(Bridge.Result(code, output))
        assertEquals(Engine.Snapshot(Engine.MODULE_DIR, true, Config.EMPTY, revision = Engine.revisionOf("$cfg\n"), moduleState = Engine.ModuleState.Enabled),
            snapshot("${Engine.MODULE_DIR}\nrunning 123\nclear\nenabled\nexisting\n$cfg\n"))
        assertNull(snapshot("${Engine.FALLBACK_DIR}\nstopped\nclear\nstandalone\nexisting\n$cfg", 1))
        assertNull(snapshot("${Engine.FALLBACK_DIR}\nstopped\n"))
        assertNull(snapshot("${Engine.FALLBACK_DIR}\nunknown\nclear\nstandalone\nexisting\n$cfg"))
        assertNull(snapshot("/another/location\nstopped\nclear\nstandalone\nexisting\n$cfg"))
        assertNull(snapshot("${Engine.FALLBACK_DIR}\nstopped\nunknown\n$cfg"))
        assertNull(EngineFiles.command("/other", "true"))
    }
}
