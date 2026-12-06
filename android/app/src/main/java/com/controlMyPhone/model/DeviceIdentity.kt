package com.controlMyPhone.model

import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

object DeviceIdentity {
    fun deviceIdFor(token: String): String {
        require(token.matches(Regex("[a-f0-9]{64}"))) { "Invalid device credential" }
        val bytes = token.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return "dev_" + MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(32)
    }

    fun newToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** 不同服务器不复用身份凭证；同一 origin 的 URL 路径变更保留绑定。 */
    fun scopeFor(serverUrl: String): String {
        val origin = runCatching {
            val uri = URI(serverUrl.trim())
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: error("Missing scheme")
            val host = uri.host?.lowercase(Locale.ROOT) ?: error("Missing host")
            val port = if (uri.port >= 0) uri.port else if (scheme == "wss") 443 else 80
            "$scheme://$host:$port"
        }.getOrElse { serverUrl.trim() }
        return MessageDigest.getInstance("SHA-256").digest(origin.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
