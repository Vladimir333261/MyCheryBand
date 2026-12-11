package ru.mychery.band

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

class CallStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return

        val prefs = context.getSharedPreferences(BleForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(BleForegroundService.KEY_CALLS_ENABLED, true)) return

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                @Suppress("DEPRECATION")
                val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                val caller = resolveContactName(context, number) ?: number ?: "Входящий звонок"
                val svc = Intent(context, BleForegroundService::class.java).apply {
                    action = BleForegroundService.ACTION_INCOMING_CALL
                    putExtra(BleForegroundService.EXTRA_CALLER, caller)
                }
                ContextCompat.startForegroundService(context, svc)
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK,
            TelephonyManager.EXTRA_STATE_IDLE -> {
                val svc = Intent(context, BleForegroundService::class.java).apply {
                    action = BleForegroundService.ACTION_CALL_ENDED
                }
                ContextCompat.startForegroundService(context, svc)
            }
        }
    }

    private fun resolveContactName(context: Context, phoneNumber: String?): String? {
        if (phoneNumber.isNullOrBlank()) return null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
