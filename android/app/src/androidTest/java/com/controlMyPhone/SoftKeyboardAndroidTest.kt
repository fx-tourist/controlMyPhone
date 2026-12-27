package com.controlMyPhone

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.controlMyPhone.accessibility.ControlAccessibilityService
import com.controlMyPhone.model.CommandActions
import com.controlMyPhone.model.ServerMessage
import com.controlMyPhone.network.CommandExecutor
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SoftKeyboardAndroidTest {
    private lateinit var service: ControlAccessibilityService

    @Before
    fun findEnabledService() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation
            .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        // Instrumentation restarts the target process; rebind only our already-enabled service.
        if (ControlAccessibilityService.instance == null) {
            val component = "com.controlMyPhone/com.controlMyPhone.accessibility.ControlAccessibilityService"
            val enabled = Settings.Secure.getString(instrumentation.targetContext.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            check(component in enabled.split(':')) { "Enable ControlMyPhone accessibility service first" }
            val others = enabled.split(':').filter { it != component }.joinToString(":")
            fun setServices(value: String) {
                // UiAutomation executes arguments directly, without shell quote parsing.
                val descriptor = automation.executeShellCommand(
                    if (value.isEmpty()) "settings delete secure enabled_accessibility_services"
                    else "settings put secure enabled_accessibility_services $value")
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            }
            try {
                setServices(others)
                delay(100)
            } finally {
                setServices(enabled)
            }
        }
        repeat(100) {
            ControlAccessibilityService.instance?.let {
                service = it
                withContext(Dispatchers.Main) {
                    service.restoreSoftKeyboard()
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                }
                delay(300)
                return@runBlocking
            }
            delay(100)
        }
        error("Enable ControlMyPhone accessibility service before running keyboard tests")
    }

    private fun assertAuto() = assertEquals(
        AccessibilityService.SHOW_MODE_AUTO, service.softKeyboardController.showMode
    )

    private fun assertHidden() = assertEquals(
        AccessibilityService.SHOW_MODE_HIDDEN, service.softKeyboardController.showMode
    )

    @Test
    fun absentKeyboardDoesNotAddAnimationWait() = runBlocking {
        assertFalse(service.isSoftKeyboardVisible())
        val start = SystemClock.uptimeMillis()
        service.withSoftKeyboardSuppressed {
            assertFalse(it.keyboardWasVisible)
            assertTrue("Added an unnecessary keyboard delay", SystemClock.uptimeMillis() - start < 200)
        }
        assertAuto()
    }

    @Test
    fun visibleKeyboardFinishesHidingBeforeActionAndAllowsManualInputAfterward() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val original = Settings.Secure.getString(instrumentation.targetContext.contentResolver,
            "show_ime_with_hard_keyboard")
        fun setting(value: String?) {
            val command = if (value == null) "settings delete secure show_ime_with_hard_keyboard"
                else "settings put secure show_ime_with_hard_keyboard $value"
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        }
        suspend fun tapEditor() {
            val rect = withContext(Dispatchers.Main) {
                val root = service.windows.first {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
                }.root!!
                root.refresh()
                val editor = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)!!
                editor.refresh()
                Rect().also {
                    editor.getBoundsInScreen(it)
                    editor.recycle(); root.recycle()
                }
            }
            val command = "input tap ${rect.centerX()} ${rect.centerY()}"
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        }
        try {
            setting("1")
            val launch = automation.executeShellCommand("am start -W -n " +
                "com.controlMyPhone.test/com.controlMyPhone.KeyboardFixtureActivity -f 0x10008000")
            ParcelFileDescriptor.AutoCloseInputStream(launch).use { it.readBytes() }
            withTimeout(3000) {
                while (true) {
                    val ready = service.windows.any { window ->
                        if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION || !window.isFocused) false
                        else window.root?.let { root ->
                            try { root.refresh(); root.packageName?.toString() == "com.controlMyPhone.test" }
                            finally { root.recycle() }
                        } == true
                    }
                    if (ready) break
                    delay(32)
                }
            }
            if (!service.isSoftKeyboardVisible()) tapEditor()
            repeat(50) {
                if (!service.isSoftKeyboardVisible()) delay(100)
            }
            assertTrue("Fixture keyboard did not open", service.isSoftKeyboardVisible())
            val start = SystemClock.uptimeMillis()
            service.withSoftKeyboardSuppressed {
                assertTrue(it.keyboardWasVisible)
                assertFalse("Action started while IME was still visible", service.isSoftKeyboardVisible())
                assertTrue("Skipped layout settling", SystemClock.uptimeMillis() - start >= 200)
                val result = service.inputText("keyboard QA")
                assertTrue(result.message, result.success)
                delay(400)
                assertFalse("Input into an already-focused editor reopened the keyboard", service.isSoftKeyboardVisible())
                val root = service.windows.first {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
                }.root!!
                try {
                    root.refresh()
                    val editor = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)!!
                    try {
                        editor.refresh()
                        assertEquals("keyboard QA", editor.text?.toString())
                    } finally { editor.recycle() }
                } finally { root.recycle() }
            }
            assertAuto()
            if (!service.isSoftKeyboardVisible()) tapEditor()
            repeat(30) { if (!service.isSoftKeyboardVisible()) delay(100) }
            assertTrue("Keyboard stayed blocked after operation", service.isSoftKeyboardVisible())
        } finally {
            withContext(Dispatchers.Main) { service.restoreSoftKeyboard() }
            setting(original)
        }
    }

    @Test
    fun normalCompletionRestoresKeyboard() = runBlocking {
        service.withSoftKeyboardSuppressed {
            assertHidden()
            delay(50)
            assertHidden()
        }
        assertAuto()
    }

    @Test
    fun exceptionRestoresKeyboard() = runBlocking {
        try {
            service.withSoftKeyboardSuppressed {
                assertHidden()
                throw IllegalStateException("test failure")
            }
        } catch (_: IllegalStateException) { }
        assertAuto()
    }

    @Test
    fun cancellationRestoresKeyboard() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            service.withSoftKeyboardSuppressed {
                entered.complete(Unit)
                delay(10000)
            }
        }
        entered.await()
        assertHidden()
        job.cancelAndJoin()
        assertAuto()
    }

    @Test
    fun overlappingOperationsKeepKeyboardSuppressedUntilLastRelease() = runBlocking {
        val entered = List(2) { CompletableDeferred<Unit>() }
        val finish = List(2) { CompletableDeferred<Unit>() }
        val jobs = List(2) { index ->
            launch(Dispatchers.Default) {
                service.withSoftKeyboardSuppressed {
                    entered[index].complete(Unit)
                    finish[index].await()
                }
            }
        }
        entered.forEach { it.await() }
        finish[0].complete(Unit)
        jobs[0].join()
        assertHidden()
        finish[1].complete(Unit)
        jobs[1].join()
        assertAuto()
    }

    @Test
    fun disconnectResetDoesNotLetOldOperationReleaseNewOperation() = runBlocking {
        val oldEntered = CompletableDeferred<Unit>()
        val oldFinish = CompletableDeferred<Unit>()
        val old = launch(Dispatchers.Default) {
            service.withSoftKeyboardSuppressed {
                oldEntered.complete(Unit)
                oldFinish.await()
            }
        }
        oldEntered.await()
        withContext(Dispatchers.Main) { service.restoreSoftKeyboard() }
        assertAuto()
        service.withSoftKeyboardSuppressed {
            oldFinish.complete(Unit)
            old.join()
            assertHidden()
        }
        assertAuto()
    }

    @Test
    fun failedRemoteClickDoesNotLeaveKeyboardHidden() = runBlocking {
        val response = CommandExecutor(InstrumentationRegistry.getInstrumentation().targetContext)
            .executeCommand(ServerMessage(
                type = "command", commandId = "keyboard-test", action = CommandActions.CLICK_NODE,
                params = buildJsonObject { put("text", "missing-" + UUID.randomUUID()) }
            ))
        assertFalse(response.success)
        assertAuto()
    }
}
