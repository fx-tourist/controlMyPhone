package com.controlMyPhone

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.controlMyPhone.accessibility.ControlAccessibilityService
import com.controlMyPhone.data.AppConfig
import com.controlMyPhone.model.CommandActions
import com.controlMyPhone.model.ServerMessage
import com.controlMyPhone.network.CommandExecutor
import com.controlMyPhone.network.WebSocketClientManager
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CommandSequenceAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val executor = CommandExecutor(instrumentation.targetContext)
    private val service get() = requireNotNull(ControlAccessibilityService.instance)
    private val tap = """{"action":"swipe_coordinates","params":{"startX":300,"startY":400,"endX":300,"endY":400,"durationMs":60,"pauseMs":0}}"""
    private val longWait = """{"action":"wait","params":{"durationMs":4000}}"""
    private val fail = """{"action":"open_app","params":{"packageName":"com.controlMyPhone.nonexistent"}}"""
    private fun command(steps: String, options: String = "") = ServerMessage(
        type = "command", commandId = "test", action = CommandActions.RUN_SEQUENCE,
        params = Json.parseToJsonElement("""{"steps":[$steps]$options}""").jsonObject
    )

    @Before fun setup() {
        SoftKeyboardAndroidTest().findEnabledService()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val result = automation.executeShellCommand(
            "am start -W -n com.controlMyPhone.test/com.controlMyPhone.SequenceFixtureActivity -f 0x10008000"
        )
        ParcelFileDescriptor.AutoCloseInputStream(result).use { it.readBytes() }
        runBlocking { delay(500) }
        assertEquals("com.controlMyPhone.test", service.rootInActiveWindow?.packageName?.toString())
    }

    @Test fun threeTapsAndScreenshot() = runBlocking {
        val shot = """{"action":"take_screenshot","params":{"maxWidth":240,"quality":60}}"""
        val response = executor.executeCommand(command("$tap,$tap,$tap,$shot"))
        assertTrue(response.message, response.success)
        val data = requireNotNull(response.data)
        assertEquals(data["completedSteps"].toString(), JsonPrimitive(4), data["completedSteps"])
        val screenshot = data.getValue("steps").jsonArray.last().jsonObject.getValue("data").jsonObject
        assertEquals(JsonPrimitive(240), screenshot["width"])
        assertTrue(screenshot.getValue("image").jsonPrimitive.content.isNotBlank())
        assertTrue(service.rootInActiveWindow!!.findAccessibilityNodeInfosByText("Tap 3").isNotEmpty())
        assertEquals(AccessibilityService.SHOW_MODE_AUTO, service.softKeyboardController.showMode)
    }

    @Test fun cancellationRestoresKeyboardAndReleasesSequence() = runBlocking {
        val job = launch(Dispatchers.Default) { executor.executeCommand(command("$longWait,$tap")) }
        withTimeout(3000) {
            while (service.softKeyboardController.showMode != AccessibilityService.SHOW_MODE_HIDDEN) delay(20)
        }
        val overlap = executor.executeCommand(command(tap))
        assertFalse(overlap.success)
        job.cancelAndJoin()
        assertEquals(AccessibilityService.SHOW_MODE_AUTO, service.softKeyboardController.showMode)
        assertTrue(service.rootInActiveWindow!!.findAccessibilityNodeInfosByText("Sequence ready").isNotEmpty())
        val next = executor.executeCommand(command(tap))
        assertEquals(JsonPrimitive(true), next.data?.get("ok"))
    }

    @Test fun socketLossCancelsRemainingTap() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = WebSocketClientManager(instrumentation.targetContext, scope)
        try {
            // Real transport, isolated loopback endpoint. Never load the user's server or credentials.
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                listener.soTimeout = 5000
                manager.connect(AppConfig("ws://127.0.0.1:${listener.localPort}", "test", "test", maxReconnectAttempts = 0))
                listener.accept().use { socket ->
                    socket.soTimeout = 5000
                    val headers = socket.getInputStream().bufferedReader()
                    val key = generateSequence { headers.readLine() }.takeWhile { it.isNotEmpty() }
                        .first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
                    val hash = MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                    val accept = Base64.encodeToString(hash, Base64.NO_WRAP)
                    val out = DataOutputStream(socket.getOutputStream())
                    out.writeBytes("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                        "Connection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
                    fun send(text: String) {
                        val bytes = text.toByteArray()
                        out.writeByte(0x81)
                        if (bytes.size < 126) out.writeByte(bytes.size)
                        else { out.writeByte(126); out.writeShort(bytes.size) }
                        out.write(bytes)
                        out.flush()
                    }
                    send("""{"type":"auth_response","success":true,"identityVerified":true}""")
                    val steps = """[$tap,{"action":"wait","params":{"durationMs":1500}},$tap]"""
                    send("""{"type":"command","commandId":"loss","action":"run_sequence","params":{"password":"test","steps":$steps}}""")
                    withTimeout(4000) {
                        while (service.rootInActiveWindow?.findAccessibilityNodeInfosByText("Tap 1").isNullOrEmpty()) delay(25)
                    }
                }
            }
            delay(2000)
            assertTrue(service.rootInActiveWindow!!.findAccessibilityNodeInfosByText("Tap 1").isNotEmpty())
            assertEquals(AccessibilityService.SHOW_MODE_AUTO, service.softKeyboardController.showMode)
        } finally {
            manager.disconnect()
            scope.cancel()
        }
    }

    @Test fun failStopContinueAndTimeout() = runBlocking {
        val stopped = executor.executeCommand(command("$fail,$tap"))
        assertEquals(JsonPrimitive(false), stopped.data?.get("ok"))
        assertEquals(1, stopped.data!!.getValue("steps").jsonArray.size)
        val continued = executor.executeCommand(command("$fail,$tap", ""","stopOnError":false"""))
        assertEquals(JsonPrimitive(1), continued.data?.get("completedSteps"))
        val timed = executor.executeCommand(command("$longWait,$tap", ""","timeoutMs":120"""))
        assertEquals(JsonPrimitive(true), timed.data?.get("timedOut"))
        assertEquals(JsonPrimitive(0), timed.data?.get("completedSteps"))
        assertEquals(AccessibilityService.SHOW_MODE_AUTO, service.softKeyboardController.showMode)
    }
}
