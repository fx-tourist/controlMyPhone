package com.controlMyPhone.network

import com.controlMyPhone.model.CommandActions
import com.controlMyPhone.model.CommandResponse
import com.controlMyPhone.model.ServerMessage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** A validated device segment. The server resolves MCP tool names and tree-dependent steps. */
internal class CommandSequence private constructor(
    private val steps: List<Step>,
    private val intervalMs: Long,
    private val stopOnError: Boolean,
    private val timeoutMs: Long
) {
    private data class Step(val action: String, val params: JsonObject) {
        val isWait get() = action == WAIT
    }

    val needsKeyboardGuard = steps.any { !it.isWait && it.action != CommandActions.PRESS_KEY }

    companion object {
        const val MAX_TIMEOUT_MS = 25_000L
        private const val WAIT = "wait"
        private val privateFields = setOf("password", "devicePassword", "deviceId", "device_id", "client_name", "clientName")
        private val keys = setOf("enter", "back", "return", "home", "desktop", "recents", "apps", "notifications", "quick_settings", "power")

        fun parse(params: JsonObject): CommandSequence {
            val raw = params["steps"] as? JsonArray ?: error("steps 必须为数组")
            require(raw.size in 1..50) { "steps 需要 1–50 步" }
            val steps = raw.mapIndexed { index, item ->
                val step = item as? JsonObject ?: error("第 ${index + 1} 步格式错误")
                val action = step.string("action")
                val args = step["params"] ?: JsonObject(emptyMap())
                require(args is JsonObject && step.keys.all { it == "action" || it == "params" }) {
                    "第 ${index + 1} 步参数格式错误"
                }
                require(args.keys.none { it in privateFields }) {
                    "步骤不能覆盖身份或密码"
                }
                when (action) {
                    WAIT -> args.millis("durationMs", 0..15_000)
                    CommandActions.TAKE_SCREENSHOT -> require(index == raw.lastIndex) { "设备段仅末步允许截图" }
                    CommandActions.SWIPE_COORDINATES, CommandActions.SWIPE_DIRECTION -> {
                        for (key in listOf("durationMs", "longPressMs", "pauseMs")) {
                            if (key in args) args.millis(key, 0..25_000)
                        }
                        if (action == CommandActions.SWIPE_DIRECTION) {
                            require(args.string("direction") in listOf("up", "down", "left", "right")) { "滑动方向无效" }
                        } else {
                            val coords = listOf("startX", "startY", "endX", "endY")
                            if (coords.any { it in args }) {
                                require(coords.all {
                                    val n = args[it] as? JsonPrimitive
                                    n != null && !n.isString && n.floatOrNull?.let { v -> v.isFinite() && v >= 0 } == true
                                }) { "滑动坐标不完整或无效" }
                            } else {
                                for (prefix in listOf("start", "end")) {
                                    require(listOf("Text", "Id", "Bounds").any { suffix ->
                                        val field = args[prefix + suffix] as? JsonPrimitive
                                        field?.isString == true && field.content.isNotBlank()
                                    }) { "缺少滑动起点或终点" }
                                }
                            }
                        }
                    }
                    CommandActions.INPUT_TEXT -> args.string("text", allowEmpty = true)
                    CommandActions.PRESS_KEY -> require(args.string("key").lowercase() in keys) { "系统按键无效" }
                    CommandActions.OPEN_APP, CommandActions.CLOSE_APP -> args.string("packageName")
                    else -> error("第 ${index + 1} 步不支持该操作")
                }
                Step(action, args)
            }
            val stop = params["stopOnError"] ?: JsonPrimitive(true)
            require(stop is JsonPrimitive && !stop.isString && stop.booleanOrNull != null) { "stopOnError 必须为布尔值" }
            return CommandSequence(
                steps, params.millis("intervalMs", 0..5000, 100), stop.boolean,
                params.millis("timeoutMs", 1..MAX_TIMEOUT_MS.toInt(), MAX_TIMEOUT_MS)
            )
        }

        private fun JsonObject.string(key: String, allowEmpty: Boolean = false): String {
            val value = this[key] as? JsonPrimitive
            require(value?.isString == true && (allowEmpty || value.content.isNotBlank())) { "$key 必须为字符串" }
            return value.content
        }

        private fun JsonObject.millis(key: String, range: IntRange, default: Long? = null): Long {
            val value = this[key] ?: return default ?: error("缺少 $key")
            require(value is JsonPrimitive && !value.isString && value.intOrNull?.let { it in range } == true) { "$key 超出范围或不是整数" }
            return value.long
        }
    }

    suspend fun run(
        commandId: String,
        sleep: suspend (Long) -> Unit = { delay(it) },
        execute: suspend (ServerMessage) -> CommandResponse
    ): CommandResponse {
        val start = System.nanoTime()
        val results = mutableListOf<JsonObject>()
        var succeeded = 0
        val finished = withTimeoutOrNull(timeoutMs) {
            for ((index, step) in steps.withIndex()) {
                if (index > 0 && !steps[index - 1].isWait && !step.isWait && intervalMs > 0) sleep(intervalMs)
                currentCoroutineContext().ensureActive()
                val stepStart = System.nanoTime()
                val response = if (step.isWait) {
                    sleep(step.params.getValue("durationMs").jsonPrimitive.long)
                    CommandResponse(commandId = commandId, success = true)
                } else {
                    execute(ServerMessage(type = "command", commandId = commandId, action = step.action, params = step.params))
                }
                if (response.success) succeeded++
                results += buildJsonObject {
                    put("step", index + 1)
                    put("action", step.action)
                    put("success", response.success)
                    put("elapsedMs", (System.nanoTime() - stepStart) / 1_000_000)
                    response.message?.let { put("message", it) }
                    response.data?.let { put("data", it) }
                }
                if (!response.success && stopOnError) break
            }
            true
        } == true
        val ok = finished && succeeded == steps.size
        val data = buildJsonObject {
            put("ok", ok)
            put("completedSteps", succeeded)
            put("totalSteps", steps.size)
            put("elapsedMs", (System.nanoTime() - start) / 1_000_000)
            put("timedOut", !finished)
            put("steps", JsonArray(results))
        }
        // Keep partial results even on a failed step. 'success' here acknowledges the envelope.
        val message = if (finished) "序列成功 $succeeded/${steps.size} 步" else "序列超时，成功 $succeeded/${steps.size} 步"
        return CommandResponse(commandId = commandId, success = true, message = message, data = data)
    }
}
