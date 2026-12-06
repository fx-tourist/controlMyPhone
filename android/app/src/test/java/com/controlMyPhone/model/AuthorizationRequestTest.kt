package com.controlMyPhone.model

import org.junit.Assert.*
import org.junit.Test

class AuthorizationRequestTest {
    @Test
    fun codeDisplayDoesNotChangeTheValueSentBack() {
        val request = AuthorizationRequest("request-1", "00123456", 1000)
        assertEquals("0012 3456", request.displayCode)
        assertEquals("00123456", request.verificationCode)
        assertFalse(request.isExpired(999))
        assertTrue(request.isExpired(1000))
        assertTrue(request.isExpired(1001))
    }
}
