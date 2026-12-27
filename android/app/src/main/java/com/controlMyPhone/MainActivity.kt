package com.controlMyPhone

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.app.NotificationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.controlMyPhone.service.ControlForegroundService
import com.controlMyPhone.ui.MainScreen
import com.controlMyPhone.ui.MainViewModel
import com.controlMyPhone.ui.theme.ControlMyPhoneTheme
import com.controlMyPhone.ui.theme.PureWhite
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var foregroundService: ControlForegroundService? = null
    private var isBound = false
    private var connectionStateJob: Job? = null
    private var authorizationJob: Job? = null
    private var openSettingsRequested by mutableStateOf(false)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as ControlForegroundService.LocalBinder
            val instance = binder.getService()
            foregroundService = instance
            isBound = true

            // 监听长连接服务中的状态并同步到 ViewModel
            connectionStateJob?.cancel()
            authorizationJob?.cancel()
            connectionStateJob = lifecycleScope.launch {
                combine(instance.clientManager.connectionState, instance.clientManager.lastErrorMessage) { state, error ->
                    state to error
                }.collect { (state, error) -> viewModel.syncConnectionState(state, error) }
            }
            authorizationJob = lifecycleScope.launch {
                instance.clientManager.authorizationRequest.collect(viewModel::syncAuthorizationRequest)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            connectionStateJob?.cancel()
            authorizationJob?.cancel()
            foregroundService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        openSettingsRequested = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            intent?.action == NotificationManager.ACTION_AUTOMATIC_ZEN_RULE

        // 强行开启设备最高硬件刷新率 (120Hz / 144Hz)，解锁极致流畅的高帧率渲染
        enableHighRefreshRate()

        // 监听 Activity 生命周期，从设置或熄屏解锁返回前台时刷新权限与状态
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.checkPermissions()
            }
        })

        setContent {
            ControlMyPhoneTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = PureWhite
                ) {
                    MainScreen(viewModel = viewModel, openSettingsRequested = openSettingsRequested,
                        onSettingsRequestConsumed = { openSettingsRequested = false })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            intent.action == NotificationManager.ACTION_AUTOMATIC_ZEN_RULE) openSettingsRequested = true
    }

    /**
     * 自动检测手机硬件支持的最大刷新率 (90Hz / 120Hz / 144Hz) 并请求系统切换，
     * 解决某些手机品牌默认锁定 60Hz 帧率限制的问题。
     */
    private fun enableHighRefreshRate() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val display = display
                if (display != null) {
                    val supportedModes = display.supportedModes
                    val maxMode = supportedModes.maxByOrNull { it.refreshRate }
                    if (maxMode != null) {
                        val lp = window.attributes
                        lp.preferredDisplayModeId = maxMode.modeId
                        window.attributes = lp
                        Log.i("MainActivity", "Unlocked max hardware refresh rate: ${maxMode.refreshRate} Hz (Mode ID: ${maxMode.modeId})")
                    }
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                @Suppress("DEPRECATION")
                val windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                @Suppress("DEPRECATION")
                val defaultDisplay = windowManager?.defaultDisplay
                if (defaultDisplay != null) {
                    @Suppress("DEPRECATION")
                    val supportedModes = defaultDisplay.supportedModes
                    val maxMode = supportedModes.maxByOrNull { it.refreshRate }
                    if (maxMode != null) {
                        val lp = window.attributes
                        @Suppress("DEPRECATION")
                        lp.preferredDisplayModeId = maxMode.modeId
                        window.attributes = lp
                        Log.i("MainActivity", "Unlocked max hardware refresh rate: ${maxMode.refreshRate} Hz")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Failed to set high refresh rate mode", e)
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, ControlForegroundService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        connectionStateJob?.cancel()
        authorizationJob?.cancel()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }
}
