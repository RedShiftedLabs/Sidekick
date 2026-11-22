package com.genymobile.scrcpy.companion.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.genymobile.scrcpy.companion.auth.GoogleAuthManager
import com.genymobile.scrcpy.companion.cloud.CloudSyncManager
import com.genymobile.scrcpy.companion.data.AdminClient
import com.genymobile.scrcpy.companion.data.AdminConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Log.i("RelayBoot", "Device booted / package updated: waking Relay monitor & cloud presence")
            try {
                MonitorService.start(context)
            } catch (e: Exception) {
                Log.w("RelayBoot", "Failed to start MonitorService: ${e.message}")
            }

            val authManager = GoogleAuthManager(context)
            val user = authManager.currentUser.value
            if (user != null) {
                CoroutineScope(Dispatchers.IO).launch {
                    val configStore = AdminConfigStore(context)
                    val cfg = configStore.load()
                    val cloudManager = CloudSyncManager(context)
                    if (cfg.isConfigured) {
                        cloudManager.updateAdminClient(AdminClient(cfg))
                    }
                    cloudManager.startSync(user)
                    Log.i("RelayBoot", "Cloud presence active on boot for ${user.email}")
                }
            }
        }
    }
}
