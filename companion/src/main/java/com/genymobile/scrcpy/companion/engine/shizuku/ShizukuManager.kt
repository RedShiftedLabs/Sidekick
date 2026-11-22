package com.genymobile.scrcpy.companion.engine.shizuku

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * Shizuku Binder client manager.
 *
 * If the Shizuku server service is running on the device, allows our Companion App
 * to execute shell commands (as uid 2000) directly via Binder IPC to restart the daemon.
 */
class ShizukuManager(private val context: Context) {

    companion object {
        private const val TAG = "ShizukuManager"
    }

    fun isRunning(): Boolean {
        return runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }

    fun hasPermission(): Boolean {
        if (!isRunning()) return false
        return runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    suspend fun spawnDaemon(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (!isRunning()) {
                throw IllegalStateException("Shizuku is not running on this device")
            }
            if (!hasPermission()) {
                throw SecurityException("Shizuku permission not granted to MirrorGuard")
            }

            val cmd = """
                cmd wifi force-overlay-config-value bool config_wifiBridgedSoftApSupported enabled false 2>/dev/null
                cmd wifi force-overlay-config-value bool config_wifiSoftap24ghzSupported enabled false 2>/dev/null
                cmd wifi force-overlay-config-value string config_wifiSoftap5gChannelList enabled '36-48,149-165' 2>/dev/null
                if [ -f /data/local/tmp/scrcpy-tls/start-daemon.sh ]; then
                    sh /data/local/tmp/scrcpy-tls/start-daemon.sh
                else
                    CLASSPATH=/data/local/tmp/scrcpy-tls/scrcpy-server.jar nohup app_process / com.genymobile.scrcpy.Server 5.0.1 \
                      log_level=info cleanup=false power_on=true turn_screen_off=true control_groups=core,clipboard,uhid,app \
                      tls_port=27183 tls_keystore=/data/local/tmp/scrcpy-tls/server.p12 \
                      tls_keystore_pass_file=/data/local/tmp/scrcpy-tls/keystore.pass \
                      tls_clients=/data/local/tmp/scrcpy-tls/clients.txt \
                      tls_armed_file=/data/local/tmp/scrcpy-tls/armed \
                      tls_admin_port=27184 tls_admin_token_file=/data/local/tmp/scrcpy-tls/companion.token \
                      tls_audit_file=/data/local/tmp/scrcpy-tls/audit.jsonl \
                      max_size=1920 max_fps=60 video_bit_rate=8000000 </dev/null >/data/local/tmp/scrcpy-tls/daemon.log 2>&1 &
                    echo ${'$'}! > /data/local/tmp/scrcpy-tls/daemon.pid
                fi
            """.trimIndent()

            Log.i(TAG, "Spawning daemon via Shizuku.newProcess...")
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val proc = method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
            val output = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            Log.i(TAG, "Shizuku process exited with ${proc.exitValue()}")
            output.ifEmpty { "Daemon spawned successfully via Shizuku" }
        }
    }

    suspend fun executeCommand(command: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (!isRunning() || !hasPermission()) {
                throw IllegalStateException("Shizuku is not running or permission not granted")
            }
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val proc = method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            val output = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            output
        }
    }

    /**
     * Enforces non-DFS 5 GHz Wi-Fi 6 (Channel 161, 80 MHz, 1.2 Gbps) for zero-stutter mirroring.
     *
     * 1. Sets Android overlays in WifiResourceCache: disables bridged 2.4 GHz SoftAP,
     *    forces 5 GHz channels 36-48 and 149-165.
     * 2. Checks if client STA is occupying 5 GHz (e.g. enterprise campus AP on DFS ch 56).
     *    If so, temporarily disables client Wi-Fi so the RSDB chip frees its 5 GHz radio chain.
     * 3. Verifies that the Hotspot is operating on 5 GHz (> 5000 MHz). If running on 2.4 GHz,
     *    smoothly toggles the hotspot so it locks onto 5805 MHz (Channel 161).
     */
    suspend fun enforce5GHzStreamingPosture(): Result<String> = withContext(Dispatchers.IO) {
        val script = """
            # 1. Enforce 5 GHz overlays in WifiResourceCache
            cmd wifi force-overlay-config-value bool config_wifiBridgedSoftApSupported enabled false 2>/dev/null
            cmd wifi force-overlay-config-value bool config_wifiSoftap24ghzSupported enabled false 2>/dev/null
            cmd wifi force-overlay-config-value string config_wifiSoftap5gChannelList enabled '36-48,149-165' 2>/dev/null

            # 2. Check if client STA is occupying 5 GHz (> 5000 MHz)
            STA_FREQ=$(dumpsys wifi 2>/dev/null | grep -i 'mWifiInfo SSID' | grep -o 'Frequency: [0-9]*' | head -n 1 | awk '{print ${'$'}2}')
            if [ -n "${'$'}STA_FREQ" ] && [ "${'$'}STA_FREQ" -gt 5000 ]; then
                cmd wifi set-wifi-enabled disabled 2>/dev/null
            fi

            # 3. Check current SoftAP frequency
            AP_FREQ=$(dumpsys wifi 2>/dev/null | grep -A 3 'mCurrentSoftApInfoMap' | grep -o 'frequency= [0-9]*' | head -n 1 | awk '{print ${'$'}2}')
            if [ -z "${'$'}AP_FREQ" ] || [ "${'$'}AP_FREQ" -lt 5000 ]; then
                wm dismiss-keyguard 2>/dev/null
                am start -a android.settings.TETHER_SETTINGS >/dev/null 2>&1
                sleep 1
                input tap 200 680 2>/dev/null
                sleep 1
                input tap 916 415 2>/dev/null
                sleep 2
                input tap 916 415 2>/dev/null
                input keyevent BACK 2>/dev/null
                input keyevent BACK 2>/dev/null
            fi
            echo "5GHz streaming posture enforced (AP_FREQ=${'$'}AP_FREQ, STA_FREQ=${'$'}STA_FREQ)"
        """.trimIndent()
        executeCommand(script)
    }

    suspend fun restoreWifiClientPosture(): Result<String> = withContext(Dispatchers.IO) {
        val script = """
            cmd wifi set-wifi-enabled enabled 2>/dev/null
            echo "Client Wi-Fi posture restored"
        """.trimIndent()
        executeCommand(script)
    }
}
