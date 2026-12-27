package com.controlMyPhone.ui

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.controlMyPhone.ControlMyPhoneApp
import com.controlMyPhone.BuildConfig
import com.controlMyPhone.accessibility.ControlAccessibilityService
import com.controlMyPhone.accessibility.ShellResult
import com.controlMyPhone.data.AppLogger
import com.controlMyPhone.data.AppPreferences
import com.controlMyPhone.data.LogItem
import com.controlMyPhone.data.LogLevel
import com.controlMyPhone.model.UiNodeDto
import com.controlMyPhone.model.ClientNamePolicy
import com.controlMyPhone.model.AuthorizationRequest
import com.controlMyPhone.network.ConnectionState
import com.controlMyPhone.network.AppReleaseInfo
import com.controlMyPhone.network.AppUpdateChecker
import com.controlMyPhone.service.ControlForegroundService
import com.controlMyPhone.ui.overlay.LayoutBoundsHighlightManager
import com.controlMyPhone.ui.overlay.AgentPromptOverlayManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataOutputStream
import java.util.concurrent.TimeUnit

data class MainUiState(
    val serverUrl: String = "",
    val devicePassword: String = "",
    val clientName: String = "",
    val authorizationRequest: AuthorizationRequest? = null,
    val clientNameError: String? = null,
    val isClientNameSaved: Boolean = false,
    val keepConnectedOnScreenOff: Boolean = false,
    val showBoundsHighlight: Boolean = true,
    val showAgentPrompts: Boolean = true,
    val autoDoNotDisturb: Boolean = false,
    val keepScreenAwake: Boolean = true,
    val isDoNotDisturbAccessGranted: Boolean = false,
    val inactivityTimeoutMinutes: Int = 5,
    val maxReconnectAttempts: Int = 3,
    val isAccessibilityGranted: Boolean = false,
    val isNotificationGranted: Boolean = false,
    val isBackgroundStartGranted: Boolean = false,
    val isOverlayGranted: Boolean = false,
    val isBatteryOptIgnored: Boolean = false,
    val isRootGranted: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val errorMessage: String? = null,
    val isConfigSaved: Boolean = false,
    val isCheckingForUpdate: Boolean = false,
    val availableUpdate: AppReleaseInfo? = null,
    val showUpdateDialog: Boolean = false,
    val updateStatus: String = "启动时自动检查更新",
    val updateDownloadError: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appPreferences: AppPreferences = (application as ControlMyPhoneApp).appPreferences
    private val updateChecker = AppUpdateChecker()

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val logs: StateFlow<List<LogItem>> = AppLogger.logs

    var debugCountdown by mutableStateOf(0)
        private set

    // Shell 命令调试字段
    var shellDebugCommand by mutableStateOf("getprop ro.build.version.release")
    var shellDebugUseRoot by mutableStateOf(false)
    var shellDebugRunning by mutableStateOf(false)
    var shellDebugResult by mutableStateOf<ShellResult?>(null)

    init {
        loadInitialData()
        checkForUpdates()

    }

    fun loadInitialData() {
        viewModelScope.launch {
            val config = appPreferences.ensureInitialized()
            checkPermissions()

            LayoutBoundsHighlightManager.isEnabled = config.showBoundsHighlight

            _uiState.value = _uiState.value.copy(
                serverUrl = config.serverUrl,
                devicePassword = config.devicePassword,
                clientName = config.clientName,
                keepConnectedOnScreenOff = config.keepConnectedOnScreenOff,
                showBoundsHighlight = config.showBoundsHighlight,
                showAgentPrompts = config.showAgentPrompts,
                autoDoNotDisturb = config.autoDoNotDisturb,
                keepScreenAwake = config.keepScreenAwake,
                inactivityTimeoutMinutes = config.inactivityTimeoutMinutes,
                maxReconnectAttempts = config.maxReconnectAttempts
            )
        }
    }

    fun runShellDebug() {
        if (shellDebugRunning || shellDebugCommand.isBlank()) return
        viewModelScope.launch {
            shellDebugRunning = true
            shellDebugResult = null
            AppLogger.log(LogLevel.INFO, "Shell 调试执行", "执行指令: ${shellDebugCommand} (useRoot=$shellDebugUseRoot)")

            val res = try {
                com.controlMyPhone.network.ShellRunner.execute(shellDebugCommand, shellDebugUseRoot, timeoutMs = 15000L)
            } finally {
                shellDebugRunning = false
            }
            shellDebugResult = res

            if (res.exitCode == 0) {
                AppLogger.log(LogLevel.SUCCESS, "Shell 执行成功", "exitCode=0, stdout length=${res.stdout.length}")
            } else {
                AppLogger.log(LogLevel.ERROR, "Shell 执行失败", "exitCode=${res.exitCode}, stderr=${res.stderr}")
            }
        }
    }

    fun startUiTreeDebug() {
        if (debugCountdown > 0) return
        viewModelScope.launch {
            for (i in 5 downTo 1) {
                debugCountdown = i
                AppLogger.log(LogLevel.INFO, "控件抓取调试", "将在 $i 秒后手动抓取当前前台屏幕控件树... 请及时切到目标应用")
                delay(1000L)
            }
            debugCountdown = 0

            val a11y = ControlAccessibilityService.instance
            if (a11y != null) {
                AppLogger.log(LogLevel.INFO, "控件抓取调试", "倒计时结束，开始手动提取前台屏幕控件树...")
                val treeResult = a11y.getUiTreeResult(cleanNoise = true)
                val nodeCount = countNodesInTree(treeResult.root)
                AppLogger.log(
                    LogLevel.SUCCESS,
                    "调试抓取完成",
                    "前台包名: ${treeResult.packageName}, 共提取到 $nodeCount 个有用节点，绿框高亮已在屏幕显示！"
                )
            } else {
                AppLogger.log(LogLevel.ERROR, "调试失败", "未开启无障碍服务，无法提取控件树！")
            }
        }
    }

    private fun countNodesInTree(root: UiNodeDto?): Int {
        if (root == null) return 0
        var count = 1
        val children = root.children ?: emptyList()
        for (child in children) {
            count += countNodesInTree(child)
        }
        return count
    }

    fun clearLogs() {
        AppLogger.clear()
    }

    fun toggleKeepConnectedOnScreenOff(enabled: Boolean) {
        viewModelScope.launch {
            appPreferences.saveKeepConnectedOnScreenOff(enabled)
            _uiState.value = _uiState.value.copy(keepConnectedOnScreenOff = enabled)
            val modeMsg = if (enabled) "已开启【熄屏保持连接】模式（设备长时间后台待命）" else "已开启【熄屏快速断开】模式（安全省电优先）"
            AppLogger.log(LogLevel.INFO, "策略更新", modeMsg)
        }
    }

    fun toggleShowBoundsHighlight(enabled: Boolean) {
        viewModelScope.launch {
            appPreferences.saveShowBoundsHighlight(enabled)
            LayoutBoundsHighlightManager.isEnabled = enabled
            _uiState.value = _uiState.value.copy(showBoundsHighlight = enabled)
            val modeMsg = if (enabled) "已开启【获取组件显示绿框】" else "已关闭【获取组件显示绿框】"
            AppLogger.log(LogLevel.INFO, "设置更新", modeMsg)
        }
    }

    fun toggleShowAgentPrompts(enabled: Boolean) {
        viewModelScope.launch {
            appPreferences.saveShowAgentPrompts(enabled)
            AgentPromptOverlayManager.setEnabled(getApplication(), enabled)
            _uiState.value = _uiState.value.copy(showAgentPrompts = enabled)
        }
    }

    fun toggleAutoDoNotDisturb(enabled: Boolean) {
        viewModelScope.launch {
            appPreferences.saveAutoDoNotDisturb(enabled)
            _uiState.value = _uiState.value.copy(autoDoNotDisturb = enabled)
            if (enabled && !_uiState.value.isDoNotDisturbAccessGranted) openDoNotDisturbSettings()
        }
    }

    fun toggleKeepScreenAwake(enabled: Boolean) {
        viewModelScope.launch {
            appPreferences.saveKeepScreenAwake(enabled)
            _uiState.value = _uiState.value.copy(keepScreenAwake = enabled)
        }
    }

    fun openDoNotDisturbSettings() {
        val context = getApplication<Application>()
        try {
            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (error: Exception) {
            AppLogger.log(LogLevel.ERROR, "免打扰授权", "无法打开系统免打扰授权页面：${error.message}")
        }
    }

    fun checkForUpdates() {
        if (_uiState.value.isCheckingForUpdate) return
        _uiState.value = _uiState.value.copy(
            isCheckingForUpdate = true,
            updateStatus = "正在检查更新…",
            updateDownloadError = null
        )
        viewModelScope.launch {
            try {
                val release = updateChecker.latestRelease()
                val newer = release?.isNewerThan(BuildConfig.VERSION_CODE) == true
                _uiState.value = _uiState.value.copy(
                    availableUpdate = release?.takeIf { newer },
                    showUpdateDialog = newer,
                    updateStatus = when {
                        release == null -> "官网暂未发布可下载版本"
                        newer -> "发现新版本 v${release.versionName}"
                        else -> "当前已是最新版本 v${BuildConfig.VERSION_NAME}"
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(updateStatus = "检查失败，请稍后重试或访问官网")
                AppLogger.log(LogLevel.INFO, "更新检查未完成", e.localizedMessage)
            } finally {
                _uiState.value = _uiState.value.copy(isCheckingForUpdate = false)
            }
        }
    }

    fun dismissUpdateDialog() {
        _uiState.value = _uiState.value.copy(showUpdateDialog = false, updateDownloadError = null)
    }

    fun openUpdateDownload() {
        val release = _uiState.value.availableUpdate ?: return
        openUpdateLink(release.downloadUrl)
    }

    fun openUpdateWebsite() {
        openUpdateLink(com.controlMyPhone.network.AppUpdateManifest.WEBSITE_URL)
    }

    private fun openUpdateLink(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            getApplication<Application>().startActivity(intent)
            dismissUpdateDialog()
        } catch (e: Exception) {
            _uiState.value = _uiState.value.copy(
                updateDownloadError = "无法打开浏览器，请安装浏览器后重试",
                updateStatus = "无法打开浏览器，请安装浏览器后重试"
            )
        }
    }

    fun updateInactivityTimeoutMinutes(mins: Int) {
        val validMins = mins.coerceAtLeast(0)
        viewModelScope.launch {
            appPreferences.saveInactivityTimeoutMinutes(validMins)
            _uiState.value = _uiState.value.copy(inactivityTimeoutMinutes = validMins)
            val msg = if (validMins == 0) "已设置【Agent 空闲不断开】" else "已设置【Agent 空闲 $validMins 分钟后自动断开】"
            AppLogger.log(LogLevel.INFO, "设置更新", msg)
        }
    }

    fun updateMaxReconnectAttempts(attempts: Int) {
        val validAttempts = attempts.coerceAtLeast(0)
        viewModelScope.launch {
            appPreferences.saveMaxReconnectAttempts(validAttempts)
            _uiState.value = _uiState.value.copy(maxReconnectAttempts = validAttempts)
            val msg = if (validAttempts == 0) "已设置【断线不自动重连】" else "已设置【服务器断线最多重连 $validAttempts 次】"
            AppLogger.log(LogLevel.INFO, "设置更新", msg)
        }
    }

    fun checkPermissions() {
        val context = getApplication<Application>()

        val isA11y = ControlAccessibilityService.isServiceConnected()

        val isNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val isOverlay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val isBatteryIgnored = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            powerManager.isIgnoringBatteryOptimizations(context.packageName)
        } else {
            true
        }

        _uiState.value = _uiState.value.copy(
            isAccessibilityGranted = isA11y,
            isDoNotDisturbAccessGranted = context.getSystemService(NotificationManager::class.java)
                .isNotificationPolicyAccessGranted,
            isNotificationGranted = isNotif,
            isBackgroundStartGranted = isOverlay,
            isOverlayGranted = isOverlay,
            isBatteryOptIgnored = isBatteryIgnored
        )

        checkRootPermission()
    }

    private fun autoFixSuEnvironment() {
        try {
            val process = Runtime.getRuntime().exec("sh")
            process.outputStream.bufferedWriter().use { writer ->
                writer.write("[ ! -e /system/bin/app_process32 ] && [ -e /system/bin/app_process64 ] && ln -s /system/bin/app_process64 /system/bin/app_process32 2>/dev/null\n")
                writer.write("[ -d /dev/socket/com.koushikdutta.superuser ] && chmod 777 /dev/socket/com.koushikdutta.superuser 2>/dev/null\n")
                writer.write("exit\n")
                writer.flush()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.waitFor(1L, TimeUnit.SECONDS)
            } else {
                process.waitFor()
            }
        } catch (e: Exception) {
            // 静态只读系统忽略异常
        }
    }

    fun checkRootPermission() {
        viewModelScope.launch(Dispatchers.IO) {
            autoFixSuEnvironment()

            var process: Process? = null
            var granted = false
            try {
                process = Runtime.getRuntime().exec("su")
                val os = DataOutputStream(process.outputStream)
                os.writeBytes("id\nexit\n")
                os.flush()

                val completed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    process.waitFor(3L, TimeUnit.SECONDS)
                } else {
                    process.waitFor()
                    true
                }

                if (completed) {
                    val stdout = process.inputStream.bufferedReader().readText()
                    granted = process.exitValue() == 0 && stdout.contains("uid=0")
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) process.destroyForcibly() else process.destroy()
                    granted = false
                }
            } catch (e: Exception) {
                granted = false
            } finally {
                try { process?.destroy() } catch (e: Exception) { }
            }

            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(isRootGranted = granted)
            }
        }
    }

    fun requestRootPermission() {
        viewModelScope.launch(Dispatchers.IO) {
            AppLogger.log(LogLevel.INFO, "申请 Root 授权", "正在尝试通过 su 申请超级用户权限，请在系统弹窗中允许...")
            autoFixSuEnvironment()

            var process: Process? = null
            var success = false
            try {
                process = Runtime.getRuntime().exec("su")
                val os = DataOutputStream(process.outputStream)
                os.writeBytes("id\nexit\n")
                os.flush()

                success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    process.waitFor(5L, TimeUnit.SECONDS)
                } else {
                    process.waitFor()
                    true
                }

                if (!success) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) process.destroyForcibly() else process.destroy()
                    AppLogger.log(LogLevel.ERROR, "Root 授权超时", "Root 权限请求超时（未在弹窗允许或 Root 守护进程未响应）")
                }
            } catch (e: Exception) {
                AppLogger.log(LogLevel.ERROR, "Root 申请失败", "设备未 Root 或被授权管理器拒绝: ${e.message}")
            } finally {
                try { process?.destroy() } catch (e: Exception) { }
            }

            checkRootPermission()
        }
    }

    fun updateServerUrl(url: String) {
        _uiState.value = _uiState.value.copy(serverUrl = url)
    }

    fun syncAuthorizationRequest(request: AuthorizationRequest?) {
        _uiState.value = _uiState.value.copy(authorizationRequest = request)
    }

    fun respondToAuthorization(approved: Boolean) {
        val request = _uiState.value.authorizationRequest ?: return
        ControlForegroundService.respondToAuthorization(getApplication(), request.requestId, approved)
    }

    fun updateClientName(name: String) {
        _uiState.value = _uiState.value.copy(
            clientName = name,
            clientNameError = ClientNamePolicy.validationError(name),
            isClientNameSaved = false
        )
    }

    fun saveClientName() {
        val name = ClientNamePolicy.normalize(_uiState.value.clientName)
        val error = ClientNamePolicy.validationError(name)
        if (error != null) {
            _uiState.value = _uiState.value.copy(clientNameError = error)
            return
        }
        viewModelScope.launch {
            appPreferences.saveClientName(name)
            _uiState.value = _uiState.value.copy(clientName = name, clientNameError = null, isClientNameSaved = true)
        }
    }

    fun updateDevicePassword(pwd: String) {
        _uiState.value = _uiState.value.copy(devicePassword = pwd)
        // 密码修改时，立即断开现有长连接，防止旧连接继续运行
        disconnectService()
    }

    fun generateRandomPassword() {
        viewModelScope.launch {
            val newPwd = appPreferences.regeneratePassword()
            _uiState.value = _uiState.value.copy(devicePassword = newPwd)
            // 重新生成密码时，立即断开现有长连接
            disconnectService()
            AppLogger.log(LogLevel.INFO, "密钥已重置", "生成了新的设备密钥，旧连接已安全切断")
        }
    }

    fun saveConfigAndConnect() {
        viewModelScope.launch {
            // 校验无障碍权限，若未开启则禁止连接服务器
            val isA11yActive = ControlAccessibilityService.isServiceConnected()
            if (!isA11yActive) {
                val forbiddenMsg = "未开启无障碍服务，已禁止连接服务器！"
                _uiState.value = _uiState.value.copy(
                    errorMessage = forbiddenMsg
                )
                AppLogger.log(LogLevel.ERROR, "禁止连接", "未开启无障碍服务，请先在【权限】标签页完成授权")
                return@launch
            }

            val current = uiState.value
            val nameError = ClientNamePolicy.validationError(current.clientName)
            if (nameError != null) {
                _uiState.value = _uiState.value.copy(clientNameError = nameError, errorMessage = nameError)
                return@launch
            }
            val name = ClientNamePolicy.normalize(current.clientName)
            appPreferences.saveConfig(current.serverUrl, current.devicePassword, name)

            val context = getApplication<Application>()
            ControlForegroundService.startService(context)

            _uiState.value = _uiState.value.copy(
                isConfigSaved = true,
                clientName = name,
                clientNameError = null,
                isClientNameSaved = true,
                errorMessage = null
            )
        }
    }

    fun disconnectService() {
        val context = getApplication<Application>()
        ControlForegroundService.stopService(context)
        _uiState.value = _uiState.value.copy(
            connectionState = ConnectionState.DISCONNECTED
        )
    }

    fun syncConnectionState(state: ConnectionState, errorMsg: String?) {
        _uiState.value = _uiState.value.copy(
            connectionState = state,
            errorMessage = errorMsg
        )
    }

    fun openAccessibilitySettings() {
        val context = getApplication<Application>()
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openNotificationSettings() {
        val context = getApplication<Application>()
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openBackgroundStartSettings() {
        val context = getApplication<Application>()
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun openOverlaySettings() {
        val context = getApplication<Application>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun openBatteryOptimizationSettings() {
        val context = getApplication<Application>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
