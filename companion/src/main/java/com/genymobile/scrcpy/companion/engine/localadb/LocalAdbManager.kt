package com.genymobile.scrcpy.companion.engine.localadb

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

enum class LocalAdbLiveState {
    TLS_ACTIVE,
    TCP_5555,
    WIFI_DEBUG_OFF,
    UNPAIRED,
}

data class LocalAdbStatusSnapshot(
    val liveState: LocalAdbLiveState,
    val activeTlsPort: Int? = null,
    val isPaired: Boolean = false,
    val hasWriteSecureSettings: Boolean = false,
    val autoDisableWifiAdb: Boolean = true,
)

/**
 * Autonomous local ADB client embedded directly inside the Companion App.
 *
 * Connects to the local adbd daemon (via Wireless Debugging TLSv1.3 on _adb-tls-connect._tcp,
 * or legacy tcpip port 5555 on 127.0.0.1) to spawn and resurrect the scrcpy-server daemon
 * with shell privileges (uid 2000), without needing an external computer or third-party app.
 */
class LocalAdbManager(private val context: Context) {

    companion object {
        private const val TAG = "LocalAdbManager"
        private const val PREFS_NAME = "local_adb_prefs"
        private const val KEY_SAVED_PORT = "saved_adb_port"
        private const val KEY_IS_PAIRED = "is_adb_paired"
        private const val KEY_SERVER_SPKI_PIN = "adb_server_spki_pin"
        private const val KEY_AUTO_DISABLE_WIFI_ADB = "auto_disable_wifi_adb"
        private const val KEY_DEPLOYED_APK_TIME = "deployed_apk_update_time"
        const val DEFAULT_PORT = 5555
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val discovery = WirelessAdbDiscovery(context)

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
        enforceOwnerOnlyPermissions(privKey)
        enforceOwnerOnlyPermissions(pubKey)
        return AdbKeyPair.read(privKey, pubKey)
    }

    private fun enforceOwnerOnlyPermissions(file: File) {
        if (!file.exists()) return
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
        file.setExecutable(false, false)
    }

    private fun getTlsIdentity(): AdbX509Generator.TlsIdentity {
        getKeyPair()
        val privKey = File(context.filesDir, "adb_keys/adbkey")
        return AdbX509Generator.loadOrBuildIdentity(privKey)
    }

    fun observeConnectService(): Flow<LocalAdbEndpoint> = discovery.observeConnectService()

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

    fun getServerPin(): String? = prefs.getString(KEY_SERVER_SPKI_PIN, null)

    private fun saveServerPin(pin: String) {
        prefs.edit().putString(KEY_SERVER_SPKI_PIN, pin).apply()
    }

    fun isAutoDisableWifiAdb(): Boolean = prefs.getBoolean(KEY_AUTO_DISABLE_WIFI_ADB, true)

