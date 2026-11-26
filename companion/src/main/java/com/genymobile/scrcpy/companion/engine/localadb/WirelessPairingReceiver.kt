package com.genymobile.scrcpy.companion.engine.localadb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.RemoteInput
import com.genymobile.scrcpy.companion.service.MonitorService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class WirelessPairingReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WirelessPairingNotifier.ACTION_SUBMIT_PAIRING_CODE) return

        val results = RemoteInput.getResultsFromIntent(intent)
        val code = results?.getCharSequence(WirelessPairingNotifier.KEY_PAIRING_CODE)?.toString()?.trim()
        if (code.isNullOrBlank()) {
            WirelessPairingNotifier.updatePairingResultNotification(
                context,
                success = false,
                message = "No pairing code entered.",
            )
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val manager = LocalAdbManager(appContext)
                val res = manager.pairWirelessDebugging(code)
                res.onSuccess { msg ->
                    WirelessPairingNotifier.updatePairingResultNotification(
                        appContext,
                        success = true,
                        message = "$msg. Reviving daemon...",
                    )
                    MonitorService.start(appContext, MonitorService.ACTION_REVIVE_DAEMON)
                }.onFailure { err ->
                    Log.w("WirelessPairingReceiver", "Notification pairing failed", err)
                    WirelessPairingNotifier.updatePairingResultNotification(
                        appContext,
                        success = false,
                        message = err.message ?: "Pairing failed. Re-open the pairing popup and try again.",
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
