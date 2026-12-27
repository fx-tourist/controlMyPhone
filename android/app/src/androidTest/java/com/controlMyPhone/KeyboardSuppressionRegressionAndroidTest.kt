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
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeyboardSuppressionRegressionAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private lateinit var service: ControlAccessibilityService
    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
        .bufferedReader().use { it.readText() }

    private suspend fun editorBounds(web: Boolean = false): Pair<Int, Rect> = withContext(Dispatchers.Main) {
        val window = service.windows.first { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
        val root = window.root!!
        fun editable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isEditable) return AccessibilityNodeInfo.obtain(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { editable(child)?.let { return it } } finally { child.recycle() }
            }
            return null
        }
        try {
            root.refresh()
            check(root.packageName.toString() == "com.controlMyPhone.test") { "Input page was closed" }
            val editor = if (web) editable(root)!! else root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)!!
            try { window.id to Rect().also(editor::getBoundsInScreen) } finally { editor.recycle() }
        } finally { root.recycle() }
    }

    private suspend fun manualTap(web: Boolean = false) {
        val rect = editorBounds(web).second
        shell("input tap ${rect.centerX()} ${rect.centerY()}")
    }

    private suspend fun expectVisible(visible: Boolean) {
        val deadline = SystemClock.uptimeMillis() + 3000
        while (service.isSoftKeyboardVisible() != visible && SystemClock.uptimeMillis() < deadline) delay(32)
        assertEquals("Unexpected keyboard visibility", visible, service.isSoftKeyboardVisible())
    }

    private suspend fun prepare(web: Boolean = false): Int {
        val activity = if (web) "KeyboardWebFixtureActivity" else "KeyboardFixtureActivity"
        shell("am start -W -n com.controlMyPhone.test/com.controlMyPhone.$activity -f 0x10008000")
        val window = withTimeout(6000) {
            while (true) {
                val ready = try { editorBounds(web).first }
                    catch (_: NullPointerException) { null }
                    catch (_: NoSuchElementException) { null }
                if (ready != null) return@withTimeout ready
                delay(100)
            }
            error("No editor")
        }
        if (web) expectVisible(false) else expectVisible(true)
        return window
    }

    private fun state(): String = shell("am broadcast -a com.controlMyPhone.test.WEB_IME_STATE -p com.controlMyPhone.test")

    private suspend fun runCase(web: Boolean = false, cancelled: Boolean = false, overlap: Boolean = false) {
        SoftKeyboardAndroidTest().findEnabledService()
        service = requireNotNull(ControlAccessibilityService.instance)
        val old = Settings.Secure.getString(instrumentation.targetContext.contentResolver, "show_ime_with_hard_keyboard")
        shell("settings put secure show_ime_with_hard_keyboard 1")
        try {
            val window = prepare(web)
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            coroutineScope {
                val first = launch(Dispatchers.Default) {
                    service.withSoftKeyboardSuppressed {
                        assertEquals(AccessibilityService.SHOW_MODE_HIDDEN, service.softKeyboardController.showMode)
                        manualTap(web)
                        delay(250) // A denied show request is the Android17 regression trigger.
                        assertFalse(service.isSoftKeyboardVisible())
                        val result = service.inputText("suppressed input")
                        assertTrue(result.message, result.success)
                        delay(100)
                        assertFalse(service.isSoftKeyboardVisible())
                        entered.complete(Unit)
                        finish.await()
                    }
                }
                withTimeout(8000) { entered.await() }
                val secondEntered = CompletableDeferred<Unit>()
                val second = if (overlap) launch(Dispatchers.Default) {
                    service.withSoftKeyboardSuppressed {
                        secondEntered.complete(Unit)
                        delay(200)
                        assertEquals(AccessibilityService.SHOW_MODE_HIDDEN, service.softKeyboardController.showMode)
                    }
                } else null
                if (overlap) secondEntered.await()
                if (cancelled) first.cancelAndJoin() else { finish.complete(Unit); first.join() }
                second?.join()
            }
            assertEquals(AccessibilityService.SHOW_MODE_AUTO, service.softKeyboardController.showMode)
            assertEquals("Page changed during recovery", window, editorBounds(web).first)
            if (web) {
                val result = state()
                assertTrue(result, result.contains("suppressed input"))
                assertTrue(result, result.contains("editor"))
                assertTrue("Recovery blurred the HTML field: $result", result.contains("blurs\\\":0"))
            }
            manualTap(web)
            expectVisible(true)
            assertEquals(window, editorBounds(web).first)
        } finally {
            service.restoreSoftKeyboard()
            delay(200)
            shell(if (old == null) "settings delete secure show_ime_with_hard_keyboard"
                  else "settings put secure show_ime_with_hard_keyboard $old")
        }
    }

    @Test fun tapDuringSuppressionDoesNotBreakManualKeyboard() = runBlocking { runCase() }
    @Test fun cancellationAfterDeniedShowRestoresKeyboard() = runBlocking { runCase(cancelled = true) }
    @Test fun overlappingLeaseDoesNotReleaseTheKeyboardEarly() = runBlocking { runCase(overlap = true) }
    @Test fun webEditorKeepsValueAndFocusWithoutBlur() = runBlocking { runCase(web = true) }

    private suspend fun recoveryRace(reset: Boolean) {
        SoftKeyboardAndroidTest().findEnabledService()
        service = requireNotNull(ControlAccessibilityService.instance)
        val old = Settings.Secure.getString(instrumentation.targetContext.contentResolver, "show_ime_with_hard_keyboard")
        shell("settings put secure show_ime_with_hard_keyboard 1")
        val releasing = CompletableDeferred<Unit>()
        var autoSeen = false
        var resetDone = false
        val listener = AccessibilityService.SoftKeyboardController.OnShowModeChangedListener { _, mode ->
            if (mode == AccessibilityService.SHOW_MODE_AUTO) { autoSeen = true; releasing.complete(Unit) }
            else if (reset && autoSeen && !resetDone) {
                resetDone = true
                service.restoreSoftKeyboard()
            }
        }
        try {
            val window = prepare()
            withContext(Dispatchers.Main) { service.softKeyboardController.addOnShowModeChangedListener(listener) }
            coroutineScope {
                val first = launch(Dispatchers.Default) {
                    service.withSoftKeyboardSuppressed { manualTap(); delay(250) }
                }
                withTimeout(5000) { releasing.await() }
                val second = launch(Dispatchers.Default) {
                    service.withSoftKeyboardSuppressed {
                        assertEquals(AccessibilityService.SHOW_MODE_HIDDEN, service.softKeyboardController.showMode)
                        delay(180)
                        assertEquals(AccessibilityService.SHOW_MODE_HIDDEN, service.softKeyboardController.showMode)
                    }
                }
                first.join(); second.join()
            }
            if (reset) assertTrue("Did not exercise reset during the recovery transition", resetDone)
            assertEquals(AccessibilityService.SHOW_MODE_AUTO, service.softKeyboardController.showMode)
            assertEquals(window, editorBounds().first)
            manualTap(); expectVisible(true)
        } finally {
            withContext(Dispatchers.Main) { service.softKeyboardController.removeOnShowModeChangedListener(listener) }
            service.restoreSoftKeyboard(); delay(200)
            shell(if (old == null) "settings delete secure show_ime_with_hard_keyboard"
                  else "settings put secure show_ime_with_hard_keyboard $old")
        }
    }

    @Test fun nextOperationWaitsForPreviousRecovery() = runBlocking { recoveryRace(false) }
    @Test fun resetDuringRecoveryDoesNotUnlockTheNextOperation() = runBlocking { recoveryRace(true) }

    private suspend fun repeatedRecovery(web: Boolean, count: Int) {
        SoftKeyboardAndroidTest().findEnabledService()
        service = requireNotNull(ControlAccessibilityService.instance)
        val old = Settings.Secure.getString(instrumentation.targetContext.contentResolver, "show_ime_with_hard_keyboard")
        shell("settings put secure show_ime_with_hard_keyboard 1")
        try {
            val window = prepare(web)
            repeat(count) { index ->
                service.withSoftKeyboardSuppressed {
                    manualTap(web)
                    delay(50)
                    assertFalse("IME appeared while suppressed, iteration $index", service.isSoftKeyboardVisible())
                    val result = service.inputText("repeat-$index")
                    assertTrue(result.message, result.success)
                }
                assertEquals(window, editorBounds(web).first)
                manualTap(web)
                expectVisible(true)
            }
            if (web) {
                val result = state()
                assertTrue(result, result.contains("repeat-${count - 1}"))
                assertTrue(result, result.contains("blurs\\\":0"))
            }
        } finally {
            service.restoreSoftKeyboard(); delay(200)
            shell(if (old == null) "settings delete secure show_ime_with_hard_keyboard"
                  else "settings put secure show_ime_with_hard_keyboard $old")
        }
    }

    @Test fun twentyNativeRecoveriesKeepTheSameWindowUsable() = runBlocking { repeatedRecovery(false, 20) }
    @Test fun fiveWebRecoveriesDoNotBlurTheHtmlEditor() = runBlocking { repeatedRecovery(true, 5) }
}
