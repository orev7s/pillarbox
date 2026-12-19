package dev.orev7s.pillarbox.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

object Bridge {

    data class Result(val code: Int, val output: String) {
        val success: Boolean get() = code == 0
    }

    // Includes space for a complete valid config plus the short snapshot header.
    internal const val MAX_OUTPUT_BYTES = Config.MAX_BYTES + 4096

    fun sh(cmd: String, timeoutSec: Long = 20): Result =
        runProcess(ProcessBuilder("su", "-c", cmd), timeoutSec, TimeUnit.SECONDS)

    internal fun runProcess(builder: ProcessBuilder, timeout: Long, unit: TimeUnit): Result {
        val process = try {
            builder.redirectErrorStream(true).start()
        } catch (e: IOException) {
            return Result(-1, e.message ?: "Command unavailable")
        } catch (e: SecurityException) {
            return Result(-1, e.message ?: "Command denied")
        }

        // Only the reader owns the output buffer. Never return a partial/truncated config.
        var captured: String? = null
        val reader = Thread({
            try {
                process.inputStream.use { input ->
                    val result = ByteArrayOutputStream()
                    val chunk = ByteArray(4096)
                    var tooLarge = false
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        if (result.size() + n > MAX_OUTPUT_BYTES) tooLarge = true
                        if (!tooLarge) result.write(chunk, 0, n)
                    }
                    if (!tooLarge) captured = result.toString("UTF-8")
                }
            } catch (_: IOException) {
                // A failed read is not a successful response, even if the command exited zero.
            }
        }, "pillarbox-command-output").apply { isDaemon = true }
        return try {
            process.outputStream.close()
            reader.start()
            if (!process.waitFor(timeout, unit)) {
                Result(-1, "Command timed out")
            } else {
                // A child retaining the pipe must not block the caller indefinitely.
                reader.join(500)
                if (reader.isAlive) Result(-1, "Incomplete command output")
                else captured?.let { Result(process.exitValue(), it) }
                    ?: Result(-1, "Command output unreadable or too large")
            }
        } catch (e: IOException) {
            Result(-1, e.message ?: "Command failed")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Result(-1, "Command interrupted")
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    fun rootAvailable(): Boolean = sh("id -u", 12).let { it.success && it.output.trim() == "0" }
}
