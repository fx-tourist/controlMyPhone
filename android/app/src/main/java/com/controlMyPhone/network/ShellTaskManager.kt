package com.controlMyPhone.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class TaskStatus { RUNNING, COMPLETED, FAILED, KILLED }

data class ShellTask(
    val name: String,
    val command: String,
    val useRoot: Boolean,
    val startTime: Long = System.currentTimeMillis(),
    @Volatile var status: TaskStatus = TaskStatus.RUNNING,
    @Volatile var exitCode: Int? = null,
    @Volatile var session: ShellSession? = null,
    @Volatile var job: Job? = null,
    @Volatile var failure: String? = null
)

object ShellTaskManager {
    private val tasksMap = ConcurrentHashMap<String, ShellTask>()

    fun runTask(command: String, taskName: String? = null, useRoot: Boolean = false, scope: CoroutineScope): Pair<Boolean, String> {
        if (command.isBlank()) return false to "Command is empty"
        val name = taskName?.trim()?.takeIf { it.isNotEmpty() } ?: "task_" + UUID.randomUUID().toString().take(8)
        val task = ShellTask(name, command, useRoot)
        synchronized(tasksMap) {
            if (tasksMap[name]?.status == TaskStatus.RUNNING) return false to "Task with name '$name' is already running"
            tasksMap[name] = task
        }
        task.job = scope.launch(Dispatchers.IO) {
            try {
                val result = runInterruptible {
                    if (task.status != TaskStatus.RUNNING) throw InterruptedException()
                    val session = ShellRunner.start(command, useRoot)
                    task.session = session
                    if (task.status != TaskStatus.RUNNING) {
                        session.terminate()
                        throw InterruptedException()
                    }
                    session.awaitResult(null)
                }
                synchronized(task) {
                    if (task.status == TaskStatus.RUNNING) {
                        task.exitCode = result.exitCode
                        task.status = if (result.exitCode == 0) TaskStatus.COMPLETED else TaskStatus.FAILED
                    }
                }
            } catch (e: CancellationException) {
                task.session?.terminate()
                synchronized(task) { if (task.status == TaskStatus.RUNNING) task.status = TaskStatus.KILLED }
                throw e
            } catch (e: Exception) {
                task.session?.terminate()
                synchronized(task) {
                    if (task.status == TaskStatus.RUNNING) {
                        task.failure = e.localizedMessage ?: "Shell task failed"
                        task.exitCode = -1
                        task.status = TaskStatus.FAILED
                    }
                }
            }
        }
        return true to name
    }

    fun getTask(name: String): Triple<Boolean, String, JsonObject?> {
        val task = tasksMap[name] ?: return Triple(false, "Task '$name' not found or already retrieved and deleted", null)
        val status = task.status
        val data = buildJsonObject {
            put("taskName", task.name)
            put("command", task.command)
            put("status", status.name)
            put("exitCode", task.exitCode)
            put("stdout", task.session?.stdout.orEmpty())
            put("stderr", listOf(task.session?.stderr.orEmpty(), task.failure.orEmpty()).filter { it.isNotBlank() }.joinToString("\n"))
            put("startTime", task.startTime)
            put("elapsedTimeMs", System.currentTimeMillis() - task.startTime)
        }
        if (status != TaskStatus.RUNNING) tasksMap.remove(name, task)
        return Triple(true, "Task status retrieved (status=$status)", data)
    }

    fun getTaskList(): JsonArray = JsonArray(tasksMap.values.map { task ->
        buildJsonObject {
            put("taskName", task.name)
            put("command", task.command)
            put("status", task.status.name)
            put("exitCode", task.exitCode)
            put("startTime", task.startTime)
            put("elapsedTimeMs", System.currentTimeMillis() - task.startTime)
        }
    })

    fun killTask(name: String): Pair<Boolean, String> {
        val task = tasksMap[name] ?: return false to "Task '$name' not found"
        synchronized(task) { task.status = TaskStatus.KILLED }
        task.session?.terminate()
        task.job?.cancel()
        tasksMap.remove(name, task)
        return true to "Task '$name' killed successfully"
    }
}
