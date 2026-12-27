package com.controlMyPhone

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.controlMyPhone.data.AppPreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ConnectionPreferencesAndroidTest {
    private fun preferencesCase(oldHidden: Boolean?, block: suspend (AppPreferences) -> Unit) = runBlocking {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "preferences-test-${UUID.randomUUID()}").apply { mkdirs() }
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) {
            File(directory, "settings.preferences_pb")
        }
        try {
            if (oldHidden != null) store.edit { it[booleanPreferencesKey("hide_agent_prompts")] = oldHidden }
            val preferences = AppPreferences(context, store)
            assertEquals(oldHidden != true, preferences.showAgentPromptsFlow.first())
            val config = preferences.ensureInitialized()
            assertEquals(oldHidden != true, config.showAgentPrompts)
            assertFalse(config.autoDoNotDisturb)
            assertTrue(config.keepScreenAwake)
            assertNull(store.data.first()[booleanPreferencesKey("hide_agent_prompts")])
            assertEquals(oldHidden != true, store.data.first()[booleanPreferencesKey("show_agent_prompts")])
            block(preferences)
        } finally {
            job.cancelAndJoin()
            directory.deleteRecursively()
        }
    }

    @Test fun freshInstallUsesRequestedDefaults() = preferencesCase(null) { }
    @Test fun oldHiddenPromptsStayHiddenAfterPositiveSwitchMigration() = preferencesCase(true) { }
    @Test fun oldVisiblePromptsStayVisibleAfterPositiveSwitchMigration() = preferencesCase(false) { }

    @Test fun savedOptionsAreReadBackAndPublishedImmediately() = preferencesCase(null) { preferences ->
        preferences.saveAutoDoNotDisturb(true)
        preferences.saveKeepScreenAwake(false)
        preferences.saveShowAgentPrompts(false)
        val config = preferences.ensureInitialized()
        assertTrue(config.autoDoNotDisturb); assertFalse(config.keepScreenAwake); assertFalse(config.showAgentPrompts)
        assertTrue(preferences.connectionPreferencesFlow.first().autoDoNotDisturb)
        assertFalse(preferences.connectionPreferencesFlow.first().keepScreenAwake)
        assertFalse(preferences.showAgentPromptsFlow.first())
    }
}
