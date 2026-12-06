package com.controlMyPhone

import android.app.Application
import com.controlMyPhone.data.AppPreferences
import com.controlMyPhone.ui.overlay.AgentPromptOverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ControlMyPhoneApp : Application() {

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var appPreferences: AppPreferences
        private set

    override fun onCreate() {
        super.onCreate()
        appPreferences = AppPreferences(this)
        com.controlMyPhone.network.ShellRunner.backgroundLogDirectory = filesDir
        applicationScope.launch {
            appPreferences.hideAgentPromptsFlow.collect { hidden ->
                AgentPromptOverlayManager.setHidden(this@ControlMyPhoneApp, hidden)
            }
        }
    }
}
