package com.controlMyPhone.service

/** The platform backend owns only the DND change made by this connection. */
internal interface ConnectionDndBackend {
    fun hasAccess(): Boolean
    fun isDndEnabled(): Boolean
    fun activate()
    fun restore(): Boolean
}

internal class ConnectionDndSession(private val backend: ConnectionDndBackend) {
    private var handled = false

    fun update(connected: Boolean, enabled: Boolean) {
        if (!connected || !enabled) {
            handled = false
            backend.restore()
            return
        }
        if (handled || !backend.hasAccess()) return
        // A previous process/session may have left an owned change to clean up first.
        if (!backend.restore()) return
        if (!backend.isDndEnabled()) backend.activate()
        // Includes pre-existing DND: do not take ownership or reactivate after a user override.
        handled = true
    }

    fun restorePreviousSession() {
        handled = false
        backend.restore()
    }
}
