package dev.orev7s.pillarbox.data

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class BridgeTest {
    private fun command(task: String): ProcessBuilder {
        val cp = listOf(CommandFixture::class.java, Unit::class.java).map {
            File(requireNotNull(it.protectionDomain).codeSource.location.toURI()).absolutePath
        }.joinToString(File.pathSeparator)
        return ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
            "-cp", cp, CommandFixture::class.java.name, task)
    }

    @Test fun stderrAndNonzeroExitRemainDistinctFromSuccess() {
        val result = Bridge.runProcess(command("fail"), 5, TimeUnit.SECONDS)
        assertEquals(7, result.code)
        assertFalse(result.success)
        assertEquals("0\n", result.output.replace("\r\n", "\n"))
    }

    @Test fun missingOrOversizedCommandFailsRatherThanReturningPartialOutput() {
        assertFalse(Bridge.runProcess(ProcessBuilder("pillarbox-nonexistent-test-command"), 1, TimeUnit.SECONDS).success)
        assertFalse(Bridge.runProcess(command("long"), 5, TimeUnit.SECONDS).success)
    }

    @Test(timeout = 5000) fun deadlineReturnsBeforeSleepingChildCompletes() {
        assertFalse(Bridge.runProcess(command("sleep"), 100, TimeUnit.MILLISECONDS).success)
    }

    @Test(timeout = 5000) fun interruptedCallerRetainsCancellationSignal() {
        Thread.currentThread().interrupt()
        try {
            assertFalse(Bridge.runProcess(command("sleep"), 30, TimeUnit.SECONDS).success)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted() // keep JUnit's worker reusable
        }
    }
}

object CommandFixture {
    @JvmStatic fun main(args: Array<String>) {
        when (args.single()) {
            "fail" -> { System.err.println("0"); kotlin.system.exitProcess(7) }
            "long" -> print("x".repeat(Bridge.MAX_OUTPUT_BYTES + 1))
            "sleep" -> Thread.sleep(30_000)
        }
    }
}
