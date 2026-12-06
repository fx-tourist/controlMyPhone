package com.controlMyPhone.network

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.junit.Assert.*
import org.junit.Test

class ShellRunnerTest {
    private fun start(mode: String, outputLimit: Int = ShellRunner.MAX_OUTPUT_CHARS): ShellSession {
        val classpath = listOf(ShellRunnerTestChild::class.java, Unit::class.java).map {
            File(requireNotNull(requireNotNull(it.protectionDomain).codeSource).location.toURI()).absolutePath
        }.distinct().joinToString(File.pathSeparator)
        val java = File(requireNotNull(System.getProperty("java.home")), "bin/java" + if (System.getProperty("os.name").orEmpty().startsWith("Windows")) ".exe" else "")
        return ShellSession(ProcessBuilder(java.path, "-cp", classpath, ShellRunnerTestChild::class.java.name, mode, "你好 O'Brien").start(), maxOutputChars = outputLimit)
    }

    @Test
    fun unicodeAndExitStatusSurviveProcessArgumentsAndBothOutputStreams() {
        val result = start("unicode").awaitResult(5_000)
        assertEquals(7, result.exitCode)
        assertEquals("你好 O'Brien ☕", result.stdout)
        assertEquals("错误输出", result.stderr)
    }

    @Test
    fun largeStderrCannotDeadlockStdoutAndOutputRemainsBounded() {
        val result = start("both", 1024).awaitResult(5_000)
        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.startsWith("O".repeat(1024)))
        assertTrue(result.stderr.startsWith("E".repeat(1024)))
        assertTrue(result.stdout.endsWith("[output truncated]"))
        assertTrue(result.stdout.length < 1100)
        assertTrue(result.stderr.length < 1100)
    }

    @Test
    fun deadlineReturnsPromptlyAndTerminatesTheProcess() {
        val session = start("sleep")
        val before = System.nanoTime()
        val result = session.awaitResult(250)
        assertEquals(-1, result.exitCode)
        assertTrue(result.timedOut)
        assertTrue(result.stderr.contains("timed out after 250ms"))
        assertTrue((System.nanoTime() - before) / 1_000_000 < 2_000)
        awaitTerminated(session)
    }

    @Test
    fun coroutineCancellationAlsoCleansUpTheProcess() = runBlocking {
        val started = CompletableDeferred<ShellSession>()
        val job = launch(Dispatchers.Default) {
            runInterruptible {
                val session = start("sleep")
                started.complete(session)
                session.awaitResult(null)
            }
        }
        val session = started.await()
        job.cancelAndJoin()
        awaitTerminated(session)
    }

    @Test
    fun longShellDeadlineIsNotClampedToTheUiWatchdog() {
        assertEquals(30_000L, ShellRunner.effectiveTimeoutMs(30_000))
        assertEquals(3_600_000L, ShellRunner.effectiveTimeoutMs(0))
        assertEquals(3_600_000L, ShellRunner.effectiveTimeoutMs(Long.MAX_VALUE))
        assertEquals("'O'\"'\"'Brien'", ShellRunner.quote("O'Brien"))
    }

    private fun awaitTerminated(session: ShellSession) {
        repeat(100) {
            try { session.process.exitValue(); return } catch (_: IllegalThreadStateException) { Thread.sleep(20) }
        }
        fail("Cancelled process is still running")
    }
}

object ShellRunnerTestChild {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args[0]) {
            "unicode" -> {
                System.out.write((args[1] + " ☕").toByteArray(Charsets.UTF_8))
                System.err.write("错误输出".toByteArray(Charsets.UTF_8))
                System.exit(7)
            }
            "both" -> {
                System.err.write(ByteArray(300_000) { 'E'.code.toByte() })
                System.err.flush()
                System.out.write(ByteArray(300_000) { 'O'.code.toByte() })
            }
            "sleep" -> Thread.sleep(10_000)
        }
    }
}
