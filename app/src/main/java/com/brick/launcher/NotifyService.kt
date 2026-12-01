package com.brick.launcher

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Which apps have unread notifications: the home/list marks and the ✉ count on the LCD status
 * line. Only per-app counts are kept, in memory; notification content is never read or stored.
 */
class NotifyService : NotificationListenerService() {

    override fun onListenerConnected() { instance = this; refresh() }
    override fun onListenerDisconnected() { instance = null; counts = emptyMap(); fire() }
    override fun onNotificationPosted(sbn: StatusBarNotification?) = refresh()
    override fun onNotificationRemoved(sbn: StatusBarNotification?) = refresh()
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    private fun refresh() {
        val list = runCatching { activeNotifications }.getOrNull() ?: emptyArray()
        val m = HashMap<String, Int>()
        for (n in list) {
            val f = n.notification.flags
            if (n.packageName == packageName) continue
            if (f and Notification.FLAG_GROUP_SUMMARY != 0) continue
            // Unread marks skip ongoing (music, navigation, downloads) and silent foreground work.
            if (n.isOngoing || f and Notification.FLAG_FOREGROUND_SERVICE != 0) continue
            m[n.packageName] = (m[n.packageName] ?: 0) + 1
        }
        // Music/navigation/download notifications update every second or so: only redraw
        // home and the status line when the counts actually changed.
        if (m == counts) return
        counts = m
        fire()
    }

    companion object {
        @Volatile var counts: Map<String, Int> = emptyMap()
            private set
        @Volatile private var instance: NotifyService? = null

        private val listeners = LinkedHashSet<() -> Unit>()
        private val main = Handler(Looper.getMainLooper())

        fun listen(l: () -> Unit) { listeners += l }
        fun unlisten(l: () -> Unit) { listeners -= l }
        private fun fire() = main.post { listeners.toList().forEach { it() } }

        val total get() = counts.values.sum()
        val connected get() = instance != null

        fun granted(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(context, NotifyService::class.java)
            return flat.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
