package com.controlMyPhone.network

import java.io.DataInputStream
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.*
import org.junit.Test

class ControlWebSocketTransportTest {
    @Test fun slowImageReceiverDoesNotCauseAPrematurePingDisconnect() {
        val server = ServerSocket(0)
        val serverError = AtomicReference<Throwable?>()
        val peer = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 20000
                    val input = DataInputStream(socket.getInputStream())
                    val headers = StringBuilder()
                    while (!headers.endsWith("\r\n\r\n")) headers.append(input.readUnsignedByte().toChar())
                    val key = headers.lines().first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
                    val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
                    val output = socket.getOutputStream()
                    output.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
                    output.flush()
                    // Original 5s protocol pings fail at ~10s even though the connection is live.
                    Thread.sleep(11000)
                    assertEquals(1, input.readUnsignedByte() and 15)
                    val flags = input.readUnsignedByte()
                    var length = (flags and 127).toLong()
                    if (length == 126L) length = input.readUnsignedShort().toLong()
                    else if (length == 127L) length = input.readLong()
                    assertEquals(200000L, length)
                    if (flags and 128 != 0) input.readFully(ByteArray(4))
                    input.readFully(ByteArray(length.toInt()))
                    output.write(byteArrayOf(0x81.toByte(), 8) + "received".toByteArray())
                    output.flush()
                    Thread.sleep(200)
                }
            } catch (error: Throwable) { serverError.set(error) }
        }.apply { isDaemon = true; start() }
        val client = createControlWebSocketClient()
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val received = AtomicReference<String?>()
        val ws = client.newWebSocket(Request.Builder().url("http://127.0.0.1:${server.localPort}/").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send("x".repeat(200000)) }
            override fun onMessage(webSocket: WebSocket, text: String) { received.set(text); done.countDown() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { failure.set(t); done.countDown() }
        })
        try {
            assertTrue("Timed out waiting for live peer", done.await(18, TimeUnit.SECONDS))
            assertNull("False disconnect while transferring image", failure.get())
            assertEquals("received", received.get())
            peer.join(1000)
            assertNull(serverError.get())
        } finally {
            ws.cancel()
            server.close()
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}
