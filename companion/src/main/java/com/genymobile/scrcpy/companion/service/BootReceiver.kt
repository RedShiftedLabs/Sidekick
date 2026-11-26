package com.genymobile.scrcpy.companion.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Log.i("RelayBoot", "Device booted / package updated: waking Relay monitor")
            try {
                MonitorService.start(context)
            } catch (e: Exception) {
                Log.w("RelayBoot", "Failed to start MonitorService: ${e.message}")
            }
        }
    }
}
