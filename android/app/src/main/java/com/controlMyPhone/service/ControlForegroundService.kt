package com.controlMyPhone.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.controlMyPhone.ControlMyPhoneApp
import com.controlMyPhone.MainActivity
import com.controlMyPhone.R
import com.controlMyPhone.accessibility.ControlAccessibilityService
import com.controlMyPhone.data.AppLogger
import com.controlMyPhone.data.AppPreferences
import com.controlMyPhone.data.ConnectionPreferences
import com.controlMyPhone.data.LogLevel
import com.controlMyPhone.network.ConnectionState
import com.controlMyPhone.network.WebSocketClientManager
import com.controlMyPhone.model.AuthorizationRequest
import com.controlMyPhone.ui.overlay.KeepScreenOnOverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine

class ControlForegroundService : Service() {

    companion object {
        private const val TAG = "ControlForegroundService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "control_service_channel"
        private const val AUTH_CHANNEL_ID = "device_authorization_channel"
        private const val AUTH_NOTIFICATION_ID = 1002

        const val ACTION_START = "com.controlMyPhone.ACTION_START"
        const val ACTION_STOP = "com.controlMyPhone.ACTION_STOP"
        const val ACTION_CONNECT = "com.controlMyPhone.ACTION_CONNECT"
        const val ACTION_AUTHORIZATION_RESPONSE = "com.controlMyPhone.ACTION_AUTHORIZATION_RESPONSE"

        fun respondToAuthorization(context: Context, requestId: String, approved: Boolean) {
            context.startService(Intent(context, ControlForegroundService::class.java).apply {
                action = ACTION_AUTHORIZATION_RESPONSE
                putExtra("requestId", requestId)
                putExtra("approved", approved)
            })
        }

        fun startService(context: Context) {
            val intent = Intent(context, ControlForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, ControlForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)
    private val binder = LocalBinder()

    private lateinit var appPreferences: AppPreferences
    lateinit var clientManager: WebSocketClientManager
        private set

    private var screenReceiver: BroadcastReceiver? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var connectionPreferences = ConnectionPreferences()
    private val dndManager get() = (application as ControlMyPhoneApp).connectionDndManager

    inner class LocalBinder : Binder() {
        fun getService(): ControlForegroundService = this@ControlForegroundService
    }

    override fun onCreate() {
        super.onCreate()
        appPreferences = (application as ControlMyPhoneApp).appPreferences
        clientManager = WebSocketClientManager(this, serviceScope)

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, createNotification("连接就绪", "服务已启动"))

        // 监听熄屏广播：根据用户配置决定熄屏时是快速断开还是保持后台连接
        registerScreenOffReceiver()

        // Connection options apply immediately, including changes while already connected.
        serviceScope.launch {
            combine(clientManager.connectionState, appPreferences.connectionPreferencesFlow) { state, options ->
                state to options
            }.collect { (state, options) ->
                connectionPreferences = options
                applyConnectionPreferences(state)
                if (state != ConnectionState.CONNECTED) {
                    ControlAccessibilityService.instance?.restoreSoftKeyboard()
                }
                val (title, content) = when (state) {
                    ConnectionState.CONNECTED -> {
                        "MCP 远程控制服务" to if (options.keepScreenAwake)
                            "已连接，设备正受 Agent 操控（已保持亮屏）" else "已连接，设备正受 Agent 操控"
                    }
                    ConnectionState.CONNECTING -> {
                        "MCP 远程控制服务" to "正在尝试连接服务器..."
                    }
                    ConnectionState.WAITING_AUTHORIZATION -> {
                        "等待首次授权" to "让 Agent 发起连接请求，在 App 核对校验码后允许"
                    }
                    ConnectionState.DISCONNECTED -> {
                        "MCP 远程控制服务" to "连接已断开"
                    }
                    ConnectionState.AUTH_FAILED -> {
                        "MCP 远程控制服务" to "设备认证失败，请检查密码"
                    }
                    ConnectionState.ERROR -> {
                        "MCP 远程控制服务" to "重连已终止，请手动重新连接"
                    }
                }
                updateNotification(title, content)
            }
        }
        serviceScope.launch {
            clientManager.authorizationRequest.collect { request ->
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (request == null) manager.cancel(AUTH_NOTIFICATION_ID) else showAuthorizationNotification(request)
            }
        }
    }

    private fun applyConnectionPreferences(state: ConnectionState) {
        val active = state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING ||
            state == ConnectionState.WAITING_AUTHORIZATION
        if (active && connectionPreferences.keepScreenAwake) acquireScreenWakeLock()
        else releaseScreenWakeLock()
        // DND starts only after successful authentication, and releases even during reconnect.
        dndManager.update(state == ConnectionState.CONNECTED, connectionPreferences.autoDoNotDisturb)
    }

    private fun acquireScreenWakeLock() {
        // 1. 使用悬浮层辅助维持连接期间的亮屏状态
        KeepScreenOnOverlayManager.enableKeepScreenOn(this)

        // 2. 申请 CPU 和屏幕 WakeLock，辅助维持后台连接与亮屏状态
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock?.isHeld != true) {
                @Suppress("DEPRECATION")
                wakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                    "ControlMyPhone:KeepScreenOnWakeLock"
                ).apply {
                    acquire()
                }
            }
            Log.i(TAG, "Screen & CPU WakeLock acquired successfully.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire wake lock", e)
        }
    }

    private fun releaseScreenWakeLock() {
        KeepScreenOnOverlayManager.disableKeepScreenOn(this)
        if (wakeLock?.isHeld == true) {
            try {
                wakeLock?.release()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to release wake lock", e)
            }
        }
        wakeLock = null
    }

    private fun registerScreenOffReceiver() {
        if (screenReceiver != null) return
        screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == NotificationManager.ACTION_NOTIFICATION_POLICY_ACCESS_GRANTED_CHANGED) {
                    applyConnectionPreferences(clientManager.connectionState.value)
                    return
                }
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    serviceScope.launch {
                        val config = appPreferences.ensureInitialized()
                        if (config.keepConnectedOnScreenOff) {
                            Log.i(TAG, "Screen OFF detected, but keepConnectedOnScreenOff is TRUE. Maintaining connection.")
                            AppLogger.log(LogLevel.INFO, "系统熄屏", "检测到熄屏，当前已配置【熄屏保持连接】，长连接服务继续后台待命")
                        } else {
                            Log.i(TAG, "Screen OFF detected. Disconnecting WebSocket.")
                            AppLogger.log(LogLevel.INFO, "系统熄屏", "检测到设备熄屏，已自动快速断开 WebSocket 连接")
                            clientManager.disconnect()
                        }
                    }
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        filter.addAction(NotificationManager.ACTION_NOTIFICATION_POLICY_ACCESS_GRANTED_CHANGED)
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, ACTION_CONNECT -> {
                // Activity 仍绑定服务时，stopSelf 不会触发 onDestroy/onCreate。
                // 断开后再次 startForegroundService 必须在此重新提升前台，避免系统 ANR。
                startForeground(NOTIFICATION_ID, createNotification("正在连接", "正在连接远程控制服务器..."))
                serviceScope.launch {
                    val config = appPreferences.ensureInitialized()
                    clientManager.connect(config)
                }
            }
            ACTION_STOP -> {
                clientManager.disconnect()
                releaseScreenWakeLock()
                dndManager.restorePreviousSession()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_AUTHORIZATION_RESPONSE -> {
                val requestId = intent.getStringExtra("requestId") ?: return START_STICKY
                clientManager.respondToAuthorization(requestId, intent.getBooleanExtra("approved", false))
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onDestroy() {
        super.onDestroy()
        screenReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                Log.e(TAG, "Unregister screenReceiver error", e)
            }
        }
        screenReceiver = null
        releaseScreenWakeLock()
        dndManager.restorePreviousSession()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(AUTH_NOTIFICATION_ID)
        clientManager.disconnect()
        serviceScope.cancel()
        Log.i(TAG, "Foreground service destroyed.")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "远程控制服务通知",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持应用后台与 MCP 服务器连接的常驻通知"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
            manager.createNotificationChannel(NotificationChannel(
                AUTH_CHANNEL_ID, "首次连接授权", NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "Agent 请求首次连接时，提示核对校验码并授权" })
        }
    }

    private fun showAuthorizationNotification(request: AuthorizationRequest) {
        val intent = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, AUTH_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_phone_control)
            .setContentTitle("${request.agentName} 请求首次授权")
            .setContentText("校验码 ${request.displayCode}，点击核对并确认")
            .setContentIntent(intent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setTimeoutAfter((request.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(1))
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(AUTH_NOTIFICATION_ID, notification)
    }

    private fun createNotification(title: String, content: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_phone_control)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(title: String, content: String) {
        val notification = createNotification(title, content)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }
}
