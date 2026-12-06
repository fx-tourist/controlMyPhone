package com.controlMyPhone.model

import java.text.Normalizer

object ClientNamePolicy {
    fun normalize(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFKC).trim()

    fun validationError(name: String): String? {
        val normalized = normalize(name)
        val count = normalized.codePointCount(0, normalized.length)
        if (count !in 1..40) return "客户端名称需为 1–40 个字符"
        val containsControl = normalized.codePoints().anyMatch { codePoint ->
            val type = Character.getType(codePoint)
            type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt() ||
                type == Character.SURROGATE.toInt()
        }
        return if (containsControl) "客户端名称不能包含控制或隐藏字符" else null
    }
}
