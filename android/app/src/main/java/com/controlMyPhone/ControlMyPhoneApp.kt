package com.controlMyPhone

import android.app.Application
import com.controlMyPhone.data.AppPreferences
import com.controlMyPhone.ui.overlay.AgentPromptOverlayManager
import com.controlMyPhone.service.ConnectionDndManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ControlMyPhoneApp : Application() {

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var appPreferences: AppPreferences
        private set
    lateinit var connectionDndManager: ConnectionDndManager
        private set

    override fun onCreate() {
        super.onCreate()
        appPreferences = AppPreferences(this)
        connectionDndManager = ConnectionDndManager(this)
        connectionDndManager.restorePreviousSession()
        com.controlMyPhone.network.ShellRunner.backgroundLogDirectory = filesDir
        applicationScope.launch {
            appPreferences.showAgentPromptsFlow.collect { enabled ->
                AgentPromptOverlayManager.setEnabled(this@ControlMyPhoneApp, enabled)
            }
        }
    }
}
