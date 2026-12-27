package com.controlMyPhone

import android.app.NotificationManager
import android.app.UiAutomation
import android.content.Context
import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.controlMyPhone.service.ConnectionDndManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Run only on a dedicated emulator: changes to manual DND are restored in @After. */
@RunWith(AndroidJUnit4::class)
class ConnectionDndAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var isolated: Context
    private lateinit var controller: ConnectionDndManager
    private lateinit var directory: File
    private var originalAccess = false
    private var changedManualMode = false
    private var prepared = false

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            .executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun expectFilter(filter: Int) = runBlocking {
        withTimeout(5000) { while (manager.currentInterruptionFilter != filter) delay(30) }
    }

    private fun permission(granted: Boolean) {
        shell("cmd notification ${if (granted) "allow_dnd" else "disallow_dnd"} ${context.packageName}")
        runBlocking { withTimeout(5000) {
            while (manager.isNotificationPolicyAccessGranted != granted) delay(30)
        } }
    }

    private fun manual(mode: String, filter: Int) {
        changedManualMode = true
        shell("cmd notification set_dnd $mode")
        expectFilter(filter)
    }

    @Before fun prepare() {
        assumeTrue("Dedicated emulator required", android.os.Build.FINGERPRINT.contains("generic") ||
            android.os.Build.MODEL.contains("sdk_gphone"))
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        assumeTrue("Do not disturb an existing user DND session",
            manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL)
        originalAccess = manager.isNotificationPolicyAccessGranted
        permission(true)
        directory = File(context.cacheDir, "dnd-test-${UUID.randomUUID()}").apply { mkdirs() }
        isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
        }
        controller = ConnectionDndManager(isolated)
        prepared = true
    }

    @After fun cleanup() {
        if (!prepared) return
        permission(true)
        controller.restorePreviousSession()
        if (changedManualMode) manual("all", NotificationManager.INTERRUPTION_FILTER_ALL)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        permission(originalAccess)
        directory.deleteRecursively()
    }

    @Test fun ownedRuleEnablesOnceAndDisconnectRestoresPreviousState() {
        val before = manager.automaticZenRules.keys
        controller.update(true, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        val during = manager.automaticZenRules.keys
        assertEquals(1, (during - before).size)
        repeat(3) { controller.update(true, true) }
        assertEquals(during, manager.automaticZenRules.keys)
        controller.update(false, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        assertEquals(before, manager.automaticZenRules.keys)
    }

    @Test fun preExistingPriorityModeIsNotModified() {
        manual("priority", NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        val before = manager.automaticZenRules.keys
        controller.update(true, true); controller.update(false, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        assertEquals(before, manager.automaticZenRules.keys)
    }

    @Test fun preExistingAlarmsOnlyModeIsNotModified() {
        manual("alarms", NotificationManager.INTERRUPTION_FILTER_ALARMS)
        val before = manager.automaticZenRules.keys
        controller.update(true, true); controller.update(false, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        assertEquals(before, manager.automaticZenRules.keys)
    }

    @Test fun userModeEnabledDuringConnectionSurvivesCleanup() {
        controller.update(true, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        manual("none", NotificationManager.INTERRUPTION_FILTER_NONE)
        controller.update(false, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
    }

    @Test fun turningOffPreferenceRestoresWithoutDisconnecting() {
        controller.update(true, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        controller.update(true, false)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
    }

    @Test fun restartedManagerRestoresJournaledSession() {
        val before = manager.automaticZenRules.keys
        controller.update(true, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        ConnectionDndManager(isolated).restorePreviousSession()
        expectFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        assertEquals(before, manager.automaticZenRules.keys)
    }

    @Test fun missingPermissionDoesNothingUntilGranted() {
        permission(false)
        controller.update(true, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        permission(true)
        controller.update(true, true)
        expectFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
    }
}
