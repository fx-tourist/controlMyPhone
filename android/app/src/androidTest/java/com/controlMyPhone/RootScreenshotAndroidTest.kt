package com.controlMyPhone

import android.content.ComponentName
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.controlMyPhone.accessibility.ScreenshotData
import com.controlMyPhone.screenshot.RootScreenshot
import com.controlMyPhone.screenshot.ScreenshotManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Run on an explicitly Root-authorized device. Assertions inspect actual pixels, not exit codes. */
@RunWith(AndroidJUnit4::class)
class RootScreenshotAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext

    private suspend fun fixture(secure: Boolean, landscape: Boolean = false, reverse: Boolean = false) {
        instrumentation.context.startActivity(Intent().apply {
            component = ComponentName(instrumentation.context.packageName, ScreenshotFixtureActivity::class.java.name)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            putExtra("secure", secure)
            putExtra("landscape", landscape)
            putExtra("reverse", reverse)
        })
        delay(700)
    }

    private fun assertPixels(shot: ScreenshotData) {
        val bytes = Base64.decode(shot.base64Image, Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertNotNull(bitmap)
        try {
            assertEquals(shot.width, bitmap.width)
            assertEquals(shot.height, bitmap.height)
            val expected = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
            listOf(.15f, .35f, .65f, .80f).forEachIndexed { index, y ->
                // Avoid the Root manager's central grant toast; it is external to the test window.
                val pixel = bitmap.getPixel(bitmap.width * 3 / 4, (bitmap.height * y).toInt())
                assertTrue("Wrong red channel at $y", kotlin.math.abs(Color.red(pixel) - Color.red(expected[index])) < 25)
                assertTrue("Wrong green channel at $y", kotlin.math.abs(Color.green(pixel) - Color.green(expected[index])) < 25)
                assertTrue("Wrong blue channel at $y", kotlin.math.abs(Color.blue(pixel) - Color.blue(expected[index])) < 25)
            }
        } finally { bitmap.recycle() }
    }

    @Test fun rootFallbackWorksWithoutAccessibility() = runBlocking {
        fixture(false)
        val shot = ScreenshotManager(app).capture(null, 540, 80)
        assertEquals(540, shot.width)
        assertTrue(shot.backend.startsWith("root-"))
        assertPixels(shot)
    }

    @Test fun flagSecurePixelsAreCaptured() = runBlocking {
        fixture(true)
        val shot = RootScreenshot(app).capture(540, 80, requireSecure = true)
        assertTrue("Secure layers were not included", shot.containsSecureLayers)
        assertPixels(shot)
    }

    @Test fun originalSizeAndScaleMetadataAgree() = runBlocking {
        fixture(true)
        val shot = RootScreenshot(app).capture(0, 80, requireSecure = true)
        assertEquals(shot.originalWidth, shot.width)
        assertEquals(shot.originalHeight, shot.height)
        assertEquals(1f, shot.scaleRatio, 0f)
        assertPixels(shot)
    }

    @Test fun cancellationDoesNotBreakTheNextCapture() = runBlocking {
        fixture(true)
        val root = RootScreenshot(app)
        val job = launch(Dispatchers.IO) { root.capture(540, 80, requireSecure = true) }
        delay(40)
        job.cancelAndJoin()
        assertPixels(root.capture(540, 80, requireSecure = true))
    }

    @Test fun callerDeadlineRemainsCancellationAndNextCaptureWorks() = runBlocking {
        fixture(true)
        val root = RootScreenshot(app)
        assertNull(withTimeoutOrNull(40) { root.capture(540, 80, requireSecure = true) })
        assertPixels(root.capture(540, 80, requireSecure = true))
    }

    @Test fun landscapeDimensionsMatchCurrentDisplay() = runBlocking {
        fixture(true, landscape = true)
        try {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            (app.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(metrics)
            assertTrue("Fixture did not rotate", metrics.widthPixels > metrics.heightPixels)
            val shot = RootScreenshot(app).capture(0, 80, requireSecure = true)
            assertEquals(metrics.widthPixels, shot.originalWidth)
            assertEquals(metrics.heightPixels, shot.originalHeight)
            assertPixels(shot)
        } finally { fixture(false) }
    }

    @Test fun reverseLandscapePixelsHaveTheCorrectOrientation() = runBlocking {
        fixture(true, landscape = true, reverse = true)
        try { assertPixels(RootScreenshot(app).capture(0, 80, requireSecure = true)) }
        finally { fixture(false) }
    }
}
