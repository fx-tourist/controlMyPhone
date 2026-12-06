package com.controlMyPhone.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class LogLevel {
    INFO,
    COMMAND,
    SUCCESS,
    ERROR
}

data class LogItem(
    val id: String = UUID.randomUUID().toString(),
    val timeStr: String = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date()),
    val level: LogLevel,
    val title: String,
    val details: String? = null
)

object AppLogger {
    private val _logs = MutableStateFlow<List<LogItem>>(emptyList())
    val logs: StateFlow<List<LogItem>> = _logs.asStateFlow()

    @Synchronized
    fun log(level: LogLevel, title: String, details: String? = null) {
        val newItem = LogItem(level = level, title = title, details = details)
        val currentList = _logs.value.toMutableList()
        currentList.add(0, newItem) // 最新日志放置在最顶部
        if (currentList.size > 300) {
            currentList.removeAt(currentList.lastIndex)
        }
        _logs.value = currentList
    }

    @Synchronized
    fun clear() {
        _logs.value = emptyList()
    }
}
