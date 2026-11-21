package com.genymobile.scrcpy.companion.cloud

import android.content.Context
import android.os.Build
import android.util.Log
import com.genymobile.scrcpy.companion.auth.GoogleUserProfile
import com.genymobile.scrcpy.companion.data.AdminClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.util.UUID

data class CloudDevice(
    val deviceId: String,
    val userId: String,
    val deviceName: String,
    val platform: String,
    val spkiSha256: String,
    val ip: String,
    val port: Int,
    val presence: String,
    val lastHeartbeatMs: Long,
)

enum class CloudSyncStatus {
    DISABLED,
    CONNECTING,
    SYNCED,
    OFFLINE,
    ERROR
}

data class CloudSyncSnapshot(
    val status: CloudSyncStatus = CloudSyncStatus.DISABLED,
    val lastSyncTimeMs: Long = 0L,
    val syncedDevicesCount: Int = 0,
    val peerDevices: List<CloudDevice> = emptyList(),
    val errorMessage: String? = null,
)

class CloudSyncManager(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val deviceId: String = getOrCreateDeviceId()

    private val _state = MutableStateFlow(CloudSyncSnapshot())
    val state: StateFlow<CloudSyncSnapshot> = _state.asStateFlow()

    private var syncJob: Job? = null
    private var adminClient: AdminClient? = null
    private var currentUser: GoogleUserProfile? = null

    var backendUrl: String
        get() = prefs.getString(KEY_BACKEND_URL, DEFAULT_BACKEND_URL) ?: DEFAULT_BACKEND_URL
        set(value) = prefs.edit().putString(KEY_BACKEND_URL, value.trim()).apply()

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    fun updateAdminClient(client: AdminClient?) {
        this.adminClient = client
    }

    fun startSync(user: GoogleUserProfile) {
        this.currentUser = user
        syncJob?.cancel()
        syncJob = scope.launch {
            Log.i(TAG, "Starting Cloud Sync loop for user ${user.email} (${user.uid})")
            _state.value = _state.value.copy(status = CloudSyncStatus.CONNECTING)

            while (isActive) {
                try {
                    performSync(user)
                    delay(HEARTBEAT_INTERVAL_MS)
                } catch (e: Exception) {
                    Log.w(TAG, "Cloud sync cycle encountered error: ${e.message}")
                    _state.value = _state.value.copy(
                        status = CloudSyncStatus.OFFLINE,
                        errorMessage = e.message
                    )
                    delay(RETRY_INTERVAL_MS)
                }
            }
        }
    }

    fun stopSync() {
        syncJob?.cancel()
        syncJob = null
        this.currentUser = null
        _state.value = CloudSyncSnapshot(status = CloudSyncStatus.DISABLED)
        Log.i(TAG, "Cloud Sync stopped")
    }

    private suspend fun performSync(user: GoogleUserProfile) {
        val wifiIp = getLocalWifiIp() ?: "127.0.0.1"
        val serverSpki = getLocalServerSpki()

        val myDevice = CloudDevice(
            deviceId = deviceId,
            userId = user.uid,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
            platform = "android",
            spkiSha256 = serverSpki,
            ip = wifiIp,
            port = 27183,
            presence = "online",
            lastHeartbeatMs = System.currentTimeMillis()
        )

        // 1. Publish our presence & endpoints
        publishDevice(myDevice)

        // 2. Fetch peer devices under same user ID
        val peers = fetchPeerDevices(user.uid)

        // 3. Auto-authorize any Mac peer's SPKI key in scrcpy daemon
        val client = adminClient
        var authorizedCount = 0
        if (client != null) {
            for (peer in peers) {
                if (peer.platform == "macos" && peer.spkiSha256.length == 64) {
                    try {
                        val ok = client.authorizeClient(peer.spkiSha256, peer.deviceName)
                        if (ok) {
                            authorizedCount++
                            Log.i(TAG, "Cloud Sync authorized peer Mac: ${peer.deviceName} (${peer.spkiSha256.take(8)}...)")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to authorize peer ${peer.deviceName}: ${e.message}")
                    }
                }
            }
        }

        _state.value = CloudSyncSnapshot(
            status = CloudSyncStatus.SYNCED,
            lastSyncTimeMs = System.currentTimeMillis(),
            syncedDevicesCount = peers.size,
            peerDevices = peers,
            errorMessage = null
        )
    }

    private fun publishDevice(device: CloudDevice) {
        if (backendUrl.isEmpty() || backendUrl.startsWith("mock://") || backendUrl == DEFAULT_BACKEND_URL) {
            // In dev / mock mode, store locally in shared preferences cache for offline testing
            saveMockDevice(device)
            return
        }

        val json = JSONObject().apply {
            put("device_id", device.deviceId)
            put("user_id", device.userId)
            put("device_name", device.deviceName)
            put("platform", device.platform)
            put("spki_sha256", device.spkiSha256)
            put("ip", device.ip)
            put("port", device.port)
            put("presence", device.presence)
            put("last_heartbeat_ms", device.lastHeartbeatMs)
        }

        val endpoint = "$backendUrl/rest/v1/devices"
        val url = URL(endpoint)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5000
            readTimeout = 5000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Prefer", "resolution=merge-duplicates")
            if (apiKey.isNotEmpty()) {
                setRequestProperty("apikey", apiKey)
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
        }

        conn.outputStream.use { os ->
            os.write(json.toString().toByteArray(Charsets.UTF_8))
        }

        val code = conn.responseCode
        if (code !in 200..299) {
            throw java.io.IOException("Device registration HTTP $code: ${conn.responseMessage}")
        }
    }

    private fun fetchPeerDevices(userId: String): List<CloudDevice> {
        if (backendUrl.isEmpty() || backendUrl.startsWith("mock://") || backendUrl == DEFAULT_BACKEND_URL) {
            return loadMockPeerDevices(userId)
        }

        val endpoint = "$backendUrl/rest/v1/devices?user_id=eq.$userId&device_id=neq.$deviceId"
        val url = URL(endpoint)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
            if (apiKey.isNotEmpty()) {
                setRequestProperty("apikey", apiKey)
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
        }

        val code = conn.responseCode
        if (code !in 200..299) {
            throw java.io.IOException("Fetch peer devices HTTP $code")
        }

        val response = conn.inputStream.use { stream ->
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
        }

        val array = JSONArray(response)
        val result = mutableListOf<CloudDevice>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            result.add(
                CloudDevice(
                    deviceId = obj.optString("device_id"),
                    userId = obj.optString("user_id"),
                    deviceName = obj.optString("device_name", "Unknown Device"),
                    platform = obj.optString("platform", "unknown"),
                    spkiSha256 = obj.optString("spki_sha256", ""),
                    ip = obj.optString("ip", ""),
                    port = obj.optInt("port", 27183),
                    presence = obj.optString("presence", "online"),
                    lastHeartbeatMs = obj.optLong("last_heartbeat_ms", System.currentTimeMillis())
                )
            )
        }
        return result
    }

    private fun saveMockDevice(device: CloudDevice) {
        val mockJson = JSONObject().apply {
            put("device_id", device.deviceId)
            put("user_id", device.userId)
            put("device_name", device.deviceName)
            put("platform", device.platform)
            put("spki_sha256", device.spkiSha256)
            put("ip", device.ip)
            put("port", device.port)
            put("presence", device.presence)
            put("last_heartbeat_ms", device.lastHeartbeatMs)
        }
        prefs.edit().putString("mock_device_${device.deviceId}", mockJson.toString()).apply()
    }

    private fun loadMockPeerDevices(userId: String): List<CloudDevice> {
        val peers = mutableListOf<CloudDevice>()
        // Check for any paired client in /data/local/tmp/scrcpy-tls/clients.txt as mock peer
        try {
            val clientsFile = File("/data/local/tmp/scrcpy-tls/clients.txt")
            if (clientsFile.isFile) {
                clientsFile.forEachLine { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                        val parts = trimmed.split("\\s+".toRegex(), limit = 2)
                        if (parts[0].length == 64) {
                            peers.add(
                                CloudDevice(
                                    deviceId = "mac-${parts[0].take(8)}",
                                    userId = userId,
                                    deviceName = if (parts.size > 1) parts[1] else "Paired Mac",
                                    platform = "macos",
                                    spkiSha256 = parts[0],
                                    ip = "127.0.0.1",
                                    port = 0,
                                    presence = "online",
                                    lastHeartbeatMs = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return peers
    }

    private fun getOrCreateDeviceId(): String {
        var id = prefs.getString(KEY_DEVICE_ID, null)
        if (id == null) {
            id = "android-" + UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, id).apply()
        }
        return id
    }

    private fun getLocalWifiIp(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.name.contains("wlan") || iface.name.contains("p2p")) {
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                            return addr.hostAddress
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    private fun getLocalServerSpki(): String {
        return prefs.getString(KEY_SERVER_SPKI, "") ?: ""
    }

    companion object {
        private const val TAG = "MirrorGuardCloud"
        private const val PREFS_NAME = "mirrorguard_cloud_sync"
        private const val KEY_BACKEND_URL = "cloud_backend_url"
        private const val KEY_API_KEY = "cloud_api_key"
        private const val KEY_DEVICE_ID = "cloud_device_id"
        private const val KEY_SERVER_SPKI = "server_spki_sha256"

        const val DEFAULT_BACKEND_URL = "mock://mirrorguard-cloud.local"
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val RETRY_INTERVAL_MS = 10_000L
    }
}
