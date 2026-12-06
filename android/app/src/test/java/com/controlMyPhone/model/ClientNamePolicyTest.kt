package com.controlMyPhone.model

import org.junit.Assert.*
import org.junit.Test

class ClientNamePolicyTest {
    @Test
    fun normalizesWidthAndTrimsWhitespace() {
        assertEquals("My Phone", ClientNamePolicy.normalize("  Ｍｙ Phone　"))
        assertNull(ClientNamePolicy.validationError("我的手机"))
    }

    @Test
    fun countsUnicodeCodePointsRatherThanUtf16Units() {
        assertNull(ClientNamePolicy.validationError("📱".repeat(40)))
        assertNotNull(ClientNamePolicy.validationError("📱".repeat(41)))
    }

    @Test
    fun rejectsEmptyAndHiddenControlCharacters() {
        for (name in listOf("", " 　", "phone\nname", "phone\u200Bname", "phone\u0000name")) {
            assertNotNull(name, ClientNamePolicy.validationError(name))
        }
    }
}