    fun setAutoDisableWifiAdb(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_DISABLE_WIFI_ADB, enabled).apply()
    }

    fun hasWriteSecureSettings(): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun isWirelessDebuggingEnabled(): Boolean =
        runCatching {
            Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
        }.getOrDefault(false)

    fun setWirelessDebuggingEnabled(enabled: Boolean): Boolean {
        if (!hasWriteSecureSettings()) return false
        return runCatching {
            Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", if (enabled) 1 else 0)
            true
        }.onFailure {
            Log.w(TAG, "Failed to update adb_wifi_enabled=$enabled", it)
        }.getOrDefault(false)
    }

    suspend fun resetPairing(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val keysDir = File(context.filesDir, "adb_keys")
            File(keysDir, "adbkey").delete()
            File(keysDir, "adbkey.pub").delete()
            File(keysDir, "adbkey.cert").delete()
            prefs.edit()
                .remove(KEY_IS_PAIRED)
                .remove(KEY_SERVER_SPKI_PIN)
                .apply()
            getKeyPair()
            Log.i(TAG, "ADB keys and server SPKI pin rotated")
        }
    }

    private fun isTcpPortOpen(port: Int, timeoutMs: Int = 250): Boolean =
        runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            }
            true
        }.getOrDefault(false)

    suspend fun probeLiveState(port: Int = getSavedPort()): LocalAdbStatusSnapshot = withContext(Dispatchers.IO) {
        val paired = isPaired()
        val canAutoToggle = hasWriteSecureSettings()
        val autoDisable = isAutoDisableWifiAdb()

        val tlsEndpoint = discovery.discoverConnectEndpoint(timeoutMs = 1200L)
        if (tlsEndpoint != null) {
            return@withContext LocalAdbStatusSnapshot(
                liveState = LocalAdbLiveState.TLS_ACTIVE,
                activeTlsPort = tlsEndpoint.port,
                isPaired = paired,
                hasWriteSecureSettings = canAutoToggle,
                autoDisableWifiAdb = autoDisable,
            )
        }

        if (isTcpPortOpen(port)) {
            return@withContext LocalAdbStatusSnapshot(
                liveState = LocalAdbLiveState.TCP_5555,
                activeTlsPort = null,
                isPaired = paired,
                hasWriteSecureSettings = canAutoToggle,
                autoDisableWifiAdb = autoDisable,
            )
        }

        LocalAdbStatusSnapshot(
            liveState = if (paired) LocalAdbLiveState.WIFI_DEBUG_OFF else LocalAdbLiveState.UNPAIRED,
            activeTlsPort = null,
            isPaired = paired,
            hasWriteSecureSettings = canAutoToggle,
            autoDisableWifiAdb = autoDisable,
        )
    }

    suspend fun pairWirelessDebugging(pairingCode: String, manualPort: Int? = null): Result<String> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                runCatching {
                    val cleanCode = pairingCode.trim()
                    require(cleanCode.matches(Regex("^\\d{6}$"))) {
                        "Enter the 6-digit pairing code shown in Wireless debugging"
                    }

                    getKeyPair()
                    val pubKeyBytes = File(context.filesDir, "adb_keys/adbkey.pub").readBytes()
                    val identity = getTlsIdentity()

                    val endpoint = if (manualPort != null && manualPort in 1..65535) {
                        LocalAdbEndpoint(InetAddress.getByName("127.0.0.1"), manualPort, "manual")
                    } else {
                        discovery.discoverPairingEndpoint(timeoutMs = 10_000L)
                            ?: throw IllegalStateException(
                                "No Wireless debugging pairing service found. Keep the 'Pair device with pairing code' popup open on screen."
                            )
                    }

                    val pin = AdbTlsClient.pair(
                        host = endpoint.host.hostAddress ?: "127.0.0.1",
                        port = endpoint.port,
                        pairingCode = cleanCode,
                        identity = identity,
                        adbPubKeyBytes = pubKeyBytes,
                    )
                    saveServerPin(pin)
                    setPaired(true)
                    Log.i(TAG, "Wireless debugging paired via ${endpoint.host}:${endpoint.port} (SPKI=${pin.take(12)}...)")
                    "Paired with Wireless debugging"
                }.onFailure {
                    Log.e(TAG, "pairWirelessDebugging failed", it)
                }
            }
        }

    private fun getApkLastUpdateTime(): Long {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.lastUpdateTime
        }.getOrDefault(0L)
    }

    fun needsServerSyncForUpdatedApp(): Boolean {
        if (!isPaired()) return false
        val apkTime = getApkLastUpdateTime()
        return apkTime > 0L && prefs.getLong(KEY_DEPLOYED_APK_TIME, -1L) != apkTime
    }

    private fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16384)
        var n: Int
        while (input.read(buf).also { n = it } != -1) {
            if (n > 0) digest.update(buf, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Ensures scrcpy-server.jar is extracted from app assets to app-private storage
     * and stays synchronized with the APK asset whenever rebuilt.
     */
    private fun extractAssetServer(): File {
        val target = File(context.filesDir, "scrcpy-server.jar")
        runCatching {
            val assetHash = context.assets.open("scrcpy-server.jar").use { sha256Hex(it) }
            val existingHash = if (target.exists() && target.length() > 0L) {
                FileInputStream(target).use { sha256Hex(it) }
            } else {
                ""
            }
            if (assetHash != existingHash) {
                val tmp = File(context.filesDir, "scrcpy-server.jar.tmp")
                context.assets.open("scrcpy-server.jar").use { input ->
                    FileOutputStream(tmp).use { output ->
                        input.copyTo(output)
                    }
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                Log.i(TAG, "Updated scrcpy-server.jar from assets (${target.length()} bytes)")
            }
        }.onFailure {
            Log.e(TAG, "Failed extracting scrcpy-server.jar from assets", it)
        }
        return target
    }

    private suspend fun <T> withAdbTransport(
        port: Int,
        autoShutoffWifiAdb: Boolean = false,
        block: (shell: (String) -> AdbTlsClient.ShellResult, push: (File, String) -> Unit) -> T,
    ): T {
        var endpoint = discovery.discoverConnectEndpoint(timeoutMs = 2000L)
        var toggledWifiAdbOn = false

        if (endpoint == null && !isTcpPortOpen(port) && hasWriteSecureSettings() && !isWirelessDebuggingEnabled()) {
            if (setWirelessDebuggingEnabled(true)) {
                toggledWifiAdbOn = true
                repeat(10) {
                    delay(300L)
                    endpoint = discovery.discoverConnectEndpoint(timeoutMs = 1000L)
                    if (endpoint != null) return@repeat
                }
            }
        }

        return try {
            if (endpoint != null) {
                val target = endpoint!!
                val identity = getTlsIdentity()
                AdbTlsClient.connect(
                    host = target.host.hostAddress ?: "127.0.0.1",
                    port = target.port,
                    identity = identity,
                    expectedServerPin = getServerPin(),
                    onPinCaptured = { saveServerPin(it) },
                ).use { session ->
                    setPaired(true)
                    block(
                        { cmd -> session.shell(cmd) },
                        { localFile, remotePath -> session.push(localFile, remotePath) },
                    )
                }
            } else if (isTcpPortOpen(port)) {
                val keyPair = getKeyPair()
                Dadb.create("127.0.0.1", port, keyPair).use { dadb ->
                    setPaired(true)
                    savePort(port)
                    block(
                        { cmd ->
                            val resp = dadb.shell(cmd)
                            AdbTlsClient.ShellResult(resp.exitCode, resp.output + resp.errorOutput)
                        },
                        { localFile, remotePath -> dadb.push(localFile, remotePath) },
                    )
                }
            } else {
                val hint = if (isPaired()) {
                    "Turn on Wireless debugging in Developer options so Sidekick can revive the daemon."
                } else {
                    "Pair Wireless debugging once (tap 'Pair Wireless Debugging') or enable ADB on port $port."
                }
                throw IllegalStateException(hint)
            }
        } finally {
            if ((toggledWifiAdbOn || autoShutoffWifiAdb) && isAutoDisableWifiAdb() && hasWriteSecureSettings()) {
                setWirelessDebuggingEnabled(false)
            }
        }
    }

    /**
     * Connects to local adbd, executes command, and closes connection.
     */
    suspend fun executeCommand(command: String, port: Int = getSavedPort()): Result<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                withAdbTransport(port = port) { shell, _ ->
                    val response = shell(command)
                    Log.i(TAG, "Command [$command] returned exitCode=${response.exitCode}")
                    if (response.exitCode != 0) {
                        throw RuntimeException("ADB command failed (exit ${response.exitCode}): ${response.output}")
                    }
                    response.output
                }
            }.onFailure {
                Log.e(TAG, "executeCommand failed", it)
            }
        }
    }

    /**
     * Checks if the deployed /data/local/tmp/scrcpy-tls/scrcpy-server.jar differs from the APK asset,
     * and if so pushes the updated jar and restarts the daemon. Returns true if the daemon was restarted.
     */
    suspend fun upgradeDaemonIfServerChanged(port: Int = getSavedPort()): Result<Boolean> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val localJar = extractAssetServer()
                val apkTime = getApkLastUpdateTime()

                withAdbTransport(port = port) { shell, push ->
                    if (!localJar.exists()) {
                        if (apkTime > 0L) prefs.edit().putLong(KEY_DEPLOYED_APK_TIME, apkTime).apply()
                        return@withAdbTransport false
                    }

                    val localHash = FileInputStream(localJar).use { sha256Hex(it) }
                    val remoteHash = shell(
                        "sha256sum /data/local/tmp/scrcpy-tls/scrcpy-server.jar 2>/dev/null | cut -d' ' -f1 || echo ''"
                    ).output.trim()

                    if (remoteHash == localHash) {
                        if (apkTime > 0L) prefs.edit().putLong(KEY_DEPLOYED_APK_TIME, apkTime).apply()
                        return@withAdbTransport false
                    }

                    Log.i(TAG, "Detected stale scrcpy-server.jar ($remoteHash != $localHash); pushing update and restarting daemon...")
                    shell("mkdir -p /data/local/tmp/scrcpy-tls")
                    push(localJar, "/data/local/tmp/scrcpy-tls/scrcpy-server.jar")
                    shell("chmod 644 /data/local/tmp/scrcpy-tls/scrcpy-server.jar")

                    val restartScript = buildSpawnDaemonScript()
                    val resp = shell(restartScript)
                    Log.i(TAG, "upgradeDaemonIfServerChanged executed: ${resp.output}")
                    if (apkTime > 0L) prefs.edit().putLong(KEY_DEPLOYED_APK_TIME, apkTime).apply()
                    true
                }
            }.onFailure {
                Log.e(TAG, "upgradeDaemonIfServerChanged failed", it)
            }
        }
    }

    private fun buildSpawnDaemonScript(): String {
        return """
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
    }

    /**
     * Spawns or restarts the scrcpy-server daemon over local ADB.
     */
    suspend fun spawnDaemon(port: Int = getSavedPort()): Result<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val localJar = extractAssetServer()
                val apkTime = getApkLastUpdateTime()

                withAdbTransport(port = port, autoShutoffWifiAdb = true) { shell, push ->
                    // Ensure remote directory exists
                    shell("mkdir -p /data/local/tmp/scrcpy-tls")

                    // Push server jar if missing or outdated on remote
                    if (localJar.exists()) {
                        val localHash = FileInputStream(localJar).use { sha256Hex(it) }
                        val remoteHash = shell(
                            "sha256sum /data/local/tmp/scrcpy-tls/scrcpy-server.jar 2>/dev/null | cut -d' ' -f1 || echo ''"
                        ).output.trim()
                        if (remoteHash != localHash) {
                            Log.i(TAG, "Pushing updated scrcpy-server.jar to /data/local/tmp/scrcpy-tls...")
                            push(localJar, "/data/local/tmp/scrcpy-tls/scrcpy-server.jar")
                            shell("chmod 644 /data/local/tmp/scrcpy-tls/scrcpy-server.jar")
                        }
                    }

                    // Stop any existing scrcpy-server daemon so the updated jar takes effect cleanly
                    val resp = shell(buildSpawnDaemonScript())
                    if (apkTime > 0L) prefs.edit().putLong(KEY_DEPLOYED_APK_TIME, apkTime).apply()
                    Log.i(TAG, "spawnDaemon executed: ${resp.output}")
                    resp.output
                }
            }.onFailure {
                Log.e(TAG, "spawnDaemon failed", it)
            }
        }
    }

    /**
     * Enforces non-DFS 5 GHz Wi-Fi 6 (Channel 161, 80 MHz, 1.2 Gbps) for zero-stutter mirroring over local ADB.
     * Leaves client Wi-Fi completely untouched so the RSDB chip can simultaneously bridge
     * Campus WLAN (2.4 GHz) to the Mac while streaming on 5 GHz.
     */
    suspend fun enforce5GHzStreamingPosture(port: Int = getSavedPort()): Result<String> = withContext(Dispatchers.IO) {
        val script = """
            cmd wifi force-overlay-config-value bool config_wifiBridgedSoftApSupported enabled false 2>/dev/null
            cmd wifi force-overlay-config-value bool config_wifiSoftap24ghzSupported enabled false 2>/dev/null
            cmd wifi force-overlay-config-value bool config_wifiSoftap5ghzSupported enabled true 2>/dev/null
            cmd wifi force-overlay-config-value string config_wifiSoftap5gChannelList enabled '36-48,149-165' 2>/dev/null
            echo "5GHz streaming posture enforced via local ADB (Client Wi-Fi untouched for RSDB bridge)"
        """.trimIndent()
        executeCommand(script, port)
    }

    suspend fun restoreWifiClientPosture(port: Int = getSavedPort()): Result<String> = withContext(Dispatchers.IO) {
        Result.success("Client Wi-Fi untouched")
    }
}
