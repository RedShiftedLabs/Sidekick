package com.genymobile.scrcpy.companion.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import com.genymobile.scrcpy.companion.auth.GoogleUserProfile
import com.genymobile.scrcpy.companion.data.AdminClient
import com.genymobile.scrcpy.companion.webrtc.WebRtcBridgeServer
import com.genymobile.scrcpy.companion.webrtc.WebRtcCandidate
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
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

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
    private var signalingJob: Job? = null
    private val localCandidates = CopyOnWriteArrayList<WebRtcCandidate>()
    private val handledCandidateKeys = ConcurrentHashMap.newKeySet<String>()
    private var adminClient: AdminClient? = null
    private var webRtcBridgeServer: WebRtcBridgeServer? = null
    private var currentUser: GoogleUserProfile? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    var backendUrl: String
        get() = prefs.getString(KEY_BACKEND_URL, DEFAULT_BACKEND_URL) ?: DEFAULT_BACKEND_URL
        set(value) = prefs.edit().putString(KEY_BACKEND_URL, value.trim()).apply()

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    fun updateAdminClient(client: AdminClient?) {
        this.adminClient = client
    }

    fun setWebRtcBridgeServer(server: WebRtcBridgeServer?) {
        this.webRtcBridgeServer = server
    }

    fun startSync(user: GoogleUserProfile) {
        this.currentUser = user
        syncJob?.cancel()
        signalingJob?.cancel()
        unregisterNetworkCallback()
        registerNetworkCallback(user)

        signalingJob = scope.launch(Dispatchers.IO) {
            Log.i(TAG, "Starting WebRTC signaling poll loop (1s cadence) for user ${user.uid}")
            while (isActive) {
                try {
                    pollWebRtcSignaling(user)
                } catch (e: Exception) {
                    Log.d(TAG, "WebRTC signaling loop tick: ${e.message}")
                }
                delay(1000L)
            }
        }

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
        signalingJob?.cancel()
        signalingJob = null
        localCandidates.clear()
        handledCandidateKeys.clear()
        unregisterNetworkCallback()
        this.currentUser = null
        _state.value = CloudSyncSnapshot(status = CloudSyncStatus.DISABLED)
        Log.i(TAG, "Cloud Sync stopped")
    }

    private fun registerNetworkCallback(user: GoogleUserProfile) {
        val cm = connectivityManager ?: return
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.d(TAG, "Network became available, triggering sync cycle")
                    scope.launch {
                        try {
                            performSync(user)
                        } catch (e: Exception) {
                            Log.w(TAG, "Network trigger sync error: ${e.message}")
                        }
                    }
                }

                override fun onLost(network: Network) {
                    Log.d(TAG, "Network lost, updating CloudSync status to OFFLINE")
                    _state.value = _state.value.copy(
                        status = CloudSyncStatus.OFFLINE,
                        errorMessage = "Network disconnected"
                    )
                }
            }
            cm.registerNetworkCallback(request, callback)
            this.networkCallback = callback
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        try {
            connectivityManager?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {}
        this.networkCallback = null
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

        // 4. Poll for incoming Tier 3 WebRTC DataChannel signaling requests
        pollWebRtcSignaling(user)

        _state.value = CloudSyncSnapshot(
            status = CloudSyncStatus.SYNCED,
            lastSyncTimeMs = System.currentTimeMillis(),
            syncedDevicesCount = peers.size,
            peerDevices = peers,
            errorMessage = null
        )
    }

    fun publishWebRtcAnswer(answerSdp: String) {
        val user = currentUser ?: return
        val roomId = "user-" + user.uid
        val endpoint = "$backendUrl/relay/$roomId/signaling/answer.json"
        scope.launch(Dispatchers.IO) {
            try {
                if (backendUrl.startsWith("mock://") || backendUrl == DEFAULT_BACKEND_URL) {
                    saveMockSignal("answer", answerSdp)
                    runCatching {
                        val tmpDir = File(System.getProperty("java.io.tmpdir", "/tmp"), "sidekick_signaling")
                        tmpDir.mkdirs()
                        val ansFile = File(tmpDir, "${roomId}_answer.json")
                        val json = JSONObject().apply {
                            put("sdp", answerSdp)
                            put("type", "answer")
                            put("peerId", deviceId)
                            put("timestamp", System.currentTimeMillis())
                        }
                        ansFile.writeText(json.toString())
                    }
                    return@launch
                }
                val url = URL(endpoint)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 5000
                    readTimeout = 5000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val json = JSONObject().apply {
                    put("sdp", answerSdp)
                    put("type", "answer")
                    put("peerId", deviceId)
                    put("timestamp", System.currentTimeMillis())
                }
                conn.outputStream.use { os ->
                    os.write(json.toString().toByteArray(Charsets.UTF_8))
                }
                conn.responseCode
                Log.i(TAG, "Published WebRTC SDP answer to CloudSync signaling relay")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to publish WebRTC answer: ${e.message}")
            }
        }
    }

    fun publishWebRtcCandidate(candidate: WebRtcCandidate) {
        val user = currentUser ?: return
        val roomId = "user-" + user.uid
        val endpoint = "$backendUrl/relay/$roomId/signaling/candidates/${deviceId}.json"
        localCandidates.add(candidate)
        scope.launch(Dispatchers.IO) {
            try {
                if (backendUrl.startsWith("mock://") || backendUrl == DEFAULT_BACKEND_URL) {
                    saveMockSignal("candidate", candidate.sdp)
                    // Also mirror to shared tmp directory if accessible
                    runCatching {
                        val tmpDir = File(System.getProperty("java.io.tmpdir", "/tmp"), "sidekick_signaling")
                        tmpDir.mkdirs()
                        val candFile = File(tmpDir, "${roomId}_candidates_android.json")
                        val candArray = JSONArray()
                        for (c in localCandidates) {
                            candArray.put(JSONObject().apply {
                                put("sdp", c.sdp)
                                put("sdpMid", c.sdpMid)
                                put("sdpMLineIndex", c.sdpMLineIndex)
                            })
                        }
                        candFile.writeText(JSONObject().apply {
                            put("candidates", candArray)
                        }.toString())
                    }
                    return@launch
                }
                val url = URL(endpoint)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 5000
                    readTimeout = 5000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val candArray = JSONArray()
                for (c in localCandidates) {
                    candArray.put(JSONObject().apply {
                        put("sdpMid", c.sdpMid)
                        put("sdpMLineIndex", c.sdpMLineIndex)
                        put("sdp", c.sdp)
                    })
                }
                val json = JSONObject().apply {
                    put("peerId", deviceId)
                    put("candidates", candArray)
                }
                conn.outputStream.use { os ->
                    os.write(json.toString().toByteArray(Charsets.UTF_8))
                }
                conn.responseCode
            } catch (e: Exception) {
                Log.w(TAG, "Failed to publish WebRTC candidate: ${e.message}")
            }
        }
    }

    private fun pollWebRtcSignaling(user: GoogleUserProfile) {
        val bridge = webRtcBridgeServer ?: return
        val roomId = "user-" + user.uid

        if (backendUrl.startsWith("mock://") || backendUrl == DEFAULT_BACKEND_URL) {
            val mockOffer = prefs.getString("mock_webrtc_offer", null)
            if (!mockOffer.isNullOrEmpty()) {
                prefs.edit().remove("mock_webrtc_offer").apply()
                Log.i(TAG, "Discovered mock WebRTC SDP offer, feeding to bridge...")
                bridge.handleOffer(mockOffer)
            } else {
                runCatching {
                    val tmpDir = File(System.getProperty("java.io.tmpdir", "/tmp"), "sidekick_signaling")
                    val offerFile = File(tmpDir, "${roomId}_offer.json")
                    if (offerFile.exists()) {
                        val obj = JSONObject(offerFile.readText())
                        val sdp = obj.optString("sdp")
                        val ts = obj.optLong("timestamp")
                        val lastHandled = prefs.getLong("last_handled_offer_ts", 0L)
                        if (sdp.isNotEmpty() && ts > lastHandled) {
                            prefs.edit().putLong("last_handled_offer_ts", ts).apply()
                            Log.i(TAG, "Discovered IPC mock WebRTC SDP offer, feeding to bridge...")
                            bridge.handleOffer(sdp)
                        }
                    }
                    val candMacFile = File(tmpDir, "${roomId}_candidates_macos.json")
                    if (candMacFile.exists()) {
                        val cJson = JSONObject(candMacFile.readText())
                        val cArr = cJson.optJSONArray("candidates")
                        if (cArr != null) {
                            for (i in 0 until cArr.length()) {
                                val c = cArr.getJSONObject(i)
                                val sdp = c.optString("sdp")
                                val mid = c.optString("sdpMid", "0")
                                val mLine = c.optInt("sdpMLineIndex", 0)
                                if (sdp.isNotEmpty() && handledCandidateKeys.add(sdp)) {
                                    bridge.addRemoteCandidate(WebRtcCandidate(mid, mLine, sdp))
                                }
                            }
                        }
                    }
                }
            }
            return
        }

        try {
            // 1. Poll incoming SDP offer
            val endpoint = "$backendUrl/relay/$roomId/signaling/offer.json"
            val url = URL(endpoint)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3000
                readTimeout = 3000
            }
            val code = conn.responseCode
            if (code in 200..299) {
                val resp = conn.inputStream.use {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
                }
                if (resp.trim().isNotEmpty() && resp.trim() != "null") {
                    val obj = JSONObject(resp)
                    val sdp = obj.optString("sdp")
                    val type = obj.optString("type")
                    val timestamp = obj.optLong("timestamp")
                    val lastHandled = prefs.getLong("last_handled_offer_ts", 0L)

                    if (type == "offer" && sdp.isNotEmpty() && timestamp > lastHandled) {
                        prefs.edit().putLong("last_handled_offer_ts", timestamp).apply()
                        Log.i(TAG, "Discovered new WebRTC SDP offer from peer via CloudSync ($timestamp)")
                        bridge.handleOffer(sdp)
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "WebRTC signaling offer poll: ${e.message}")
        }

        try {
            // 2. Poll remote ICE candidates from macOS peer
            val candEndpoint = "$backendUrl/relay/$roomId/signaling/candidates/macos.json"
            val candUrl = URL(candEndpoint)
            val candConn = (candUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3000
                readTimeout = 3000
            }
            if (candConn.responseCode in 200..299) {
                val resp = candConn.inputStream.use {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
                }
                if (resp.trim().isNotEmpty() && resp.trim() != "null") {
                    val root = JSONObject(resp)
                    val candsArray = root.optJSONArray("candidates")
                    if (candsArray != null) {
                        for (i in 0 until candsArray.length()) {
                            val cObj = candsArray.getJSONObject(i)
                            val sdp = cObj.optString("sdp")
                            val mid = cObj.optString("sdpMid", "0")
                            val mLine = cObj.optInt("sdpMLineIndex", 0)
                            if (sdp.isNotEmpty() && handledCandidateKeys.add(sdp)) {
                                bridge.addRemoteCandidate(WebRtcCandidate(mid, mLine, sdp))
                            }
                        }
                    } else if (root.has("sdp")) {
                        val sdp = root.optString("sdp")
                        val mid = root.optString("sdpMid", "0")
                        val mLine = root.optInt("sdpMLineIndex", 0)
                        if (sdp.isNotEmpty() && handledCandidateKeys.add(sdp)) {
                            bridge.addRemoteCandidate(WebRtcCandidate(mid, mLine, sdp))
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // normal when candidates are not yet posted
        }
    }

    private fun saveMockSignal(key: String, value: String) {
        prefs.edit().putString("mock_webrtc_$key", value).apply()
    }

    private fun publishDevice(device: CloudDevice) {
        if (backendUrl.contains(".firebaseio.com")) {
            val roomId = "user-" + device.userId
            val endpoint = "$backendUrl/relay/$roomId/devices/${device.deviceId}.json"
            val url = URL(endpoint)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                connectTimeout = 5000
                readTimeout = 5000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val json = JSONObject().apply {
                put("deviceId", device.deviceId)
                put("device_id", device.deviceId)
                put("userId", device.userId)
                put("user_id", device.userId)
                put("deviceName", device.deviceName)
                put("device_name", device.deviceName)
                put("platform", device.platform)
                put("spkiSha256", device.spkiSha256)
                put("spki_sha256", device.spkiSha256)
                put("ip", device.ip)
                put("port", device.port)
                put("presence", device.presence)
                put("lastHeartbeatMs", device.lastHeartbeatMs)
                put("last_heartbeat_ms", device.lastHeartbeatMs)
            }
            conn.outputStream.use { os ->
                os.write(json.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw java.io.IOException("Firebase device publish HTTP $code: ${conn.responseMessage}")
            }
            return
        }

        if (backendUrl.isEmpty() || backendUrl.startsWith("mock://") || backendUrl == DEFAULT_BACKEND_URL) {
            // In dev / mock mode, store locally in shared preferences cache for offline testing
            saveMockDevice(device)
            return
        }

        val json = JSONObject().apply {
            put("deviceId", device.deviceId)
            put("device_id", device.deviceId)
            put("userId", device.userId)
            put("user_id", device.userId)
            put("deviceName", device.deviceName)
            put("device_name", device.deviceName)
            put("platform", device.platform)
            put("spkiSha256", device.spkiSha256)
            put("spki_sha256", device.spkiSha256)
            put("ip", device.ip)
            put("port", device.port)
            put("presence", device.presence)
            put("lastHeartbeatMs", device.lastHeartbeatMs)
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
        if (backendUrl.contains(".firebaseio.com")) {
            val roomId = "user-" + userId
            val endpoint = "$backendUrl/relay/$roomId/devices.json"
            val url = URL(endpoint)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw java.io.IOException("Firebase fetch peers HTTP $code")
            }
            val response = conn.inputStream.use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
            }
            if (response.trim().isEmpty() || response.trim() == "null") {
                return emptyList()
            }
            val obj = JSONObject(response)
            val result = mutableListOf<CloudDevice>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == deviceId) continue
                val item = obj.optJSONObject(key) ?: continue
                result.add(
                    CloudDevice(
                        deviceId = item.optString("deviceId").ifEmpty { item.optString("device_id", key) },
                        userId = item.optString("userId").ifEmpty { item.optString("user_id", userId) },
                        deviceName = item.optString("deviceName").ifEmpty { item.optString("device_name", "Unknown Device") },
                        platform = item.optString("platform", "unknown"),
                        spkiSha256 = item.optString("spkiSha256").ifEmpty { item.optString("spki_sha256", "") },
                        ip = item.optString("ip", ""),
                        port = if (item.has("port")) item.optInt("port", 27183) else 27183,
                        presence = item.optString("presence", "online"),
                        lastHeartbeatMs = if (item.has("lastHeartbeatMs")) item.optLong("lastHeartbeatMs") else item.optLong("last_heartbeat_ms", System.currentTimeMillis())
                    )
                )
            }
            return result
        }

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
                    deviceId = obj.optString("deviceId").ifEmpty { obj.optString("device_id") },
                    userId = obj.optString("userId").ifEmpty { obj.optString("user_id") },
                    deviceName = obj.optString("deviceName").ifEmpty { obj.optString("device_name", "Unknown Device") },
                    platform = obj.optString("platform", "unknown"),
                    spkiSha256 = obj.optString("spkiSha256").ifEmpty { obj.optString("spki_sha256", "") },
                    ip = obj.optString("ip", ""),
                    port = if (obj.has("port")) obj.optInt("port", 27183) else 27183,
                    presence = obj.optString("presence", "online"),
                    lastHeartbeatMs = if (obj.has("lastHeartbeatMs")) obj.optLong("lastHeartbeatMs") else obj.optLong("last_heartbeat_ms", System.currentTimeMillis())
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
        var spki = prefs.getString(KEY_SERVER_SPKI, "") ?: ""
        if (spki.length == 64) return spki

        // Check if loopback daemon reports serverSpki
        try {
            val status = adminClient?.fetchStatus()
            if (status != null && status.serverSpki.length == 64) {
                spki = status.serverSpki
                prefs.edit().putString(KEY_SERVER_SPKI, spki).apply()
                return spki
            }
        } catch (_: Exception) {}

        // Fallback: check /data/local/tmp/scrcpy-tls/server.spki
        try {
            val spkiFile = File("/data/local/tmp/scrcpy-tls/server.spki")
            if (spkiFile.isFile) {
                val text = spkiFile.readText().trim()
                if (text.length == 64) {
                    spki = text
                    prefs.edit().putString(KEY_SERVER_SPKI, spki).apply()
                    return spki
                }
            }
        } catch (_: Exception) {}

        return spki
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
