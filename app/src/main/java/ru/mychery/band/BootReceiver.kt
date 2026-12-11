package ru.mychery.band

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = context.getSharedPreferences(BleForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
            val savedMac = prefs.getString(BleForegroundService.KEY_SAVED_MAC, null)
            if (!savedMac.isNullOrBlank()) {
                val svcIntent = Intent(context, BleForegroundService::class.java).apply {
                    action = BleForegroundService.ACTION_START_AUTOCONNECT
                }
                ContextCompat.startForegroundService(context, svcIntent)
            }
        }
    }
}
