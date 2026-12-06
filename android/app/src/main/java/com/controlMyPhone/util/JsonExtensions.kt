package com.controlMyPhone.util

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.longOrNull

fun JsonObject?.getString(key: String): String? {
    if (this == null) return null
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    return try {
        if (element is JsonPrimitive) {
            element.content
        } else {
            element.toString()
        }
    } catch (e: Exception) {
        null
    }
}

fun JsonObject?.getFloat(key: String, default: Float): Float {
    if (this == null) return default
    val element = this[key] ?: return default
    if (element is JsonNull) return default
    return try {
        if (element is JsonPrimitive) {
            element.floatOrNull ?: default
        } else default
    } catch (e: Exception) {
        default
    }
}

fun JsonObject?.getLong(key: String, default: Long): Long {
    if (this == null) return default
    val element = this[key] ?: return default
    if (element is JsonNull) return default
    return try {
        if (element is JsonPrimitive) {
            element.longOrNull ?: default
        } else default
    } catch (e: Exception) {
        default
    }
}

fun JsonObject?.getBoolean(key: String, default: Boolean): Boolean {
    if (this == null) return default
    val element = this[key] ?: return default
    if (element is JsonNull) return default
    return try {
        if (element is JsonPrimitive) {
            element.booleanOrNull ?: default
        } else default
    } catch (e: Exception) {
        default
    }
}
