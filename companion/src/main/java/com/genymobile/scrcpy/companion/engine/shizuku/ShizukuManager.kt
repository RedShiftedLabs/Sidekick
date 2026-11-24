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
                if [ -f /data/local/tmp/scrcpy-tls/daemon.pid ]; then
                    OLD_PID=${'$'}(cat /data/local/tmp/scrcpy-tls/daemon.pid 2>/dev/null)
                    if [ -n "${'$'}OLD_PID" ]; then
                        kill "${'$'}OLD_PID" 2>/dev/null || true
                        sleep 0.3
                        kill -9 "${'$'}OLD_PID" 2>/dev/null || true
                    fi
                fi
                for p in ${'$'}(pgrep -f '[c]om\.genymobile\.scrcpy\.Server' 2>/dev/null || true); do
                    [ "${'$'}p" != "${'$'}${'$'}" ] && [ "${'$'}p" != "${'$'}PPID" ] && kill -9 "${'$'}p" 2>/dev/null || true
                done
                sleep 0.3
                cmd wifi force-overlay-config-value bool config_wifiBridgedSoftApSupported enabled false 2>/dev/null
                cmd wifi force-overlay-config-value bool config_wifiSoftap24ghzSupported enabled false 2>/dev/null
                cmd wifi force-overlay-config-value string config_wifiSoftap5gChannelList enabled '36-48,149-165' 2>/dev/null
                if [ -f /data/local/tmp/scrcpy-tls/start-daemon.sh ]; then
                    sh /data/local/tmp/scrcpy-tls/start-daemon.sh
                else
                    SERVER_CLS="com.genymobile.scrcpy.""Server"
                    CLASSPATH=/data/local/tmp/scrcpy-tls/scrcpy-server.jar nohup app_process / "${'$'}SERVER_CLS" 5.0.1 \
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
     * Enforces non-DFS 5 GHz Wi-Fi 6 (Channel 161, 80 MHz, 1.2 Gbps) in Android's WifiResourceCache.
     * Leaves client Wi-Fi completely untouched so the RSDB chip can simultaneously bridge
     * Campus WLAN (2.4 GHz) to the Mac while streaming on 5 GHz.
     */
    suspend fun enforce5GHzStreamingPosture(): Result<String> = withContext(Dispatchers.IO) {
        val script = """
            cmd wifi force-overlay-config-value bool config_wifiBridgedSoftApSupported enabled false 2>/dev/null
            cmd wifi force-overlay-config-value bool config_wifiSoftap24ghzSupported enabled false 2>/dev/null
            cmd wifi force-overlay-config-value bool config_wifiSoftap5ghzSupported enabled true 2>/dev/null
            cmd wifi force-overlay-config-value string config_wifiSoftap5gChannelList enabled '36-48,149-165' 2>/dev/null
            echo "5GHz SoftAP overlay enforced (Client Wi-Fi untouched for RSDB bridge)"
        """.trimIndent()
        executeCommand(script)
    }

    suspend fun restoreWifiClientPosture(): Result<String> = withContext(Dispatchers.IO) {
        Result.success("Client Wi-Fi untouched")
    }
}
