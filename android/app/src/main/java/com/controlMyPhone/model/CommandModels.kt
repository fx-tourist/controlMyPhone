package com.controlMyPhone.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class AuthMessage(
    val type: String = "auth",
    val deviceId: String,
    val password: String,
    val deviceModel: String,
    val androidVersion: String,
    val clientName: String = "",
    val deviceToken: String = "",
    val appVersionCode: Int = 0,
    val appVersionName: String = ""
)

@Serializable
data class ServerMessage(
    val type: String, // "auth_response", "command", "ping"
    val success: Boolean? = null,
    val message: String? = null,
    val commandId: String? = null,
    val action: String? = null,
    val params: JsonObject? = null,
    val reasonCode: String? = null,
    val identityVerified: Boolean? = null,
    val deviceId: String? = null,
    val requestId: String? = null,
    val verificationCode: String? = null,
    val expiresAtMs: Long? = null,
    val agentName: String? = null,
    val status: String? = null,
    val approved: Boolean? = null
)

@Serializable
data class CommandResponse(
    val type: String = "response",
    val commandId: String,
    val success: Boolean,
    val message: String? = null,
    val data: JsonObject? = null
)

@Serializable
data class HeartbeatMessage(
    val type: String = "pong",
    val deviceId: String,
    val timestamp: Long = System.currentTimeMillis()
)

// 命令类型常量
object CommandActions {
    const val RUN_SEQUENCE = "run_sequence"
    const val CLICK_NODE = "click_node"
    const val SWIPE_DIRECTION = "swipe_direction"
    const val SWIPE_COORDINATES = "swipe_coordinates"
    const val TAKE_SCREENSHOT = "take_screenshot"
    const val INPUT_TEXT = "input_text"
    const val PRESS_KEY = "press_key"
    const val OPEN_APP = "open_app"
    const val CLOSE_APP = "close_app"
    const val SHOW_PROMPT = "show_prompt"
    const val GET_UI_TREE = "get_ui_tree"
    const val GET_INSTALLED_APPS = "get_installed_apps"
    const val SHELL_COMMAND = "shell_command"
    const val RUN_TASK = "run_task"
    const val GET_TASK = "get_task"
    const val GET_TASK_LIST = "get_task_list"
    const val KILL_TASK = "kill_task"
}

// 界面节点表达模型（极致 Token 瘦身：缺省即代表 false/null，仅序列化非空与真值断言）
@Serializable
data class UiNodeDto(
    val id: String? = null,
    val text: String? = null,
    val desc: String? = null,
    val className: String? = null,
    val bounds: String? = null, // "[left,top][right,bottom]"
    val boundsInParent: String? = null,
    val drawingOrder: Int? = null,
    val hint: String? = null,
    val error: String? = null,
    val tooltip: String? = null,
    val stateDesc: String? = null,
    val clickable: Boolean? = null,
    val longClickable: Boolean? = null,
    val scrollable: Boolean? = null,
    val editable: Boolean? = null,
    val focusable: Boolean? = null,
    val focused: Boolean? = null,
    val checkable: Boolean? = null,
    val selected: Boolean? = null,
    val checked: Boolean? = null,
    val visible: Boolean? = null,
    val password: Boolean? = null,
    val enabled: Boolean? = null, // 仅当为 false 置灰不可用时输出
    val children: List<UiNodeDto>? = null
)

@Serializable
data class UiTreeResult(
    val packageName: String,
    val root: UiNodeDto?
)

@Serializable
data class AppInfo(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean
)
