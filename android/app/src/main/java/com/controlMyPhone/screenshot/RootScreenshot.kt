package com.controlMyPhone.screenshot

import android.content.Context
import android.graphics.BitmapFactory
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Base64
import android.util.Log
import com.controlMyPhone.accessibility.ScreenshotData
import com.controlMyPhone.network.ShellRunner
import java.io.DataInputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class ScreenshotException(val code: String, message: String) : IOException(message)

/** A fresh, bounded worker per request. Unix socket bytes bypass su stdout and text decoding. */
class RootScreenshot(private val context: Context) {
    suspend fun capture(maxWidth: Int, quality: Int, requireSecure: Boolean): ScreenshotData = withContext(Dispatchers.IO) {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        val modes = if (Build.VERSION.SDK_INT in 29..30) listOf("system", "root") else listOf("root", "system")
        val failures = mutableListOf<String>()
        for (mode in modes + if (requireSecure) emptyList() else listOf("screencap")) {
            try {
                val started = SystemClock.elapsedRealtime()
                Log.i("RootScreenshot", "Capture started: mode=$mode, maxWidth=$maxWidth, quality=$quality")
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) throw ScreenshotException("ROOT_CAPTURE_TIMEOUT", "Root 截图超时")
                val frame = withTimeoutOrNull(remaining.coerceAtMost(6500)) { attempt(mode, maxWidth, quality) }
                    ?: throw ScreenshotException("ROOT_CAPTURE_TIMEOUT", "Root 截图未及时响应，请确认已授予 App Root 权限")
                Log.i("RootScreenshot", "Capture received: backend=${frame.backend}, jpegBytes=${frame.jpeg.size}, dimensions=${frame.width}x${frame.height}, elapsedMs=${SystemClock.elapsedRealtime() - started}")
                // Validate the actual JPEG header, not just su's (occasionally inaccurate) exit code.
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size, bounds)
                if (bounds.outWidth != frame.width || bounds.outHeight != frame.height) {
                    throw ScreenshotException("ROOT_INVALID_IMAGE", "Root 截图返回的图片尺寸不正确")
                }
                return@withContext ScreenshotData(
                    Base64.encodeToString(frame.jpeg, Base64.NO_WRAP), frame.width, frame.height,
                    frame.originalWidth, frame.originalHeight, frame.width.toFloat() / frame.originalWidth,
                    frame.backend, frame.secureLayers
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: ScreenshotWire.CaptureFailure) {
                failures += "$mode: ${error.message}"
            } catch (error: ScreenshotException) {
                if (error.code == "ROOT_UNAVAILABLE" || error.code == "ROOT_CAPTURE_TIMEOUT") throw error
                failures += "$mode: ${error.message}"
            } catch (error: IOException) {
                failures += "$mode: ${error.message}"
            }
        }
        throw ScreenshotException("ROOT_CAPTURE_FAILED", "Root 截图失败；系统可能不支持当前捕获接口或内容受硬件保护。" + failures.joinToString("；"))
    }

    private suspend fun attempt(mode: String, maxWidth: Int, quality: Int): ScreenshotWire.Frame = suspendCancellableCoroutine { continuation ->
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val name = "cmp_shot_$nonce"
        val server = LocalServerSocket(name)
        val connection = AtomicReference<LocalSocket?>()
        val process = AtomicReference<java.lang.Process?>()
        fun close() {
            runCatching { connection.get()?.close() } // EOF terminates worker, including blocked native capture.
            runCatching { server.close() }
            // Some su implementations block in destroy/pipe close. Never block coroutine cancellation.
            Thread({
                runCatching { process.get()?.destroy() }
                runCatching { process.get()?.inputStream?.close() }
                runCatching { process.get()?.errorStream?.close() }
            }, "RootScreenshot-cleanup").apply { isDaemon = true; start() }
        }
        continuation.invokeOnCancellation { close() }
        Thread({
            try {
                if (!continuation.isActive) return@Thread
                val args = listOf(name, nonce, Process.myUid().toString(), mode,
                    maxWidth.coerceIn(0, 4096).toString(), quality.coerceIn(10, 100).toString(),
                    (System.currentTimeMillis() + 6500).toString())
                val command = "exec /system/bin/env CLASSPATH=${ShellRunner.quote(context.applicationInfo.sourceDir)} " +
                    "/system/bin/app_process /system/bin ${RootScreenshotWorker::class.java.name} " + args.joinToString(" ") { ShellRunner.quote(it) }
                val child = try { ProcessBuilder("su", "-c", command).redirectErrorStream(true).start() }
                catch (error: IOException) { throw ScreenshotException("ROOT_UNAVAILABLE", "没有可用的 Root 环境，请启用无障碍截图或授予 Root 权限") }
                process.set(child)
                // Drain diagnostics only. The image is exclusively sent over the authenticated socket.
                Thread({ runCatching { child.inputStream.use { input -> val buffer = ByteArray(1024); while (input.read(buffer) >= 0) { } } } },
                    "RootScreenshot-stderr").apply { isDaemon = true; start() }
                child.outputStream.close()
                if (!continuation.isActive) return@Thread
                // poll() bounds native accept even on Android24-28, where the public timeval API
                // isn't available. Closing the listener also invalidates the pending poll.
                val poll = StructPollfd().apply { fd = server.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                if (Os.poll(arrayOf(poll), 6500) <= 0 || poll.revents.toInt() and OsConstants.POLLIN == 0) {
                    throw ScreenshotException("ROOT_UNAVAILABLE", "Root 截图进程未连接，请确认已授予 App Root 权限")
                }
                val socket = server.accept()
                connection.set(socket)
                if (!continuation.isActive) return@Thread
                socket.soTimeout = 6500
                if (socket.peerCredentials.uid != 0) throw IOException("Screenshot worker did not connect as root")
                val input = DataInputStream(socket.inputStream)
                ScreenshotWire.readHello(input, nonce)
                val frame = ScreenshotWire.read(input)
                continuation.resume(frame)
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(
                    if (connection.get() == null && error !is ScreenshotException)
                        ScreenshotException("ROOT_UNAVAILABLE", "Root 截图进程未连接，请确认 App 的 Root 授权：${error.message}")
                    else error)
            } finally { close() }
        }, "RootScreenshot-capture").apply { isDaemon = true; start() }
    }
}
