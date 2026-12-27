package com.controlMyPhone.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import java.security.SecureRandom
import java.util.UUID
import com.controlMyPhone.model.DeviceIdentity

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "control_settings")

class AppPreferences(private val context: Context, private val store: DataStore<Preferences> = context.dataStore) {

    companion object {
        private val KEY_SERVER_URL = stringPreferencesKey("server_url")
        private val KEY_DEVICE_PASSWORD = stringPreferencesKey("device_password")
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_CLIENT_NAME = stringPreferencesKey("client_name")
        private val KEY_KEEP_CONNECTED_ON_SCREEN_OFF = booleanPreferencesKey("keep_connected_on_screen_off")
        private val KEY_SHOW_BOUNDS_HIGHLIGHT = booleanPreferencesKey("show_bounds_highlight")
        private val KEY_HIDE_AGENT_PROMPTS = booleanPreferencesKey("hide_agent_prompts")
        private val KEY_SHOW_AGENT_PROMPTS = booleanPreferencesKey("show_agent_prompts")
        private val KEY_AUTO_DO_NOT_DISTURB = booleanPreferencesKey("auto_do_not_disturb")
        private val KEY_KEEP_SCREEN_AWAKE = booleanPreferencesKey("keep_screen_awake")
        private val KEY_INACTIVITY_TIMEOUT_MINUTES = intPreferencesKey("inactivity_timeout_minutes")
        private val KEY_MAX_RECONNECT_ATTEMPTS = intPreferencesKey("max_reconnect_attempts")

        const val DEFAULT_SERVER_URL = "wss://control.example.invalid/ws/device"
    }

    val serverUrlFlow: Flow<String> = store.data.map { prefs ->
        prefs[KEY_SERVER_URL] ?: DEFAULT_SERVER_URL
    }

    val devicePasswordFlow: Flow<String> = store.data.map { prefs ->
        prefs[KEY_DEVICE_PASSWORD] ?: ""
    }

    val deviceIdFlow: Flow<String> = store.data.map { prefs ->
        val scope = DeviceIdentity.scopeFor(prefs[KEY_SERVER_URL] ?: DEFAULT_SERVER_URL)
        prefs[stringPreferencesKey("device_id_$scope")] ?: prefs[KEY_DEVICE_ID] ?: ""
    }

