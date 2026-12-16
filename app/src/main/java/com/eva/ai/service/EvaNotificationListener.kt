package com.eva.ai.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Only active after the user explicitly enables "Notification access" for EVA in system settings.
 * Keeps the last few notifications in memory only (nothing is written to disk or uploaded).
 */
class EvaNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() { connected = true }
    override fun onListenerDisconnected() { connected = false }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val e = sbn.notification.extras
        val title = e.getCharSequence("android.title")?.toString().orEmpty()
        val text = e.getCharSequence("android.text")?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val line = "${appLabel(sbn.packageName)}: $title — $text".trim()
        synchronized(recent) {
            recent.add(0, line)
            while (recent.size > 15) recent.removeAt(recent.size - 1)
        }
        _posted.tryEmit(line)
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) { pkg }

    companion object {
        @Volatile var connected = false
        private val recent = mutableListOf<String>()
        private val _posted = MutableSharedFlow<String>(extraBufferCapacity = 8)
        /** One line ("App: title — text") per new notification from other apps. Nothing is replayed or stored. */
        val posted: SharedFlow<String> get() = _posted
        fun snapshot(): List<String> = synchronized(recent) { recent.toList() }
    }
}
