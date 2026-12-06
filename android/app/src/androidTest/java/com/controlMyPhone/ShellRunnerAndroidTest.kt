package com.controlMyPhone

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.controlMyPhone.network.ShellRunner
import com.controlMyPhone.network.ShellTaskManager
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShellRunnerAndroidTest {
    private fun marker(): File = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "shell-qa-${UUID.randomUUID()}")

    @Test
    fun unicodeAndBothStreamsAreExact() = runBlocking {
        val result = ShellRunner.execute("printf '%s' \"你好 O'Brien ☕\"; printf '%s' '错误输出' >&2")
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("你好 O'Brien ☕", result.stdout)
        assertEquals("错误输出", result.stderr)
    }

    @Test
    fun largeStderrDoesNotBlockStdout() = runBlocking {
        val result = ShellRunner.execute("head -c 200000 /dev/zero | tr '\\000' E >&2; head -c 200000 /dev/zero | tr '\\000' O", timeoutMs = 10000)
        assertEquals(0, result.exitCode)
        assertEquals(200000, result.stdout.length)
        assertEquals(200000, result.stderr.length)
    }

    @Test
    fun timeoutStopsDescendantsBeforeTheyCanWrite() = runBlocking {
        val file = marker()
        val before = System.nanoTime()
        val result = ShellRunner.execute("sleep 2; printf orphan > ${ShellRunner.quote(file.path)}", timeoutMs = 200)
        assertEquals(-1, result.exitCode)
        assertTrue(result.stderr.contains("timed out after 200ms"))
        assertTrue((System.nanoTime() - before) / 1_000_000 < 1500)
        delay(2300)
        assertFalse("Timed-out child is still running", file.exists())
    }

    @Test
    fun cancellationStopsDescendants() = runBlocking {
        val file = marker()
        val job = launch(Dispatchers.Default) {
            ShellRunner.execute("sleep 2; printf orphan > ${ShellRunner.quote(file.path)}", timeoutMs = 10000)
        }
        delay(200)
        job.cancelAndJoin()
        delay(2300)
        assertFalse("Cancelled child is still running", file.exists())
    }

    @Test
    fun backgroundCommandOutlivesItsLauncher() = runBlocking {
        val file = marker()
        val result = ShellRunner.execute("sleep 0.2; printf done > ${ShellRunner.quote(file.path)}", isBackground = true)
        assertEquals(result.stderr, 0, result.exitCode)
        delay(700)
        assertEquals("done", file.readText())
        assertTrue(result.stdout.contains("/files/control_shell.log"))
        file.delete()
        Unit
    }

    @Test
    fun managedTasksPreserveUnicodeAndCanBeKilled() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val name = "qa_" + UUID.randomUUID().toString()
        val file = marker()
        try {
            assertTrue(ShellTaskManager.runTask("printf '%s' '任务中文'", name, scope = scope).first)
            var result = ShellTaskManager.getTask(name)
            repeat(100) {
                if (result.third?.get("status").toString() == "\"RUNNING\"") {
                    delay(20)
                    result = ShellTaskManager.getTask(name)
                }
            }
            assertTrue(result.first)
            assertEquals("\"COMPLETED\"", result.third?.get("status").toString())
            assertEquals("\"任务中文\"", result.third?.get("stdout").toString())
            assertTrue(ShellTaskManager.runTask("sleep 2; printf orphan > ${ShellRunner.quote(file.path)}", name, scope = scope).first)
            delay(200)
            assertTrue(ShellTaskManager.killTask(name).first)
            delay(2300)
            assertFalse("Killed task child is still running", file.exists())
        } finally {
            ShellTaskManager.killTask(name)
            scope.cancel()
        }
    }
}
