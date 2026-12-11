package ru.mychery.band

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat

class BandNotificationListener : NotificationListenerService() {

    private val allowedPackages = mapOf(
        "org.telegram.messenger" to "Telegram",
        "org.telegram.plus" to "Telegram",
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp",
        "com.google.android.apps.messaging" to "SMS",
        "com.android.mms" to "SMS",
        "com.samsung.android.messaging" to "SMS",
        "com.vkontakte.android" to "VK",
        "com.viber.voip" to "Viber",
        "com.microsoft.office.outlook" to "Outlook",
        "com.google.android.gm" to "Gmail"
    )

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val item = sbn ?: return
        val pkg = item.packageName ?: return
        if (pkg == packageName) return

        val prefs = getSharedPreferences(BleForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(BleForegroundService.KEY_NOTIFS_ENABLED, true)) return

        val appLabel = allowedPackages[pkg] ?: return
        val extras = item.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return

        val svc = Intent(this, BleForegroundService::class.java).apply {
            action = BleForegroundService.ACTION_APP_NOTIFICATION
            putExtra(BleForegroundService.EXTRA_APP_NAME, appLabel)
            putExtra(BleForegroundService.EXTRA_NOTIF_TITLE, title)
            putExtra(BleForegroundService.EXTRA_NOTIF_TEXT, text)
        }
        ContextCompat.startForegroundService(this, svc)
    }
}
