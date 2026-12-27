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
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Diagnostic matrix only; production keyboard policy is unchanged by this test APK. */
@RunWith(AndroidJUnit4::class)
class SoftKeyboardRestoreProbeAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val folder get() = File(instrumentation.targetContext.cacheDir, "ime-restore-probe").apply { mkdirs() }
    private lateinit var service: ControlAccessibilityService

    @Before fun requireExplicitDiagnosticRun() {
        assumeTrue("Opt-in diagnostic: pass -e imeRestoreProbe true",
            InstrumentationRegistry.getArguments().getString("imeRestoreProbe") == "true")
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private suspend fun mode(value: Int) = withContext(Dispatchers.Main) {
        assertTrue("Cannot set show mode", service.softKeyboardController.setShowMode(value))
    }

    private fun snapshot(case: String, stage: String) {
        val stamp = SystemClock.uptimeMillis()
        val state = shell("dumpsys input_method")
        File(folder, "$case-$stage-input.txt").writeText(state)
        File(folder, "$case-$stage-window.txt").writeText(shell("dumpsys window windows"))
        val windows = service.windows.joinToString { window ->
            val rect = Rect().also(window::getBoundsInScreen)
            "type=${window.type},id=${window.id},focused=${window.isFocused},rect=$rect"
        }
        val summary = "case=$case stage=$stage t=$stamp mode=${service.softKeyboardController.showMode} " +
            "setting=${Settings.Secure.getString(instrumentation.targetContext.contentResolver, "accessibility_soft_keyboard_mode")} " +
            "ime=${service.isSoftKeyboardVisible()} windows=[$windows]"
        println("IME_RESTORE $summary")
        File(folder, "events.txt").appendText(summary + "\n")
    }

    private suspend fun waitIme(visible: Boolean, timeout: Long = 3000): Boolean {
        val end = SystemClock.uptimeMillis() + timeout
        while (SystemClock.uptimeMillis() < end) {
            if (service.isSoftKeyboardVisible() == visible) return true
            delay(40)
        }
        return false
    }

    private suspend fun editorBounds(): Rect = withContext(Dispatchers.Main) {
        val root = service.windows.first { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }.root!!
        try {
            root.refresh()
            val editor = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)!!
            try { editor.refresh(); Rect().also(editor::getBoundsInScreen) }
            finally { editor.recycle() }
        } finally { root.recycle() }
    }

    private suspend fun tap() {
        val rect = editorBounds()
        shell("input tap ${rect.centerX()} ${rect.centerY()}")
    }

    private fun fixture(operation: String) {
        shell("am broadcast -a com.controlMyPhone.test.IME_RESTORE_PROBE -p com.controlMyPhone.test --es operation $operation")
    }

    @Test fun hiddenAutoMatrix() = runBlocking {
        SoftKeyboardAndroidTest().findEnabledService()
        service = requireNotNull(ControlAccessibilityService.instance)
        val original = Settings.Secure.getString(instrumentation.targetContext.contentResolver, "show_ime_with_hard_keyboard")
        shell("settings put secure show_ime_with_hard_keyboard 1")
        try {
            for (case in listOf("visible-empty", "visible-set-text", "hidden-tap", "normal-hide-then-lock", "hidden-empty")) {
                mode(AccessibilityService.SHOW_MODE_AUTO)
                val hidden = case.startsWith("hidden-")
                shell("am start -W -n com.controlMyPhone.test/com.controlMyPhone.KeyboardFixtureActivity -f 0x10008000 --ez initiallyHidden $hidden")
                delay(800)
                if (!hidden) {
                    if (!service.isSoftKeyboardVisible()) tap()
                    assertTrue("Baseline keyboard not visible: $case", waitIme(true))
                } else {
                    fixture("hide")
                    assertTrue(waitIme(false))
                }
                snapshot(case, "before")
                if (case == "normal-hide-then-lock") {
                    fixture("hide")
                    assertTrue(waitIme(false))
                    delay(300)
                }
                mode(AccessibilityService.SHOW_MODE_HIDDEN)
                assertTrue("Suppression not applied", waitIme(false))
                delay(200)
                if (case == "visible-set-text") assertTrue(service.inputText("restore probe").success)
                if (case == "hidden-tap" || case == "normal-hide-then-lock") { tap(); delay(300) }
                snapshot(case, "locked")
                mode(AccessibilityService.SHOW_MODE_AUTO)
                delay(500)
                snapshot(case, "auto")
                tap()
                val restored = waitIme(true)
                snapshot(case, "after-tap")
                if (!restored) {
                    delay(1000)
                    tap()
                    val second = waitIme(true)
                    snapshot(case, "second-tap")
                    fixture("hide")
                    delay(300)
                    tap()
                    val repaired = waitIme(true)
                    snapshot(case, "after-client-hide")
                    println("IME_RESTORE_RESULT case=$case restored=$restored secondTap=$second clientHideRepair=$repaired")
                } else println("IME_RESTORE_RESULT case=$case restored=true")
            }
        } finally {
            mode(AccessibilityService.SHOW_MODE_AUTO)
            shell(if (original == null) "settings delete secure show_ime_with_hard_keyboard"
                  else "settings put secure show_ime_with_hard_keyboard $original")
        }
    }

    @Test fun publicRecoveryOptions() = runBlocking {
        SoftKeyboardAndroidTest().findEnabledService()
        service = requireNotNull(ControlAccessibilityService.instance)
        val original = Settings.Secure.getString(instrumentation.targetContext.contentResolver, "show_ime_with_hard_keyboard")
        val ime = Settings.Secure.getString(instrumentation.targetContext.contentResolver, "default_input_method")
        shell("settings put secure show_ime_with_hard_keyboard 1")
        try {
            for (case in listOf("retry-hidden-auto", "ignore-hard-keyboard", "same-ime")) {
                mode(AccessibilityService.SHOW_MODE_AUTO)
                shell("am start -W -n com.controlMyPhone.test/com.controlMyPhone.KeyboardFixtureActivity -f 0x10008000 --ez initiallyHidden true")
                delay(700)
                fixture("hide")
                assertTrue(waitIme(false))
                mode(AccessibilityService.SHOW_MODE_HIDDEN)
                delay(200)
                tap()
                delay(300)
                mode(AccessibilityService.SHOW_MODE_AUTO)
                delay(500)
                tap()
                assertFalse("Expected blocked baseline for $case", waitIme(true, 1200))
                snapshot(case, "blocked")
                when (case) {
                    "retry-hidden-auto" -> { mode(AccessibilityService.SHOW_MODE_HIDDEN); delay(300); mode(AccessibilityService.SHOW_MODE_AUTO) }
                    "ignore-hard-keyboard" -> { mode(AccessibilityService.SHOW_MODE_IGNORE_HARD_KEYBOARD); delay(300); mode(AccessibilityService.SHOW_MODE_AUTO) }
                    "same-ime" -> withContext(Dispatchers.Main) { println("IME_RESTORE_SWITCH " + service.softKeyboardController.switchToInputMethod(ime)) }
                }
                delay(700)
                tap()
                val recovered = waitIme(true, 1500)
                snapshot(case, "recovery")
                fixture("hide")
                delay(300)
                tap()
                assertTrue("Client hide must still repair the fixture", waitIme(true))
                println("IME_PUBLIC_RECOVERY case=$case recovered=$recovered")
            }
        } finally {
            mode(AccessibilityService.SHOW_MODE_AUTO)
            shell(if (original == null) "settings delete secure show_ime_with_hard_keyboard"
                  else "settings put secure show_ime_with_hard_keyboard $original")
        }
    }

    @Test fun doubleCycleWithoutUserRecoveryTap() = runBlocking {
        SoftKeyboardAndroidTest().findEnabledService()
        service = requireNotNull(ControlAccessibilityService.instance)
        val original = Settings.Secure.getString(instrumentation.targetContext.contentResolver, "show_ime_with_hard_keyboard")
        shell("settings put secure show_ime_with_hard_keyboard 1")
        try {
            for (wait in listOf(300L, 50L, 0L)) repeat(3) { iteration ->
                mode(AccessibilityService.SHOW_MODE_AUTO)
                shell("am start -W -n com.controlMyPhone.test/com.controlMyPhone.KeyboardFixtureActivity -f 0x10008000 --ez initiallyHidden true")
                delay(700)
                fixture("hide")
                assertTrue(waitIme(false))
                mode(AccessibilityService.SHOW_MODE_HIDDEN)
                delay(200)
                tap()
                delay(300)
                var visibleSamples = 0
                val observer = launch(Dispatchers.Main) {
                    while (true) { if (service.isSoftKeyboardVisible()) visibleSamples++; delay(16) }
                }
                mode(AccessibilityService.SHOW_MODE_AUTO)
                delay(wait)
                mode(AccessibilityService.SHOW_MODE_HIDDEN)
                delay(wait)
                mode(AccessibilityService.SHOW_MODE_AUTO)
                delay(500)
                observer.cancelAndJoin()
                tap()
                val recovered = waitIme(true, 1200)
                snapshot("double-$wait-$iteration", "after-tap")
                fixture("hide")
                delay(200)
                println("IME_DOUBLE_RECOVERY wait=$wait iteration=$iteration recovered=$recovered visibleDuringRestore=$visibleSamples")
            }
        } finally {
            mode(AccessibilityService.SHOW_MODE_AUTO)
            shell(if (original == null) "settings delete secure show_ime_with_hard_keyboard"
                  else "settings put secure show_ime_with_hard_keyboard $original")
        }
    }
}
