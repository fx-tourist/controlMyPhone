package com.controlMyPhone.network

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.controlMyPhone.accessibility.ControlAccessibilityService
import com.controlMyPhone.screenshot.ScreenshotManager
import com.controlMyPhone.screenshot.ScreenshotException
import com.controlMyPhone.model.CommandActions
import com.controlMyPhone.model.CommandResponse
import com.controlMyPhone.model.ServerMessage
import com.controlMyPhone.model.UiTreeResult
import com.controlMyPhone.ui.overlay.AgentPromptOverlayManager
import com.controlMyPhone.util.getBoolean
import com.controlMyPhone.util.getFloat
import com.controlMyPhone.util.getLong
import com.controlMyPhone.util.getString
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

class CommandExecutor(private val context: Context) {
    private val screenshots = ScreenshotManager(context)
    private val sequenceLock = Mutex()

    companion object {
        private const val TAG = "CommandExecutor"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    }

    suspend fun executeCommand(message: ServerMessage): CommandResponse {
        val service = ControlAccessibilityService.instance
        return try {
            if (message.action == CommandActions.RUN_SEQUENCE) {
                executeSequence(message, service)
            } else if (service != null && message.action in setOf(
                CommandActions.CLICK_NODE, CommandActions.SWIPE_DIRECTION,
                CommandActions.SWIPE_COORDINATES, CommandActions.INPUT_TEXT,
                CommandActions.GET_UI_TREE, CommandActions.TAKE_SCREENSHOT,
                CommandActions.OPEN_APP, CommandActions.CLOSE_APP
            )) {
                service.withSoftKeyboardSuppressed { executeCommandInternal(message, service) }
            } else {
                executeCommandInternal(message, service)
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            CommandResponse(commandId = message.commandId ?: "unknown_cmd", success = false,
                message = error.message ?: "键盘准备失败，已取消操作")
        }
    }

    private suspend fun executeSequence(
        message: ServerMessage,
        service: ControlAccessibilityService?
    ): CommandResponse {
        val sequence = CommandSequence.parse(requireNotNull(message.params))
        val id = message.commandId ?: "unknown_cmd"
        check(sequenceLock.tryLock()) { "已有操作序列正在执行" }
        try {
            suspend fun runSteps() = sequence.run(id) { step ->
                executeCommandInternal(step, service, showPrompt = false)
            }
            val result = if (service != null && sequence.needsKeyboardGuard) {
                service.withSoftKeyboardSuppressed { runSteps() }
            } else runSteps()
            // Report completion in the response, not an overlay that can
            // appear in the next segment screenshot. Explicit prompts remain.
            return result
        } finally {
            sequenceLock.unlock()
        }
    }

    private suspend fun executeCommandInternal(
        message: ServerMessage,
        a11yService: ControlAccessibilityService?,
        showPrompt: Boolean = true
    ): CommandResponse {
        val commandId = message.commandId ?: "unknown_cmd"
        val action = message.action ?: ""
        val params = message.params ?: JsonObject(emptyMap())

        Log.d(TAG, "Executing commandId=$commandId, action=$action")

        if (a11yService == null &&
            action != CommandActions.TAKE_SCREENSHOT &&
            action != CommandActions.OPEN_APP &&
            action != CommandActions.CLOSE_APP &&
            action != CommandActions.GET_INSTALLED_APPS &&
            action != CommandActions.SHOW_PROMPT &&
            action != CommandActions.SHELL_COMMAND &&
            action != CommandActions.RUN_TASK &&
            action != CommandActions.GET_TASK &&
            action != CommandActions.GET_TASK_LIST &&
            action != CommandActions.KILL_TASK) {
            return CommandResponse(
                commandId = commandId,
                success = false,
                message = "Accessibility service is not enabled. Please enable ControlMyPhone Accessibility Service in System Settings."
            )
        }

        val response = try {
            when (action) {
                CommandActions.CLICK_NODE -> {
                    val targetText = params.getString("text")
                    val targetId = params.getString("id")
                    val targetClass = params.getString("className")
                    val targetBounds = params.getString("bounds")
                    val useGesture = params.getBoolean("useGesture", true)

                    val result = a11yService!!.clickNode(
                        targetText = targetText,
                        targetId = targetId,
                        targetClass = targetClass,
                        targetBounds = targetBounds,
                        useGesture = useGesture
                    )

                    CommandResponse(
                        commandId = commandId,
                        success = result.success,
                        message = result.message,
                        data = result.extraData
                    )
                }

                CommandActions.SWIPE_DIRECTION -> {
                    val direction = params.getString("direction") ?: "down"
                    val ratio = params.getFloat("distanceRatio", 0.5f)
                    val duration = params.getLong("durationMs", 300L)
                    val longPressMs = params.getLong("longPressMs", 0L)
                        .let { if (it == 0L) params.getLong("longPressDurationMs", 0L) else it }
                        .let { if (it == 0L) params.getLong("pressDurationMs", 0L) else it }

                    val pauseMs = params.getLong("pauseMs", 100L)
                        .let { if (it == 100L) params.getLong("endPauseMs", 100L) else it }
                        .let { if (it == 100L) params.getLong("pauseDurationMs", 100L) else it }

                    val startText = params.getString("text") ?: params.getString("startText")
                    val startId = params.getString("id") ?: params.getString("startId")
                    val startClass = params.getString("className") ?: params.getString("startClass")
                    val startBounds = params.getString("bounds") ?: params.getString("startBounds")

                    val endText = params.getString("endText")
                    val endId = params.getString("endId")
                    val endClass = params.getString("endClass")
                    val endBounds = params.getString("endBounds")

                    val result = a11yService!!.swipeComponentsOrDirection(
                        direction = direction,
                        distanceRatio = ratio,
                        durationMs = duration,
                        longPressMs = longPressMs,
                        pauseMs = pauseMs,
                        startText = startText,
                        startId = startId,
                        startClass = startClass,
                        startBounds = startBounds,
                        endText = endText,
                        endId = endId,
                        endClass = endClass,
                        endBounds = endBounds
                    )

                    CommandResponse(
                        commandId = commandId,
                        success = result.success,
                        message = result.message
                    )
                }

                CommandActions.SWIPE_COORDINATES -> {
                    val startText = params.getString("startText")
                    val startId = params.getString("startId")
                    val startBounds = params.getString("startBounds")
                    val endText = params.getString("endText")
                    val endId = params.getString("endId")
                    val endBounds = params.getString("endBounds")

                    val longPressMs = params.getLong("longPressMs", 0L)
                        .let { if (it == 0L) params.getLong("longPressDurationMs", 0L) else it }
                        .let { if (it == 0L) params.getLong("pressDurationMs", 0L) else it }

                    val pauseMs = params.getLong("pauseMs", 100L)
                        .let { if (it == 100L) params.getLong("endPauseMs", 100L) else it }
                        .let { if (it == 100L) params.getLong("pauseDurationMs", 100L) else it }

                    val useNodes = !startText.isNullOrBlank() || !startId.isNullOrBlank() ||
                        !endText.isNullOrBlank() || !endId.isNullOrBlank() ||
                        (!params.containsKey("startX") && (!startBounds.isNullOrBlank() || !endBounds.isNullOrBlank()))
                    val result = if (useNodes) {
                        a11yService!!.swipeComponentsOrDirection(
                            durationMs = params.getLong("durationMs", 300L),
                            longPressMs = longPressMs,
                            pauseMs = pauseMs,
                            startText = startText,
                            startId = startId,
                            startBounds = startBounds,
                            endText = endText,
                            endId = endId,
                            endBounds = endBounds
                        )
                    } else {
                        val startX = params.getFloat("startX", 0f)
                        val startY = params.getFloat("startY", 0f)
                        val endX = params.getFloat("endX", 0f)
                        val endY = params.getFloat("endY", 0f)
                        val duration = params.getLong("durationMs", 300L)
                        a11yService!!.swipeCoordinates(
                            startX = startX,
                            startY = startY,
                            endX = endX,
                            endY = endY,
                            durationMs = duration,
                            longPressMs = longPressMs,
                            pauseMs = pauseMs
                        )
                    }

                    CommandResponse(
                        commandId = commandId,
                        success = result.success,
                        message = result.message
                    )
                }

                CommandActions.INPUT_TEXT -> {
                    val text = params.getString("text") ?: ""
                    val targetText = params.getString("targetText")
                    val targetId = params.getString("targetId")

                    val result = a11yService!!.inputText(text, targetText, targetId)
                    CommandResponse(
                        commandId = commandId,
                        success = result.success,
                        message = result.message,
                        data = result.extraData
                    )
                }

                CommandActions.PRESS_KEY -> {
                    val key = params.getString("key") ?: "back"
                    val result = a11yService!!.pressKey(key)
                    CommandResponse(
                        commandId = commandId,
                        success = result.success,
                        message = result.message
                    )
                }

                CommandActions.TAKE_SCREENSHOT -> {
                    val maxWidth = params.getLong("maxWidth", 1280L).toInt()
                    val quality = params.getLong("quality", 60L).toInt()

                    try {
                        val shotData = screenshots.capture(a11yService, maxWidth, quality)
                        val dataObj = buildJsonObject {
                            put("image", shotData.base64Image)
                            put("width", shotData.width)
                            put("height", shotData.height)
                            put("originalWidth", shotData.originalWidth)
                            put("originalHeight", shotData.originalHeight)
                            put("scaleRatio", shotData.scaleRatio)
                            put("backend", shotData.backend)
                            put("containsSecureLayers", shotData.containsSecureLayers)
                        }
                        CommandResponse(commandId = commandId, success = true,
                            message = "Screenshot captured successfully (${shotData.backend}, ${shotData.width}x${shotData.height}, quality=$quality)",
                            data = dataObj)
                    } catch (error: ScreenshotException) {
                        CommandResponse(commandId = commandId, success = false, message = error.message,
                            data = buildJsonObject { put("errorCode", error.code) })
                    }
                }

                CommandActions.GET_UI_TREE -> {
                    val cleanNoise = params.getBoolean("cleanNoise", true)
                    val maxDepth = params.getLong("maxDepth", 0L).toInt().let { if (it <= 0) 100 else it }
                    val maxNodes = params.getLong("maxNodes", 0L).toInt().let { if (it <= 0) Int.MAX_VALUE else it }

                    val treeResult: UiTreeResult = a11yService!!.getUiTreeResult(cleanNoise, maxDepth, maxNodes)
                    val dataObj = json.encodeToJsonElement(treeResult).jsonObject

                    CommandResponse(
                        commandId = commandId,
                        success = true,
                        message = "UI Tree retrieved successfully",
                        data = dataObj
                    )
                }

                CommandActions.OPEN_APP -> {
                    val packageName = params.getString("packageName") ?: ""
                    val pm = context.packageManager
                    val launchIntent = pm.getLaunchIntentForPackage(packageName)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(launchIntent)
                        CommandResponse(
                            commandId = commandId,
                            success = true,
                            message = "App '$packageName' opened successfully"
                        )
                    } else {
                        CommandResponse(
                            commandId = commandId,
                            success = false,
                            message = "App with packageName '$packageName' not found on device"
                        )
                    }
                }

                CommandActions.CLOSE_APP -> {
                    val packageName = params.getString("packageName") ?: ""
                    val force = params.getBoolean("force", true)

                    val result = a11yService!!.closeApp(packageName, force)
                    CommandResponse(
                        commandId = commandId,
                        success = result.success,
                        message = result.message
                    )
                }

                CommandActions.SHOW_PROMPT -> {
                    val messageText = params.getString("message") ?: "Notice from Remote Agent"
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(context, messageText, Toast.LENGTH_LONG).show()
                    }
                    CommandResponse(
                        commandId = commandId,
                        success = true,
                        message = "Prompt Toast displayed: $messageText"
                    )
                }

                CommandActions.GET_INSTALLED_APPS -> {
                    val includeSystemApps = params.getBoolean("includeSystemApps", false)
                    val pm = context.packageManager
                    val packages = pm.getInstalledApplications(PackageManager.GET_META_DATA)

                    val filteredApps = packages.filter { app ->
                        val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        val isLaunchable = pm.getLaunchIntentForPackage(app.packageName) != null
                        if (includeSystemApps) {
                            isLaunchable
                        } else {
                            !isSystem && isLaunchable // 默认只返回可启动的第三方应用，精简 Token
                        }
                    }

                    val appList = filteredApps.map { app ->
                        val label = pm.getApplicationLabel(app).toString()
                        val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        val pkgName = app.packageName
                        mapOf(
                            "appName" to json.encodeToJsonElement(label),
                            "packageName" to json.encodeToJsonElement(pkgName),
                            "isSystemApp" to json.encodeToJsonElement(isSystem)
                        )
                    }
                    val dataObj = JsonObject(mapOf("apps" to json.encodeToJsonElement(appList)))
                    CommandResponse(
                        commandId = commandId,
                        success = true,
                        message = "Found ${filteredApps.size} apps (includeSystemApps=$includeSystemApps)",
                        data = dataObj
                    )
                }

                CommandActions.SHELL_COMMAND -> {
                    val commandStr = params.getString("command") ?: ""
                    val useRoot = params.getBoolean("useRoot", false)
                    val timeoutMs = params.getLong("timeoutMs", 10000L)
                    val isBackground = params.getBoolean("isBackground", false)

                    val shellRes = ShellRunner.execute(commandStr, useRoot, timeoutMs, isBackground)

                    val dataObj = buildJsonObject {
                        put("exitCode", shellRes.exitCode)
                        put("timedOut", shellRes.timedOut)
                        put("stdout", shellRes.stdout)
                        put("stderr", shellRes.stderr)
                        put("useRoot", useRoot)
                        put("isBackground", isBackground)
                    }

                    CommandResponse(
                        commandId = commandId,
                        success = shellRes.exitCode == 0,
                        message = if (shellRes.exitCode == 0) "Shell command executed successfully" else "Shell command finished with exit code ${shellRes.exitCode}",
                        data = dataObj
                    )
                }

                CommandActions.RUN_TASK -> {
                    val commandStr = params.getString("command") ?: ""
                    val taskNameInput = params.getString("taskName") ?: params.getString("name")
                    val useRoot = params.getBoolean("useRoot", false)

                    @Suppress("OPT_IN_USAGE")
                    val (ok, assignedName) = ShellTaskManager.runTask(
                        command = commandStr,
                        taskName = taskNameInput,
                        useRoot = useRoot,
                        scope = GlobalScope
                    )

                    val dataObj = buildJsonObject {
                        put("taskName", assignedName)
                        put("command", commandStr)
                        put("useRoot", useRoot)
                    }

                    val msg = if (ok) {
                        "该命令已经运行，使用 mcp get (taskName='$assignedName') 获取返回值"
                    } else {
                        "启动 Shell 任务失败: $assignedName"
                    }

                    CommandResponse(
                        commandId = commandId,
                        success = ok,
                        message = msg,
                        data = dataObj
                    )
                }

                CommandActions.GET_TASK -> {
                    val taskNameInput = params.getString("taskName") ?: params.getString("name") ?: ""
                    val (ok, msg, dataObj) = ShellTaskManager.getTask(taskNameInput)

                    CommandResponse(
                        commandId = commandId,
                        success = ok,
                        message = msg,
                        data = dataObj
                    )
                }

                CommandActions.GET_TASK_LIST -> {
                    val tasksArray = ShellTaskManager.getTaskList()
                    val dataObj = buildJsonObject {
                        put("tasks", tasksArray)
                    }

                    CommandResponse(
                        commandId = commandId,
                        success = true,
                        message = "Task list retrieved successfully",
                        data = dataObj
                    )
                }

                CommandActions.KILL_TASK -> {
                    val taskNameInput = params.getString("taskName") ?: params.getString("name") ?: ""
                    val (ok, msg) = ShellTaskManager.killTask(taskNameInput)

                    CommandResponse(
                        commandId = commandId,
                        success = ok,
                        message = msg
                    )
                }

                else -> {
                    CommandResponse(
                        commandId = commandId,
                        success = false,
                        message = "Unknown action '$action'"
                    )
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error executing action '$action'", e)
            CommandResponse(
                commandId = commandId,
                success = false,
                message = "Exception during execution: ${e.localizedMessage}"
            )
        }

        // 操作完全执行完毕后，弹出 1 秒提示胶囊
        if (response.success && showPrompt) {
            val promptText = when (action) {
                CommandActions.TAKE_SCREENSHOT -> "Agent 获取了屏幕截图"
                CommandActions.GET_UI_TREE -> "Agent 获取了屏幕控件"
                CommandActions.CLICK_NODE -> "Agent 执行了点击"
                CommandActions.SWIPE_DIRECTION, CommandActions.SWIPE_COORDINATES -> {
                    val longPress = params.getLong("longPressMs", 0L)
                        .let { if (it == 0L) params.getLong("longPressDurationMs", 0L) else it }
                        .let { if (it == 0L) params.getLong("pressDurationMs", 0L) else it }
                    if (longPress > 0) "Agent 长按 ${longPress}ms 后滑动" else "Agent 执行了滑动"
                }
                CommandActions.INPUT_TEXT -> "Agent 执行了文本输入"
                CommandActions.PRESS_KEY -> {
                    val key = params.getString("key") ?: "back"
                    val keyName = when (key.lowercase()) {
                        "enter" -> "回车键 (Enter)"
                        "back", "return" -> "返回键 (Back)"
                        "home", "desktop" -> "主页键 (Home)"
                        "recents", "apps" -> "多任务键 (Recents)"
                        "notifications" -> "下拉通知栏"
                        "quick_settings" -> "快捷设置"
                        "power" -> "电源菜单"
                        else -> "按键 '$key'"
                    }
                    "Agent 按下了 $keyName"
                }
                CommandActions.OPEN_APP -> "Agent 打开了应用"
                CommandActions.CLOSE_APP -> "Agent 关闭了应用"
                CommandActions.GET_INSTALLED_APPS -> "Agent 读取了应用列表"
                CommandActions.SHELL_COMMAND -> "Agent 执行了 Shell 指令"
                CommandActions.RUN_TASK, CommandActions.KILL_TASK -> "Agent 调度了 Shell 后台任务"
                else -> "Agent 执行了操作"
            }
            AgentPromptOverlayManager.showPrompt(context, promptText)
        }

        return response
    }
}
