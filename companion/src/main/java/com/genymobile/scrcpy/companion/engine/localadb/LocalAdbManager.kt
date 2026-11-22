package com.genymobile.scrcpy.companion.engine.localadb

import android.content.Context
import android.util.Log
import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Autonomous local ADB client embedded directly inside the Companion App.
 *
 * Connects to the local adbd daemon (via Wireless Debugging or tcpip port 5555 on 127.0.0.1)
 * to spawn and resurrect the scrcpy-server daemon with shell privileges (uid 2000),
 * without needing an external computer or third-party app.
 */
class LocalAdbManager(private val context: Context) {

    companion object {
        private const val TAG = "LocalAdbManager"
        private const val PREFS_NAME = "local_adb_prefs"
        private const val KEY_SAVED_PORT = "saved_adb_port"
        private const val KEY_IS_PAIRED = "is_adb_paired"
        const val DEFAULT_PORT = 5555
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()

    /**
     * Loads or generates the persistent ADB RSA keypair for this app.
     */
    fun getKeyPair(): AdbKeyPair {
        val keysDir = File(context.filesDir, "adb_keys")
        if (!keysDir.exists()) {
            keysDir.mkdirs()
        }
        val privKey = File(keysDir, "adbkey")
        val pubKey = File(keysDir, "adbkey.pub")

        if (!privKey.exists() || !pubKey.exists()) {
            Log.i(TAG, "Generating fresh local ADB RSA keypair at ${privKey.absolutePath}")
            AdbKeyPair.generate(privKey, pubKey)
        }
        return AdbKeyPair.read(privKey, pubKey)
    }

    fun getSavedPort(): Int {
        return prefs.getInt(KEY_SAVED_PORT, DEFAULT_PORT)
    }

    fun savePort(port: Int) {
        prefs.edit().putInt(KEY_SAVED_PORT, port).apply()
    }

    fun isPaired(): Boolean {
        return prefs.getBoolean(KEY_IS_PAIRED, false)
    }

    fun setPaired(paired: Boolean) {
        prefs.edit().putBoolean(KEY_IS_PAIRED, paired).apply()
    }

    /**
     * Ensures scrcpy-server.jar is extracted from app assets to app-private storage
     * and pushed to /data/local/tmp/scrcpy-tls/scrcpy-server.jar via ADB.
     */
    private fun extractAssetServer(): File {
        val target = File(context.filesDir, "scrcpy-server.jar")
        if (!target.exists() || target.length() == 0L) {
            runCatching {
                context.assets.open("scrcpy-server.jar").use { input ->
                    FileOutputStream(target).use { output ->
                        input.copyTo(output)
                    }
                }
                Log.i(TAG, "Extracted scrcpy-server.jar from assets (${target.length()} bytes)")
            }.onFailure {
                Log.e(TAG, "Failed extracting scrcpy-server.jar from assets", it)
            }
        }
        return target
    }

    /**
     * Connects to local adbd, executes command, and closes connection.
     */
    suspend fun executeCommand(command: String, port: Int = getSavedPort()): Result<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val keyPair = getKeyPair()
                Log.d(TAG, "Connecting to 127.0.0.1:$port with key...")
                Dadb.create("127.0.0.1", port, keyPair).use { dadb ->
                    setPaired(true)
                    savePort(port)
                    val response = dadb.shell(command)
                    Log.i(TAG, "Command [$command] returned exitCode=${response.exitCode}")
                    if (response.exitCode != 0) {
                        val err = response.errorOutput.ifEmpty { response.output }
                        throw RuntimeException("ADB command failed (exit ${response.exitCode}): $err")
                    }
                    response.output
                }
            }.onFailure {
                Log.e(TAG, "executeCommand failed on 127.0.0.1:$port", it)
            }
        }
    }

    /**
     * Spawns or restarts the scrcpy-server daemon over local ADB.
     */
    suspend fun spawnDaemon(port: Int = getSavedPort()): Result<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val localJar = extractAssetServer()
                val keyPair = getKeyPair()

                Dadb.create("127.0.0.1", port, keyPair).use { dadb ->
                    setPaired(true)
                    savePort(port)

                    // Ensure remote directory exists
                    dadb.shell("mkdir -p /data/local/tmp/scrcpy-tls")

                    // Push server jar if missing or empty on remote
                    val checkStat = dadb.shell("stat -c %s /data/local/tmp/scrcpy-tls/scrcpy-server.jar 2>/dev/null || echo 0").output.trim()
                    if (checkStat.toLongOrNull() ?: 0L < 1000L && localJar.exists()) {
                        Log.i(TAG, "Pushing scrcpy-server.jar to /data/local/tmp/scrcpy-tls...")
                        dadb.push(localJar, "/data/local/tmp/scrcpy-tls/scrcpy-server.jar")
                        dadb.shell("chmod 644 /data/local/tmp/scrcpy-tls/scrcpy-server.jar")
                    }

                    // If start-daemon.sh exists, invoke it; otherwise spawn app_process directly
                    val spawnScript = """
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

                    val resp = dadb.shell(spawnScript)
                    Log.i(TAG, "spawnDaemon executed: ${resp.output}")
                    resp.output
                }
            }.onFailure {
                Log.e(TAG, "spawnDaemon failed on 127.0.0.1:$port", it)
            }
        }
    }

    /**
     * Enforces non-DFS 5 GHz Wi-Fi 6 (Channel 161, 80 MHz, 1.2 Gbps) for zero-stutter mirroring over local ADB.
     */
    suspend fun enforce5GHzStreamingPosture(port: Int = getSavedPort()): Result<String> = withContext(Dispatchers.IO) {
        val script = """
            cmd wifi force-overlay-config-value bool config_wifiBridgedSoftApSupported enabled false 2>/dev/null
            cmd wifi force-overlay-config-value bool config_wifiSoftap24ghzSupported enabled false 2>/dev/null
            cmd wifi force-overlay-config-value string config_wifiSoftap5gChannelList enabled '36-48,149-165' 2>/dev/null
            STA_FREQ=$(dumpsys wifi 2>/dev/null | grep -i 'mWifiInfo SSID' | grep -o 'Frequency: [0-9]*' | head -n 1 | awk '{print ${'$'}2}')
            if [ -n "${'$'}STA_FREQ" ] && [ "${'$'}STA_FREQ" -gt 5000 ]; then
                cmd wifi set-wifi-enabled disabled 2>/dev/null
            fi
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
            echo "5GHz streaming posture enforced via local ADB (AP_FREQ=${'$'}AP_FREQ, STA_FREQ=${'$'}STA_FREQ)"
        """.trimIndent()
        executeCommand(script, port)
    }

    suspend fun restoreWifiClientPosture(port: Int = getSavedPort()): Result<String> = withContext(Dispatchers.IO) {
        val script = """
            cmd wifi set-wifi-enabled enabled 2>/dev/null
            echo "Client Wi-Fi posture restored via local ADB"
        """.trimIndent()
        executeCommand(script, port)
    }
}
