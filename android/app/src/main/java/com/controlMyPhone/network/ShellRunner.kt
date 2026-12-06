package com.controlMyPhone.network

import com.controlMyPhone.accessibility.ShellResult
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.stream.Stream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** 同步命令和异步任务共用 UTF-8、双流排空及进程清理实现。 */
object ShellRunner {
    const val MAX_TIMEOUT_MS = 3_600_000L
    const val MAX_OUTPUT_CHARS = 1_000_000
    @Volatile
    var backgroundLogDirectory: File = File(System.getProperty("java.io.tmpdir") ?: "/sdcard")

    fun effectiveTimeoutMs(requested: Long): Long =
        if (requested <= 0) MAX_TIMEOUT_MS else requested.coerceAtMost(MAX_TIMEOUT_MS)

    fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    fun start(command: String, useRoot: Boolean = false): ShellSession {
        require(command.isNotBlank()) { "Command is empty" }
        val shell = if (useRoot) "su" else "sh"
        if (File("/system/bin/setsid").canExecute()) {
            // 独立进程组使超时/取消也能终止 sleep、管道等子进程。
            // PID 由独立会话内的 shell 报告，兼容会派生子进程的 su 实现。
            val marker = "CMP_" + UUID.randomUUID().toString().replace("-", "")
            val script = "printf '%s:%s\\n' ${quote(marker)} \"\$\$\" >&2\nexec /system/bin/sh -c ${quote(command)}"
            val launcher = "exec /system/bin/setsid /system/bin/sh -c ${quote(script)}"
            return ShellSession(
                ProcessBuilder(shell, "-c", launcher).start(),
                controlMarker = marker,
                terminateGroup = { pid ->
                    ProcessBuilder(shell, "-c", "/system/bin/kill -9 -- -$pid").start()
                }
            )
        }
        return ShellSession(ProcessBuilder(shell, "-c", command).start())
    }

    suspend fun execute(
        command: String,
        useRoot: Boolean = false,
        timeoutMs: Long = 10_000,
        isBackground: Boolean = false
    ): ShellResult {
        if (command.isBlank()) return ShellResult(-1, "", "Command is empty")
        val logPath = File(backgroundLogDirectory, if (useRoot) "control_shell_root.log" else "control_shell.log").absolutePath
        val actualCommand = if (isBackground) {
            "nohup sh -c ${quote(command)} > ${quote(logPath)} 2>&1 < /dev/null &"
        } else command
        return try {
            val result = runInterruptible(Dispatchers.IO) {
                start(actualCommand, useRoot).awaitResult(effectiveTimeoutMs(timeoutMs))
            }
            if (isBackground && result.exitCode == 0) {
                result.copy(stdout = "Background task launched. Logs in $logPath")
            } else result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ShellResult(-1, "", e.localizedMessage ?: "Shell execution failed")
        }
    }
}

/** 使用阻塞进程 API 的部分在可中断 IO 线程上运行，不能阻塞协程取消和返回。 */
class ShellSession(
    val process: Process,
    private val controlMarker: String? = null,
    private val terminateGroup: ((Long) -> Unit)? = null,
    maxOutputChars: Int = ShellRunner.MAX_OUTPUT_CHARS
) {
    private val stopped = AtomicBoolean(false)
    private val groupPid = AtomicLong(0)
    private val out = BoundedShellOutput(maxOutputChars)
    private val err = BoundedShellOutput(maxOutputChars)
    private val stdoutThread = drain(process.inputStream, out, false)
    private val stderrThread = drain(process.errorStream, err, true)

    init {
        process.outputStream.close() // 命令经 argv 传入；交互 stdin 及时收到 EOF。
    }

    val stdout: String get() = out.text()
    val stderr: String get() = err.text()

    private fun drain(stream: InputStream, target: BoundedShellOutput, isStderr: Boolean): Thread =
        Thread({
            try {
                stream.reader(Charsets.UTF_8).use { reader ->
                    if (isStderr && controlMarker != null) {
                        val header = StringBuilder()
                        while (header.length < 160) {
                            val c = reader.read()
                            if (c == -1 || c == '\n'.code) break
                            header.append(c.toChar())
                        }
                        val pid = header.toString().removePrefix("$controlMarker:").toLongOrNull()
                        if (header.startsWith("$controlMarker:") && pid != null && pid > 1) {
                            groupPid.set(pid)
                            if (stopped.get()) terminateGroup?.invoke(pid)
                        } else if (header.isNotEmpty()) {
                            target.append((header.toString() + "\n").toCharArray(), header.length + 1)
                        }
                    }
                    val chars = CharArray(4096)
                    while (true) {
                        val count = reader.read(chars)
                        if (count < 0) break
                        target.append(chars, count) // 达到上限后继续排空管道，避免子进程阻塞。
                    }
                }
            } catch (_: Exception) {
                // 超时和取消关闭管道；已捕获输出仍可查询。
            }
        }, if (isStderr) "ControlShell-stderr" else "ControlShell-stdout").apply {
            isDaemon = true
            start()
        }

    fun awaitResult(timeoutMs: Long?): ShellResult {
        val deadline = timeoutMs?.let { System.nanoTime() + it * 1_000_000 }
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val exit = try { process.exitValue() } catch (_: IllegalThreadStateException) { null }
                if (exit != null && !stdoutThread.isAlive && !stderrThread.isAlive) {
                    return ShellResult(exit, stdout, stderr)
                }
                if (deadline != null && System.nanoTime() >= deadline) {
                    terminate()
                    return ShellResult(-1, stdout, listOf(stderr, "Execution timed out after ${timeoutMs}ms").filter { it.isNotBlank() }.joinToString("\n"), timedOut = true)
                }
                Thread.sleep(10)
            }
        } catch (e: InterruptedException) {
            terminate()
            throw e
        } catch (e: Exception) {
            terminate()
            throw e
        }
    }

    fun terminate() {
        if (!stopped.compareAndSet(false, true)) return
        // root 授权和某些 JDK 管道 close 可能阻塞，清理不能占住命令截止时间。
        Thread({
            try {
                val pid = groupPid.get()
                if (pid > 1) terminateGroup?.invoke(pid)
                terminateJvmDescendants()
            } catch (_: Exception) {
            } finally {
                try { process.destroy() } catch (_: Exception) { }
            }
        }, "ControlShell-cleanup").apply { isDaemon = true; start() }
    }

    private fun terminateJvmDescendants() {
        // Android 旧版没有 ProcessHandle；独立 Android 进程组由上方 kill 处理。
        // 桌面 JVM 回归测试同时清理后代，使用反射保持 Android API 24 兼容。
        val api = Class.forName("java.lang.ProcessHandle")
        val handle = Process::class.java.getMethod("toHandle").invoke(process)
        (api.getMethod("descendants").invoke(handle) as Stream<*>).use { descendants ->
            descendants.toArray().reversed().forEach { child -> api.getMethod("destroyForcibly").invoke(child) }
        }
        api.getMethod("destroyForcibly").invoke(handle)
    }
}

private class BoundedShellOutput(private val limit: Int) {
    private val buffer = StringBuilder()
    private var truncated = false

    @Synchronized
    fun append(chars: CharArray, count: Int) {
        val allowed = (limit - buffer.length).coerceAtLeast(0).coerceAtMost(count)
        buffer.append(chars, 0, allowed)
        if (allowed < count) truncated = true
    }

    @Synchronized
    fun text(): String = buffer.toString().trim() + if (truncated) "\n[output truncated]" else ""
}
