package com.controlMyPhone.service

import org.junit.Assert.*
import org.junit.Test

class ConnectionDndSessionTest {
    private class Backend : ConnectionDndBackend {
        var access = true
        var userDnd = false
        var owned = false
        var activations = 0
        var removals = 0
        var failActivation = false
        override fun hasAccess() = access
        override fun isDndEnabled() = userDnd || owned
        override fun activate() {
            if (failActivation) throw IllegalStateException("platform error")
            activations++; owned = true
        }
        override fun restore(): Boolean {
            if (owned && !access) return false
            if (owned) { removals++; owned = false }
            return true
        }
    }

    @Test fun disabledPreferenceAndUnconnectedStatesDoNotEnableDnd() {
        val backend = Backend(); val session = ConnectionDndSession(backend)
        session.update(false, true); session.update(true, false)
        assertEquals(0, backend.activations)
    }

    @Test fun authenticatedConnectionEnablesOnceAndDisconnectRestores() {
        val backend = Backend(); val session = ConnectionDndSession(backend)
        repeat(3) { session.update(true, true) }
        assertEquals(1, backend.activations)
        session.update(false, true)
        assertFalse(backend.owned); assertEquals(1, backend.removals)
    }

    @Test fun preExistingDndIsNeverOwnedOrRemoved() {
        val backend = Backend().apply { userDnd = true }; val session = ConnectionDndSession(backend)
        session.update(true, true); session.update(false, true)
        assertTrue(backend.userDnd); assertEquals(0, backend.activations); assertEquals(0, backend.removals)
    }

    @Test fun userModeEnabledDuringConnectionSurvivesDisconnect() {
        val backend = Backend(); val session = ConnectionDndSession(backend)
        session.update(true, true); backend.userDnd = true
        session.update(false, true)
        assertTrue(backend.userDnd); assertFalse(backend.owned)
    }

    @Test fun preferenceCanBeChangedWithoutReconnecting() {
        val backend = Backend(); val session = ConnectionDndSession(backend)
        session.update(true, false); session.update(true, true)
        assertTrue(backend.owned)
        session.update(true, false); assertFalse(backend.owned)
        session.update(true, true); assertEquals(2, backend.activations)
    }

    @Test fun deniedPermissionCanBeGrantedDuringConnection() {
        val backend = Backend().apply { access = false }; val session = ConnectionDndSession(backend)
        session.update(true, true); assertFalse(backend.owned)
        backend.access = true; session.update(true, true); assertTrue(backend.owned)
    }

    @Test fun permissionLossPreservesPendingCleanupUntilAccessReturns() {
        val backend = Backend(); val session = ConnectionDndSession(backend)
        session.update(true, true); backend.access = false
        session.update(false, true); assertTrue(backend.owned)
        backend.access = true; session.update(false, true); assertFalse(backend.owned)
    }

    @Test fun userOverrideDoesNotGetReactivatedByUnrelatedUpdates() {
        val backend = Backend(); val session = ConnectionDndSession(backend)
        session.update(true, true); backend.owned = false
        session.update(true, true); assertEquals(1, backend.activations)
        session.update(false, true); session.update(true, true)
        assertEquals(2, backend.activations)
    }

    @Test fun staleSessionIsRestoredBeforeANewConnection() {
        val backend = Backend().apply { owned = true }; val session = ConnectionDndSession(backend)
        session.restorePreviousSession()
        assertFalse(backend.owned); assertEquals(1, backend.removals)
        session.update(true, true); assertTrue(backend.owned)
    }

    @Test fun failedActivationDoesNotMarkTheSessionAsHandled() {
        val backend = Backend().apply { failActivation = true }; val session = ConnectionDndSession(backend)
        try { session.update(true, true); fail("Expected failure") } catch (_: IllegalStateException) { }
        backend.failActivation = false; session.update(true, true)
        assertTrue(backend.owned)
    }
}
