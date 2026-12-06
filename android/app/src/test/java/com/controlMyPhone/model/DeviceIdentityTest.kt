package com.controlMyPhone.model

import org.junit.Assert.*
import org.junit.Test

class DeviceIdentityTest {
    @Test
    fun selfProvingIdUsesRawCredentialBytes() {
        assertEquals("dev_66687aadf862bd776c8fc18b8e9f8e20", DeviceIdentity.deviceIdFor("00".repeat(32)))
        assertNotEquals(DeviceIdentity.deviceIdFor("00".repeat(32)), DeviceIdentity.deviceIdFor("01".repeat(32)))
        assertThrows(IllegalArgumentException::class.java) { DeviceIdentity.deviceIdFor("not-a-token") }
    }

    @Test
    fun tokensAreRandom256BitHexValues() {
        val a = DeviceIdentity.newToken()
        assertTrue(a.matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(a, DeviceIdentity.newToken())
    }

    @Test
    fun credentialsAreScopedToTheServerOrigin() {
        val scope = DeviceIdentity.scopeFor("wss://control.example.invalid/ws/device")
        assertEquals(scope, DeviceIdentity.scopeFor("wss://CONTROL.example.invalid:443/another/path"))
        assertNotEquals(scope, DeviceIdentity.scopeFor("ws://control.example.invalid/ws/device"))
        assertNotEquals(scope, DeviceIdentity.scopeFor("wss://other.example/ws/device"))
        assertNotEquals(scope, DeviceIdentity.scopeFor("wss://control.example.invalid:8443/ws/device"))
    }
}
