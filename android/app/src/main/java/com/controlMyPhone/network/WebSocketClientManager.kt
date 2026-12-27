package com.controlMyPhone.network

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.controlMyPhone.BuildConfig
import com.controlMyPhone.ControlMyPhoneApp
import com.controlMyPhone.accessibility.ControlAccessibilityService
import com.controlMyPhone.data.AppConfig
import com.controlMyPhone.data.AppLogger
import com.controlMyPhone.data.LogLevel
import com.controlMyPhone.model.CommandResponse
import com.controlMyPhone.model.CommandActions
import com.controlMyPhone.model.AuthorizationRequest
import com.controlMyPhone.model.DeviceIdentity
import com.controlMyPhone.model.ServerMessage
import com.controlMyPhone.util.getBoolean
import com.controlMyPhone.util.getString
import com.controlMyPhone.util.getLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    WAITING_AUTHORIZATION,
    CONNECTED,
    AUTH_FAILED,
    ERROR
}

class WebSocketClientManager(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "WebSocketClientManager"
        private const val MAX_RECONNECT_ATTEMPTS = 3 // 默认最大自动重连次数
        private const val CONNECT_ATTEMPT_TIMEOUT_MS = 5000L // 每轮连接5秒超时判断
        private const val HEARTBEAT_INTERVAL_MS = 5000L // 5秒应用级心跳间隔
        private const val COMMAND_WATCHDOG_TIMEOUT_MS = 20000L // 20秒单条指令看门狗硬超时

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    }

    private val executor = CommandExecutor(context)
    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private val heartbeatLock = Any()
    private val heartbeatPolicy = ControlHeartbeatPolicy()
    @Volatile private var heartbeatFailureMessage: String? = null
    private var inactivityJob: Job? = null
    private var reconnectJob: Job? = null
    private var connectTimeoutJob: Job? = null
    private var currentConfig: AppConfig? = null
    private var authorizationExpiryJob: Job? = null
    private val _authorizationRequest = MutableStateFlow<AuthorizationRequest?>(null)
    val authorizationRequest: StateFlow<AuthorizationRequest?> = _authorizationRequest.asStateFlow()
    private val connectionGeneration = AtomicLong()

    // 在途指令任务追踪字典（Socket 断开时自动取消，防止悬挂死锁）
    private val inFlightCommands = ConcurrentHashMap<String, Job>()

    // 最近一次有效指令交互时间戳 (用于真实空闲超时精确计算)
    @Volatile
    private var lastActivityTimestamp: Long = System.currentTimeMillis()

    private var reconnectCount = 0
    @Volatile
    private var isManualDisconnect = false
    @Volatile
    private var isAuthenticated = false

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _lastErrorMessage = MutableStateFlow<String?>(null)
    val lastErrorMessage: StateFlow<String?> = _lastErrorMessage.asStateFlow()

    private val okHttpClient = createControlWebSocketClient()

    fun connect(config: AppConfig) {
        currentConfig = config
        isAuthenticated = false
        isManualDisconnect = false
        reconnectCount = 0 // 手动建立连接，重置重连计数

        connectInternal(config)
    }

    private fun connectInternal(config: AppConfig) {
        if (_connectionState.value in setOf(ConnectionState.CONNECTED, ConnectionState.WAITING_AUTHORIZATION)) {
            disconnectInternal(resetManualFlag = false)
        }
        val generation = connectionGeneration.incrementAndGet()
        heartbeatFailureMessage = null

        val url = config.serverUrl.trim()
        if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
            val err = "URL必须以 ws:// 或 wss:// 开头"
            _lastErrorMessage.value = err
            _connectionState.value = ConnectionState.ERROR
            AppLogger.log(LogLevel.ERROR, "连接参数错误", err)
            return
        }

        _connectionState.value = ConnectionState.CONNECTING
        _lastErrorMessage.value = null

        val maxAttempts = config.maxReconnectAttempts
        val logTitle = if (reconnectCount > 0) "第 $reconnectCount/$maxAttempts 次重连" else "开始连接"
        AppLogger.log(LogLevel.INFO, logTitle, "目标地址: $url")

        // 开启 5 秒单轮连接超时倒计时
        connectTimeoutJob?.cancel()
        connectTimeoutJob = scope.launch(Dispatchers.IO) {
            delay(CONNECT_ATTEMPT_TIMEOUT_MS)
            if (_connectionState.value == ConnectionState.CONNECTING &&
                connectionGeneration.compareAndSet(generation, generation + 1)) {
                Log.w(TAG, "5s connection attempt timeout reached.")
                AppLogger.log(LogLevel.ERROR, "连接超时", "5 秒内未能完成服务器连接与鉴权，判定本轮连接失败")
                webSocket?.cancel()
                webSocket = null
                if (_connectionState.value != ConnectionState.AUTH_FAILED && !isManualDisconnect) {
                    handleReconnectOrFinish("连接超时 (5秒)")
                }
            }
        }

        val request = Request.Builder()
            .url(url)
            .build()

        webSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation != connectionGeneration.get()) {
                    webSocket.close(1000, "Connection replaced")
                    return
                }
                Log.i(TAG, "WebSocket connected. Sending authentication...")
                AppLogger.log(LogLevel.INFO, "Socket建立", "连接已建立，发送鉴权信息...")
                sendAuth(webSocket, config)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (generation != connectionGeneration.get()) return
                // 按 Socket 收包顺序处理握手与 ACK，避免服务端紧接着关闭连接时丢失拒绝原因。
                // 耗时命令仍由 handleIncomingMessage 内部的 IO 协程执行。
                handleIncomingMessage(text, generation)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "WebSocket closing: $code / $reason")
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!connectionGeneration.compareAndSet(generation, generation + 1)) return
                clearAuthorizationRequest()
                Log.i(TAG, "WebSocket closed: $code / $reason")
                connectTimeoutJob?.cancel()
                connectTimeoutJob = null
                stopHeartbeat()
                stopInactivityTimer()
                cancelInFlightCommands()
                ControlAccessibilityService.instance?.restoreSoftKeyboard()

                if (_connectionState.value != ConnectionState.AUTH_FAILED && !isManualDisconnect) {
                    handleReconnectOrFinish("连接已被服务端关闭")
                } else if (isManualDisconnect && _connectionState.value != ConnectionState.AUTH_FAILED) {
                    _connectionState.value = ConnectionState.DISCONNECTED
                    AppLogger.log(LogLevel.INFO, "连接断开", "用户已手动停止连接")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!connectionGeneration.compareAndSet(generation, generation + 1)) return
                clearAuthorizationRequest()
                val failureMessage = heartbeatFailureMessage ?: t.localizedMessage ?: "网络连接异常"
                Log.e(TAG, "WebSocket failure: $failureMessage; queuedBytes=${webSocket.queueSize()}", t)
                connectTimeoutJob?.cancel()
                connectTimeoutJob = null
                stopHeartbeat()
                stopInactivityTimer()
                cancelInFlightCommands()
                ControlAccessibilityService.instance?.restoreSoftKeyboard()

                if (_connectionState.value != ConnectionState.AUTH_FAILED && !isManualDisconnect) {
                    handleReconnectOrFinish(failureMessage)
                }
            }
        })
    }

    private fun handleReconnectOrFinish(errorReason: String) {
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null

        val config = currentConfig
        val maxAttempts = config?.maxReconnectAttempts ?: MAX_RECONNECT_ATTEMPTS

        if (maxAttempts > 0 && reconnectCount < maxAttempts) {
            reconnectCount++
            _connectionState.value = ConnectionState.CONNECTING
            val statusMsg = "网络连接中断 ($errorReason)，正在尝试第 $reconnectCount/$maxAttempts 次重连..."
            _lastErrorMessage.value = statusMsg
            AppLogger.log(LogLevel.INFO, "自动重连", statusMsg)

            reconnectJob?.cancel()
            reconnectJob = scope.launch(Dispatchers.IO) {
                // 指数退避重连：1次=2秒，2次=4秒，3次=8秒
                val backoffMs = (1L shl reconnectCount) * 1000L
                delay(backoffMs)
                currentConfig?.let { cfg ->
                    if (!isManualDisconnect) {
                        connectInternal(cfg)
                    }
                }
            }
        } else {
            _connectionState.value = ConnectionState.ERROR
            val finalMsg = if (maxAttempts == 0) {
                "自动重连已在设置中关闭，请手动点击【连接服务器】"
            } else {
                "已连续重连 $maxAttempts 次失败，已停止重试。请手动点击【连接服务器】"
            }
            _lastErrorMessage.value = finalMsg
            AppLogger.log(LogLevel.ERROR, "重连失败", finalMsg)
            reconnectCount = 0
        }
    }

    private fun sendAuth(ws: WebSocket, config: AppConfig) {
        // 显式写入 type 字段，避免默认值省略策略移除认证报文类型
        val authObj = buildJsonObject {
            put("type", "auth")
            put("deviceId", config.deviceId)
            put("clientName", config.clientName)
            put("appVersionCode", BuildConfig.VERSION_CODE)
            put("appVersionName", BuildConfig.VERSION_NAME)
            put("deviceToken", config.deviceToken)
            put("password", config.devicePassword)
            put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("androidVersion", Build.VERSION.RELEASE)
        }
        val jsonText = authObj.toString()
        ws.send(jsonText)
    }

    private fun sendAck(commandId: String) {
        if (commandId.isBlank()) return
        val ackObj = buildJsonObject {
            put("type", "ack")
            put("commandId", commandId)
        }
        sendText(ackObj.toString())
    }

    private fun handleIncomingMessage(text: String, generation: Long) {
        runCatching {
            val message = json.decodeFromString<ServerMessage>(text)
            when (message.type) {
                "pong" -> synchronized(heartbeatLock) {
                    heartbeatPolicy.pongReceived(SystemClock.elapsedRealtime())
                }
                "auth_response" -> {
                    connectTimeoutJob?.cancel()
                    connectTimeoutJob = null

                    val config = currentConfig
                    if (message.reasonCode == "DEVICE_ID_MIGRATION_REQUIRED" && config != null) {
                        val canonical = DeviceIdentity.deviceIdFor(config.deviceToken)
                        if (message.deviceId == canonical && config.deviceId != canonical) {
                            disconnectInternal(resetManualFlag = false)
                            val migrationGeneration = connectionGeneration.get()
                            scope.launch {
                                (context.applicationContext as ControlMyPhoneApp).appPreferences
                                    .saveServerDeviceId(config.serverUrl, canonical, config.deviceToken)
                                if (!isManualDisconnect && connectionGeneration.get() == migrationGeneration) {
                                    connect(config.copy(deviceId = canonical))
                                }
                            }
                            return@runCatching
                        }
                    }

                    if (message.success == true && message.identityVerified == true) {
                        Log.i(TAG, "Device authentication successful!")
                        isAuthenticated = true
                        clearAuthorizationRequest()
                        reconnectCount = 0 // 鉴权成功，重置重连计数
                        _connectionState.value = ConnectionState.CONNECTED
                        AppLogger.log(LogLevel.SUCCESS, "设备鉴权通过", "设备密码有效，等待 Agent 指令下发")
                        startHeartbeat()
                        updateActivityTimestamp()
                        startInactivityMonitor()
                    } else {
                        Log.e(TAG, "Device authentication failed: ${message.message}")
                        isAuthenticated = false
                        val failMsg = if (message.success == true) {
                            "服务器未启用安全设备配对，请联系服务管理员升级"
                        } else message.message ?: "设备身份校验失败，请重新连接后确认授权"
                        _lastErrorMessage.value = failMsg
                        _connectionState.value = ConnectionState.AUTH_FAILED
                        AppLogger.log(LogLevel.ERROR, "鉴权失败", failMsg)
                        disconnectInternal()
                    }
                }

                "authorization_pending" -> {
                    connectTimeoutJob?.cancel()
                    connectTimeoutJob = null
                    isAuthenticated = false
                    reconnectCount = 0
                    _lastErrorMessage.value = null
                    _connectionState.value = ConnectionState.WAITING_AUTHORIZATION
                    startHeartbeat()
                }

                "authorization_request" -> {
                    if (isAuthenticated || _connectionState.value != ConnectionState.WAITING_AUTHORIZATION) return@runCatching
                    val requestId = message.requestId ?: return@runCatching
                    val code = message.verificationCode ?: return@runCatching
                    val expires = message.expiresAtMs ?: return@runCatching
                    if (requestId.isBlank() || requestId.length > 128 || !code.matches(Regex("[0-9]{8}")) ||
                        expires <= System.currentTimeMillis()) return@runCatching
                    if (_authorizationRequest.value?.requestId == requestId) return@runCatching
                    clearAuthorizationRequest()
                    _authorizationRequest.value = AuthorizationRequest(requestId, code, expires, message.agentName?.take(40) ?: "Agent")
                    authorizationExpiryJob = scope.launch {
                        delay((expires - System.currentTimeMillis()).coerceAtLeast(0))
                        if (_authorizationRequest.value?.requestId == requestId) {
                            _authorizationRequest.value = null
                            _lastErrorMessage.value = "授权请求已过期，请让 Agent 重试"
                        }
                    }
                }

                "authorization_result", "authorization_expired" -> {
                    clearAuthorizationRequest()
                    if (message.type == "authorization_expired" ||
                        (message.status != "approved" && message.approved != true && message.success != true)) {
                        _lastErrorMessage.value = message.message ?: "本次授权已拒绝或过期，请让 Agent 重试"
                        _connectionState.value = ConnectionState.AUTH_FAILED
                        disconnectInternal()
                    }
                }

                "command" -> {
                    val actionName = message.action ?: "unknown"
                    val cmdId = message.commandId ?: ""

                    // 向服务端发送 ACK，标记指令已接收并解析
                    if (cmdId.isNotBlank()) {
                        sendAck(cmdId)
                    }

                    // 1. 检查连接状态：若未完成握手认证则直接拒绝
                    if (!isAuthenticated) {
                        Log.w(TAG, "Rejecting command '$actionName' because device is not authenticated.")
                        AppLogger.log(LogLevel.ERROR, "指令被拒 (未鉴权)", "未通过密码鉴权，已拒绝执行指令: $actionName")
                        val rejectResp = CommandResponse(
                            commandId = cmdId,
                            success = false,
                            message = "Device authentication failed or not performed. Command rejected."
                        )
                        sendResponse(rejectResp)
                        return
                    }

                    // 2. 零信任死校验：检查指令报文中是否携带必填的 password 参数
                    val cmdPassword = message.params.getString("password")
                        ?: message.params.getString("devicePassword")

                    if (cmdPassword.isNullOrBlank()) {
                        Log.w(TAG, "Rejecting command '$actionName' because 'password' parameter is missing.")
                        AppLogger.log(LogLevel.ERROR, "指令被拒 (缺失密码)", "指令 $actionName 未包含必填的 'password' 参数，已强制拦截")
                        val rejectResp = CommandResponse(
                            commandId = cmdId,
                            success = false,
                            message = "Command rejected: Missing required 'password' parameter."
                        )
                        sendResponse(rejectResp)
                        return
                    }

                    // 3. 校验指令自带密码与手机本地设置的设备密码是否完全一致
                    if (cmdPassword != currentConfig?.devicePassword) {
                        Log.w(TAG, "Rejecting command '$actionName' due to password mismatch")
                        AppLogger.log(LogLevel.ERROR, "指令被拒 (密码错误)", "指令 $actionName 携带的密码不符，已强制拦截")
                        val rejectResp = CommandResponse(
                            commandId = cmdId,
                            success = false,
                            message = "Command rejected: Invalid device password."
                        )
                        sendResponse(rejectResp)
                        return
                    }

                    // 有合法指令交互，更新最新活跃时间戳
                    updateActivityTimestamp()

                    AppLogger.log(LogLevel.COMMAND, "收到指令: $actionName", "ID: $cmdId")

                    val watchdogMs = when (actionName) {
                        CommandActions.SHELL_COMMAND ->
                            ShellRunner.effectiveTimeoutMs(message.params.getLong("timeoutMs", 10_000L)) + 5_000L
                        CommandActions.RUN_SEQUENCE -> CommandSequence.MAX_TIMEOUT_MS + 5_000L
                        else -> COMMAND_WATCHDOG_TIMEOUT_MS
                    }
                    val cmdJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                        if (generation != connectionGeneration.get()) return@launch
                        val response: CommandResponse = withTimeoutOrNull(watchdogMs) {
                            executor.executeCommand(message)
                        } ?: CommandResponse(
                            commandId = cmdId,
                            success = false,
                            message = "Command execution timed out on device (watchdog ${watchdogMs}ms limit reached)"
                        )

                        if (generation != connectionGeneration.get()) return@launch
                        sendResponse(response)

                        if (response.success && (actionName != CommandActions.RUN_SEQUENCE ||
                            response.data.getBoolean("ok", false))) {
                            AppLogger.log(LogLevel.SUCCESS, "指令执行成功: $actionName", response.message)
                        } else {
                            AppLogger.log(LogLevel.ERROR, "指令执行失败: $actionName", response.message)
                        }
                    }
                    if (inFlightCommands.putIfAbsent(cmdId, cmdJob) == null) {
                        cmdJob.invokeOnCompletion { inFlightCommands.remove(cmdId, cmdJob) }
                        cmdJob.start()
                    } else {
                        cmdJob.cancel()
                    }
                }

                "ping" -> {
                    val config = currentConfig
                    if (config != null) {
                        val pongObj = buildJsonObject {
                            put("type", "pong")
                            put("deviceId", config.deviceId)
                            put("timestamp", System.currentTimeMillis())
                        }
                        sendText(pongObj.toString())
                    }
                }
            }
        }.onFailure { e ->
            Log.e(TAG, "Failed to parse incoming WS message: ${e.localizedMessage}", e)
            AppLogger.log(LogLevel.ERROR, "报文解析异常", e.localizedMessage ?: "数据格式无效")
        }
    }

    private fun updateActivityTimestamp() {
        lastActivityTimestamp = System.currentTimeMillis()
    }

    private fun cancelInFlightCommands() {
        if (inFlightCommands.isNotEmpty()) {
            Log.i(TAG, "Cancelling ${inFlightCommands.size} in-flight commands due to disconnect/reset.")
            inFlightCommands.values.forEach { it.cancel() }
            inFlightCommands.clear()
        }
    }

    private fun sendResponse(response: CommandResponse) {
        // 显式写入 type 字段，避免默认值省略策略移除响应报文类型
        val responseObj = buildJsonObject {
            put("type", "response")
            put("commandId", response.commandId)
            put("success", response.success)
            if (!response.message.isNullOrBlank()) put("message", response.message)
            response.data?.let { put("data", it) }
        }
        val text = responseObj.toString()
        val socket = webSocket ?: return
        val started = SystemClock.elapsedRealtime()
        val bulk = response.data?.containsKey("image") == true || text.length >= 65536
        val accepted = synchronized(heartbeatLock) {
            socket.send(text).also { sent ->
                if (sent && bulk) {
                    heartbeatPolicy.largeMessageQueued(started)
                    queueHeartbeatProbe(socket, started)
                }
            }
        }
        if (text.length >= 65536) {
            Log.i(TAG, "Response queued: command=${response.commandId}, chars=${text.length}, accepted=$accepted, queuedBytes=${socket.queueSize()}")
            if (BuildConfig.DEBUG && accepted) scope.launch(Dispatchers.IO) {
                while (this@WebSocketClientManager.webSocket === socket && socket.queueSize() > 0 &&
                    SystemClock.elapsedRealtime() - started < 60000) delay(250)
                Log.i(TAG, "Response queue checked: command=${response.commandId}, elapsedMs=${SystemClock.elapsedRealtime() - started}, queuedBytes=${socket.queueSize()}")
            }
        }
    }

    private fun sendText(text: String) {
        webSocket?.send(text)
    }

    private fun startHeartbeat() {
        // Pending authorization -> authenticated is the same socket. Preserve ping/pong FIFO.
        if (heartbeatJob?.isActive == true) return
        stopHeartbeat()
        val socket = webSocket ?: return
        val generation = connectionGeneration.get()
        synchronized(heartbeatLock) { heartbeatPolicy.reset(SystemClock.elapsedRealtime()) }
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (true) {
                delay(HEARTBEAT_INTERVAL_MS) // 5 秒发送应用级 ping 报文
                if (generation != connectionGeneration.get() || socket !== webSocket) return@launch
                if (currentConfig == null) break
                if (_connectionState.value in setOf(ConnectionState.CONNECTED, ConnectionState.WAITING_AUTHORIZATION)) {
                    val failure = synchronized(heartbeatLock) {
                        val now = SystemClock.elapsedRealtime()
                        heartbeatPolicy.failure(now).also { reason ->
                            if (reason == null) queueHeartbeatProbe(socket, now)
                        }
                    }
                    if (failure != null) {
                        heartbeatFailureMessage = when (failure) {
                            ControlHeartbeatPolicy.Failure.PONG_TIMEOUT -> "心跳响应超时（${heartbeatPolicy.replyTimeoutMs / 1000}秒）"
                            ControlHeartbeatPolicy.Failure.TRANSFER_TIMEOUT -> "图片或大数据回传超时（${heartbeatPolicy.transferTimeoutMs / 1000}秒），请降低截图质量或检查网络"
                        }
                        socket.cancel()
                        return@launch
                    }
                }
            }
        }
    }

    /** Caller holds heartbeatLock so the probe is ordered after the image it acknowledges. */
    private fun queueHeartbeatProbe(socket: WebSocket, now: Long) {
        val config = currentConfig ?: return
        val ping = buildJsonObject { put("type", "ping"); put("deviceId", config.deviceId) }
        if (socket.send(ping.toString())) heartbeatPolicy.pingQueued(now)
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        synchronized(heartbeatLock) { heartbeatPolicy.reset(SystemClock.elapsedRealtime()) }
    }

    private fun startInactivityMonitor() {
        stopInactivityTimer()
        inactivityJob = scope.launch(Dispatchers.IO) {
            while (true) {
                delay(10000L) // 周期检查距上次有效交互的空闲时长
                val config = currentConfig ?: break
                val timeoutMins = config.inactivityTimeoutMinutes
                if (timeoutMins <= 0) continue

                if (_connectionState.value == ConnectionState.CONNECTED) {
                    val idleMs = System.currentTimeMillis() - lastActivityTimestamp
                    val timeoutMs = timeoutMins * 60 * 1000L
                    if (idleMs >= timeoutMs) {
                        Log.i(TAG, "Inactivity timeout reached: idle for ${idleMs / 1000}s >= ${timeoutMins}m. Disconnecting...")
                        AppLogger.log(LogLevel.INFO, "${timeoutMins}分钟超时断连", "连续 $timeoutMins 分钟无 Agent 指令交互，已自动断开长连接")
                        disconnectInternal()
                        break
                    }
                }
            }
        }
    }

    private fun stopInactivityTimer() {
        inactivityJob?.cancel()
        inactivityJob = null
    }

    fun disconnect() {
        isManualDisconnect = true
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        reconnectJob?.cancel()
        reconnectCount = 0
        cancelInFlightCommands()
        disconnectInternal(resetManualFlag = false)
    }

    fun respondToAuthorization(requestId: String, approved: Boolean) {
        val request = _authorizationRequest.value ?: return
        if (request.requestId != requestId || request.isExpired() || isAuthenticated ||
            _connectionState.value != ConnectionState.WAITING_AUTHORIZATION) return
        sendText(buildJsonObject {
            put("type", "authorization_response")
            put("requestId", request.requestId)
            put("verificationCode", request.verificationCode)
            put("approved", approved)
        }.toString())
        clearAuthorizationRequest()
    }

    private fun clearAuthorizationRequest() {
        authorizationExpiryJob?.cancel()
        authorizationExpiryJob = null
        _authorizationRequest.value = null
    }

    private fun disconnectInternal(resetManualFlag: Boolean = true) {
        clearAuthorizationRequest()
        connectionGeneration.incrementAndGet()
        if (resetManualFlag) {
            isManualDisconnect = true
        }
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        isAuthenticated = false
        stopHeartbeat()
        stopInactivityTimer()
        cancelInFlightCommands()
        webSocket?.close(1000, "User disconnected")
        ControlAccessibilityService.instance?.restoreSoftKeyboard()
        webSocket = null
        if (_connectionState.value != ConnectionState.AUTH_FAILED) {
            _connectionState.value = ConnectionState.DISCONNECTED
        }
    }
}
