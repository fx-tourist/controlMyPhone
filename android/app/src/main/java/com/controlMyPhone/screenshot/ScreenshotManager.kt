package com.controlMyPhone.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.os.PowerManager
import android.util.Base64
import com.controlMyPhone.accessibility.ControlAccessibilityService
import com.controlMyPhone.accessibility.ScreenshotData
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ScreenshotManager(context: Context) {
    private val appContext = context.applicationContext
    private val root = RootScreenshot(appContext)

    companion object { private val mutex = Mutex() }

    suspend fun capture(service: ControlAccessibilityService?, maxWidth: Int, quality: Int): ScreenshotData = mutex.withLock {
        if (!(appContext.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive) {
            throw ScreenshotException("SCREEN_OFF", "屏幕已关闭，请先点亮屏幕后截图")
        }
        var accessibilityError: ScreenshotException? = null
        if (service != null) {
            try { return@withLock service.takeScreenshotCompressed(maxWidth.coerceIn(0, 4096), quality) }
            catch (error: CancellationException) { throw error }
            catch (error: ScreenshotException) { accessibilityError = error }
        }
        try { root.capture(maxWidth, quality, accessibilityError?.code == "ACCESSIBILITY_SECURE_WINDOW") }
        catch (error: CancellationException) { throw error }
        catch (error: ScreenshotException) {
            throw ScreenshotException(error.code, listOfNotNull(accessibilityError?.message, error.message).joinToString("；"))
        }
    }
}

/** Owns and releases the bitmap, including downscaled and exceptional paths. */
internal suspend fun encodeScreenshot(raw: Bitmap, maxWidth: Int, quality: Int): ScreenshotData = withContext(Dispatchers.Default) {
    var scaled: Bitmap? = null
    try {
        val ow = raw.width
        val oh = raw.height
        val width = if (maxWidth > 0) minOf(ow, maxWidth) else ow
        val height = maxOf(1, (oh.toLong() * width / ow).toInt())
        scaled = if (width == ow) raw else Bitmap.createScaledBitmap(raw, width, height, true)
        val bytes = ByteArrayOutputStream()
        check(scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), bytes)) { "JPEG compression failed" }
        check(bytes.size() <= ScreenshotWire.MAX_IMAGE_BYTES) { "截图超过 8 MiB，请降低 JPEG 质量或截图宽度" }
        ScreenshotData(Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP), width, height, ow, oh, width.toFloat() / ow)
    } finally {
        if (scaled != raw) scaled?.recycle()
        raw.recycle()
    }
}