    val keepConnectedOnScreenOffFlow: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_KEEP_CONNECTED_ON_SCREEN_OFF] ?: false
    }

    val showBoundsHighlightFlow: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_SHOW_BOUNDS_HIGHLIGHT] ?: true
    }

    val showAgentPromptsFlow: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_SHOW_AGENT_PROMPTS] ?: !(prefs[KEY_HIDE_AGENT_PROMPTS] ?: false)
    }

    val connectionPreferencesFlow: Flow<ConnectionPreferences> = store.data.map { prefs ->
        ConnectionPreferences(
            autoDoNotDisturb = prefs[KEY_AUTO_DO_NOT_DISTURB] ?: false,
            keepScreenAwake = prefs[KEY_KEEP_SCREEN_AWAKE] ?: true
        )
    }.distinctUntilChanged()

    val inactivityTimeoutMinutesFlow: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_INACTIVITY_TIMEOUT_MINUTES] ?: 5
    }

    val maxReconnectAttemptsFlow: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_MAX_RECONNECT_ATTEMPTS] ?: 3
    }

    /**
     * 初始化并持久化设备身份与随机操作密码
     */
    suspend fun ensureInitialized(): AppConfig {
        var currentServer = ""
        var currentPwd = ""
        var currentId = ""
        var currentClientName = ""
        var currentDeviceToken = ""
        var currentKeepConnected = false
        var currentShowBounds = true
        var currentShowAgentPrompts = true
        var currentAutoDoNotDisturb = false
        var currentKeepScreenAwake = true
        var currentInactivityTimeout = 5
        var currentMaxReconnect = 3

        store.edit { prefs ->
            if (prefs[KEY_DEVICE_ID].isNullOrBlank()) {
                prefs[KEY_DEVICE_ID] = "dev_" + UUID.randomUUID().toString().replace("-", "").take(12)
            }
            if (prefs[KEY_CLIENT_NAME].isNullOrBlank()) {
                prefs[KEY_CLIENT_NAME] = "Android-" + prefs[KEY_DEVICE_ID]!!.takeLast(6)
            }
            if (prefs[KEY_DEVICE_PASSWORD].isNullOrBlank()) {
                prefs[KEY_DEVICE_PASSWORD] = generateRandomPassword()
            }
            if (prefs[KEY_SERVER_URL].isNullOrBlank()) {
                prefs[KEY_SERVER_URL] = DEFAULT_SERVER_URL
            }
            if (prefs[KEY_SHOW_BOUNDS_HIGHLIGHT] == null) {
                prefs[KEY_SHOW_BOUNDS_HIGHLIGHT] = true
            }
            if (prefs[KEY_SHOW_AGENT_PROMPTS] == null) {
                // Preserve the old hide switch's effective behavior when upgrading.
                prefs[KEY_SHOW_AGENT_PROMPTS] = !(prefs[KEY_HIDE_AGENT_PROMPTS] ?: false)
            }
            prefs.remove(KEY_HIDE_AGENT_PROMPTS)
            if (prefs[KEY_INACTIVITY_TIMEOUT_MINUTES] == null) {
                prefs[KEY_INACTIVITY_TIMEOUT_MINUTES] = 5
            }
            if (prefs[KEY_MAX_RECONNECT_ATTEMPTS] == null) {
                prefs[KEY_MAX_RECONNECT_ATTEMPTS] = 3
            }

            currentServer = prefs[KEY_SERVER_URL]!!
            val identityScope = DeviceIdentity.scopeFor(currentServer)
            val tokenKey = stringPreferencesKey("device_token_$identityScope")
            if (prefs[tokenKey].isNullOrBlank()) prefs[tokenKey] = DeviceIdentity.newToken()
            currentDeviceToken = prefs[tokenKey]!!
            currentPwd = prefs[KEY_DEVICE_PASSWORD]!!
            currentId = prefs[stringPreferencesKey("device_id_$identityScope")] ?: prefs[KEY_DEVICE_ID]!!
            currentClientName = prefs[KEY_CLIENT_NAME]!!
            currentKeepConnected = prefs[KEY_KEEP_CONNECTED_ON_SCREEN_OFF] ?: false
            currentShowBounds = prefs[KEY_SHOW_BOUNDS_HIGHLIGHT] ?: true
            currentShowAgentPrompts = prefs[KEY_SHOW_AGENT_PROMPTS] ?: true
            currentAutoDoNotDisturb = prefs[KEY_AUTO_DO_NOT_DISTURB] ?: false
            currentKeepScreenAwake = prefs[KEY_KEEP_SCREEN_AWAKE] ?: true
            currentInactivityTimeout = prefs[KEY_INACTIVITY_TIMEOUT_MINUTES] ?: 5
            currentMaxReconnect = prefs[KEY_MAX_RECONNECT_ATTEMPTS] ?: 3
        }

        return AppConfig(
            serverUrl = currentServer,
            devicePassword = currentPwd,
            deviceId = currentId,
            clientName = currentClientName,
            deviceToken = currentDeviceToken,
            keepConnectedOnScreenOff = currentKeepConnected,
            showBoundsHighlight = currentShowBounds,
            showAgentPrompts = currentShowAgentPrompts,
            autoDoNotDisturb = currentAutoDoNotDisturb,
            keepScreenAwake = currentKeepScreenAwake,
            inactivityTimeoutMinutes = currentInactivityTimeout,
            maxReconnectAttempts = currentMaxReconnect
        )
    }

    suspend fun saveConfig(serverUrl: String, devicePassword: String, clientName: String) {
        val finalPassword = devicePassword.ifBlank { generateRandomPassword() }
        store.edit { prefs ->
            prefs[KEY_SERVER_URL] = serverUrl.trim()
            prefs[KEY_DEVICE_PASSWORD] = finalPassword.trim()
            prefs[KEY_CLIENT_NAME] = clientName
        }
    }

    suspend fun saveServerDeviceId(serverUrl: String, deviceId: String, expectedToken: String) {
        store.edit { prefs ->
            val scope = DeviceIdentity.scopeFor(serverUrl)
            require(deviceId == DeviceIdentity.deviceIdFor(expectedToken)) { "Device identity mismatch" }
            if (prefs[stringPreferencesKey("device_token_$scope")] == expectedToken) {
                prefs[stringPreferencesKey("device_id_$scope")] = deviceId
            }
        }
    }

    suspend fun saveKeepConnectedOnScreenOff(enabled: Boolean) {
        store.edit { prefs ->
            prefs[KEY_KEEP_CONNECTED_ON_SCREEN_OFF] = enabled
        }
    }

    suspend fun saveClientName(name: String) {
        store.edit { prefs ->
            prefs[KEY_CLIENT_NAME] = name
        }
    }

    suspend fun saveShowBoundsHighlight(enabled: Boolean) {
        store.edit { prefs ->
            prefs[KEY_SHOW_BOUNDS_HIGHLIGHT] = enabled
        }
    }

    suspend fun saveShowAgentPrompts(enabled: Boolean) {
        store.edit { prefs ->
            prefs[KEY_SHOW_AGENT_PROMPTS] = enabled
            prefs.remove(KEY_HIDE_AGENT_PROMPTS)
        }
    }

    suspend fun saveAutoDoNotDisturb(enabled: Boolean) {
        store.edit { it[KEY_AUTO_DO_NOT_DISTURB] = enabled }
    }

    suspend fun saveKeepScreenAwake(enabled: Boolean) {
        store.edit { it[KEY_KEEP_SCREEN_AWAKE] = enabled }
    }

    suspend fun saveInactivityTimeoutMinutes(mins: Int) {
        store.edit { prefs ->
            prefs[KEY_INACTIVITY_TIMEOUT_MINUTES] = mins.coerceAtLeast(0)
        }
    }

    suspend fun saveMaxReconnectAttempts(attempts: Int) {
        store.edit { prefs ->
            prefs[KEY_MAX_RECONNECT_ATTEMPTS] = attempts.coerceAtLeast(0)
        }
    }

    suspend fun regeneratePassword(): String {
        val newPwd = generateRandomPassword()
        store.edit { prefs ->
            prefs[KEY_DEVICE_PASSWORD] = newPwd
        }
        return newPwd
    }

    private fun generateRandomPassword(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val random = SecureRandom()
        val sb = StringBuilder(8)
        for (i in 0 until 8) {
            sb.append(chars[random.nextInt(chars.length)])
        }
        return sb.toString()
    }
}

data class AppConfig(
    val serverUrl: String,
    val devicePassword: String,
    val deviceId: String,
    val keepConnectedOnScreenOff: Boolean = false,
    val showBoundsHighlight: Boolean = true,
    val showAgentPrompts: Boolean = true,
    val autoDoNotDisturb: Boolean = false,
    val keepScreenAwake: Boolean = true,
    val inactivityTimeoutMinutes: Int = 5,
    val maxReconnectAttempts: Int = 3,
    val clientName: String = "",
    val deviceToken: String = ""
)

data class ConnectionPreferences(
    val autoDoNotDisturb: Boolean = false,
    val keepScreenAwake: Boolean = true
)
