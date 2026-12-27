package com.controlMyPhone.service

import android.app.AutomaticZenRule
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import androidx.core.net.toUri
import android.os.Build
import android.service.notification.Condition
import android.util.AtomicFile
import android.util.Log
import com.controlMyPhone.MainActivity
import com.controlMyPhone.data.AppLogger
import com.controlMyPhone.data.LogLevel
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

class ConnectionDndManager(context: Context) {
    private val session = ConnectionDndSession(AndroidConnectionDndBackend(context.applicationContext))

    fun update(connected: Boolean, enabled: Boolean) = safely {
        session.update(connected, enabled)
    }

    fun restorePreviousSession() = safely { session.restorePreviousSession() }

    private inline fun safely(block: () -> Unit) {
        try { block() }
        catch (error: Exception) {
            Log.e("ConnectionDnd", "Failed to apply or restore connection DND", error)
            AppLogger.log(LogLevel.ERROR, "连接免打扰", "应用或恢复免打扰失败，请检查系统授权：${error.message}")
        }
    }
}

private class AndroidConnectionDndBackend(private val context: Context) : ConnectionDndBackend {
    private val manager = context.getSystemService(NotificationManager::class.java)
    // Session state must survive a process restart but must never be restored onto another device.
    private val journal = AtomicFile(File(context.noBackupFilesDir, "connection-dnd.json"))
    private val conditionId = "condition://${context.packageName}/server-connected".toUri()

    override fun hasAccess(): Boolean = manager.isNotificationPolicyAccessGranted

    override fun isDndEnabled(): Boolean =
        manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL

    override fun activate() {
        val previous = manager.currentInterruptionFilter
        check(previous == NotificationManager.INTERRUPTION_FILTER_ALL)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // An app-owned rule composes with the user's manual/scheduled modes. Removing our
            // rule cannot turn those modes off (including Android15+ mode semantics).
            val rule = AutomaticZenRule(
                "ControlMyPhone 连接免打扰", null, ComponentName(context, MainActivity::class.java),
                conditionId, null, NotificationManager.INTERRUPTION_FILTER_PRIORITY, true
            )
            val id = manager.addAutomaticZenRule(rule)
            try {
                saveRecord(previous, id) // Durable ownership before activating the rule.
            } catch (error: Exception) {
                manager.removeAutomaticZenRule(id)
                throw error
            }
            manager.setAutomaticZenRuleState(id, Condition(conditionId, "服务器已连接", Condition.STATE_TRUE))
        } else {
            saveRecord(previous, null)
            manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        }
    }

    override fun restore(): Boolean {
        val record = readRecord() ?: return true
        if (!hasAccess()) return false // Keep the journal so granting access can finish cleanup.
        val ruleId = record.optString("ruleId").takeIf { it.isNotEmpty() }
        if (ruleId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            manager.getAutomaticZenRule(ruleId)?.let { rule ->
                manager.setAutomaticZenRuleState(ruleId,
                    Condition(rule.conditionId, "服务器连接已结束", Condition.STATE_FALSE))
                check(manager.removeAutomaticZenRule(ruleId)) { "无法移除连接免打扰规则" }
            }
        } else if (ruleId == null) {
            // API24–28 changes the global filter. Respect a different mode selected by the user.
            if (manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_PRIORITY) {
                manager.setInterruptionFilter(record.getInt("previousFilter"))
            }
        }
        journal.delete()
        return true
    }

    private fun readRecord(): JSONObject? = try {
        JSONObject(journal.readFully().toString(Charsets.UTF_8))
    } catch (_: FileNotFoundException) { null }

    private fun saveRecord(previousFilter: Int, ruleId: String?) {
        val bytes = JSONObject().put("previousFilter", previousFilter)
            .put("ruleId", ruleId ?: "").toString().toByteArray(Charsets.UTF_8)
        val stream = journal.startWrite()
        try {
            stream.write(bytes)
            journal.finishWrite(stream)
        } catch (error: Exception) {
            journal.failWrite(stream)
            throw error
        }
    }
}
