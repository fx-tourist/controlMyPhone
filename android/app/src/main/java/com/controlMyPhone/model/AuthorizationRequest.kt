package com.controlMyPhone.model

data class AuthorizationRequest(
    val requestId: String,
    val verificationCode: String,
    val expiresAtMs: Long,
    val agentName: String = "Agent"
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs >= expiresAtMs
    val displayCode: String get() = verificationCode.chunked(4).joinToString(" ")
}
