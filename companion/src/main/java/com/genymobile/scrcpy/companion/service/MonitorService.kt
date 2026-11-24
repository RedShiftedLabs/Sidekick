package com.genymobile.scrcpy.companion.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.genymobile.scrcpy.companion.MainActivity
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.cloud.CloudSyncManager
import com.genymobile.scrcpy.companion.data.ActiveSession
import com.genymobile.scrcpy.companion.data.AdminClient
import com.genymobile.scrcpy.companion.data.AdminConfigStore
import com.genymobile.scrcpy.companion.data.AuditEntry
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.data.DaemonStatus
import com.genymobile.scrcpy.companion.data.MonitorStateBus
import com.genymobile.scrcpy.companion.data.P2pUiState
import com.genymobile.scrcpy.companion.data.PushEvent
import com.genymobile.scrcpy.companion.engine.localadb.LocalAdbManager
import com.genymobile.scrcpy.companion.engine.shizuku.ShizukuManager
import com.genymobile.scrcpy.companion.p2p.BleCommandProcessor
import com.genymobile.scrcpy.companion.p2p.BleGattP2pServer
import com.genymobile.scrcpy.companion.p2p.BleP2pCrypto
import com.genymobile.scrcpy.companion.p2p.WifiP2pGroupController
import com.genymobile.scrcpy.companion.tile.ArmTileService
import com.genymobile.scrcpy.companion.webrtc.WebRtcBridgeServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Internal (non-exported) foreground monitor service.
 *
 * Maintains a single low-overhead loopback SUBSCRIBE stream to the local scrcpy TLS daemon:
 *  - Promotes a persistent, ongoing notification with a one-tap Kill Switch whenever a mirroring
 *    session is active.
 *  - Raises an immediate Security Alert notification when an unpaired/rogue attempt is blocked.
 *  - Keeps the Quick Settings Armed/Kill Switch tile synchronized in real time.
 */
class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSocket = AtomicReference<Socket?>(null)
    private val p2pSyncMutex = Mutex()
    private var monitorJob: Job? = null
    private var btReceiverRegistered = false

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_ON ||
                state == BluetoothAdapter.STATE_OFF ||
                state == BluetoothAdapter.STATE_TURNING_OFF
            ) {
                scope.launch {
                    if (state != BluetoothAdapter.STATE_ON) {
                        bleServer.stop()
                    }
                    syncBleP2pPosture(MonitorStateBus.snapshot.value.status)
                }
            }
        }
    }

    private lateinit var configStore: AdminConfigStore
    private lateinit var p2pController: WifiP2pGroupController
    private lateinit var bleProcessor: BleCommandProcessor
    private lateinit var bleServer: BleGattP2pServer
    private lateinit var localAdbManager: LocalAdbManager
    private lateinit var shizukuManager: ShizukuManager
    private lateinit var webRtcServer: WebRtcBridgeServer
    private var cloudSyncManager: CloudSyncManager? = null

    @Volatile
    private var hadActiveSession = false

    @Volatile
    private var bleAdvertising = false

    @Volatile
    private var bleStatusDetail: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        configStore = AdminConfigStore(this)
        localAdbManager = LocalAdbManager(this)
        shizukuManager = ShizukuManager(this)
        p2pController = WifiP2pGroupController(this, scope) { groupSnap ->
            publishP2pUiState(groupSnap)
        }
        bleProcessor = BleCommandProcessor(
            keyProvider = { BleP2pCrypto.parseHexKey(configStore.load().bleKey) },
            counterLoad = { configStore.loadBleCounter() },
            counterSave = { configStore.saveBleCounter(it) },
        )
        bleServer = BleGattP2pServer(
            context = this,
            scope = scope,
            processor = bleProcessor,
            keyProvider = { BleP2pCrypto.parseHexKey(configStore.load().bleKey) },
            isDaemonArmed = { MonitorStateBus.snapshot.value.status?.armed == true },
            hasActiveTlsSession = { MonitorStateBus.snapshot.value.status?.activeSession != null },
            tlsPortProvider = { MonitorStateBus.snapshot.value.status?.tlsPort ?: 27183 },
            p2pController = p2pController,
            onAuthFailureAlert = { reason -> postBleSecurityAlert(reason) },
            onAdvertiserStateChanged = { adv, detail ->
                bleAdvertising = adv
                bleStatusDetail = detail
                publishP2pUiState(p2pController.currentSnapshot)
            },
        )
        val cloudManager = CloudSyncManager(this, scope)
        this.cloudSyncManager = cloudManager
        webRtcServer = WebRtcBridgeServer(
            context = this,
            scope = scope,
            targetPortProvider = { MonitorStateBus.snapshot.value.status?.tlsPort ?: 27183 },
            onLocalCandidate = { cand ->
                cloudManager.publishWebRtcCandidate(cand)
            },
            onAnswerGenerated = { answerSdp ->
                cloudManager.publishWebRtcAnswer(answerSdp)
            },
        )
        cloudManager.setWebRtcBridgeServer(webRtcServer)
        webRtcServer.start()

        runCatching {
            ContextCompat.registerReceiver(
                this,
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            btReceiverRegistered = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground(MonitorStateBus.snapshot.value.status)

        when (intent?.action) {
            ACTION_KILL_AND_DISARM -> {
                scope.launch {
                    bleServer.stop()
                    p2pController.stopGroup()
                    val cfg = configStore.load()
                    if (cfg.isConfigured) {
                        runCatching {
                            val updated = AdminClient(cfg).setArmed(false)
                            MonitorStateBus.update {
                                it.copy(connectionState = ConnectionState.ONLINE, status = updated, lastError = null)
                            }
                            updateNotifications(updated)
                            requestTileRefresh()
                        }
                    }
                }
            }
            ACTION_STOP_P2P -> {
                scope.launch {
                    p2pController.stopGroup()
                }
            }
            ACTION_REFRESH_P2P -> {
                scope.launch {
                    syncBleP2pPosture(MonitorStateBus.snapshot.value.status)
                }
            }
            ACTION_RELOAD_CONFIG -> {
                bleProcessor.reloadCounter()
                bleServer.stop()
                restartMonitorLoop()
            }
            ACTION_REVIVE_DAEMON -> {
                scope.launch {
                    Log.i(TAG, "Explicit daemon resurrection requested via intent")
                    val res = if (shizukuManager.isRunning() && shizukuManager.hasPermission()) {
                        shizukuManager.spawnDaemon()
                    } else {
                        localAdbManager.spawnDaemon()
                    }
                    Log.i(TAG, "Resurrection result: $res")
                }
            }
            else -> {
                if (monitorJob == null || monitorJob?.isActive != true) {
                    restartMonitorLoop()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (btReceiverRegistered) {
            runCatching { unregisterReceiver(bluetoothStateReceiver) }
            btReceiverRegistered = false
        }
        webRtcServer.stop()
        cloudSyncManager?.stopSync()
        bleServer.stop()
        p2pController.close()
        closeActiveSocket()
        scope.cancel()
        super.onDestroy()
    }

    private fun closeActiveSocket() {
        activeSocket.getAndSet(null)?.let { sock ->
            runCatching { sock.close() }
        }
    }

    private fun restartMonitorLoop() {
        monitorJob?.cancel()
        closeActiveSocket()

        monitorJob = scope.launch {
            var backoffMs = 1500L
            while (isActive) {
                val cfg = AdminConfigStore(this@MonitorService).load()
                if (!cfg.isConfigured) {
                    MonitorStateBus.update {
                        it.copy(
                            connectionState = ConnectionState.UNLINKED,
                            adminPort = cfg.port,
                            status = null,
                            clients = emptyList(),
                            lastError = null,
                        )
                    }
                    updateNotifications(null)
                    requestTileRefresh()
                    delay(5000L)
                    continue
                }

                MonitorStateBus.update {
                    it.copy(
                        connectionState = if (it.status == null) ConnectionState.CONNECTING else it.connectionState,
                        adminPort = cfg.port,
                    )
                }

                val client = AdminClient(cfg)
                try {
                    // Initial full snapshot before subscribing to deltas
                    val status = client.fetchStatus()
                    if (status.activeSession == null && localAdbManager.needsServerSyncForUpdatedApp()) {
                        val upgraded = localAdbManager.upgradeDaemonIfServerChanged().getOrDefault(false)
                        if (upgraded) {
                            Log.i(TAG, "Daemon upgraded with latest bundled scrcpy-server.jar; reconnecting monitor...")
                            closeActiveSocket()
                            delay(800L)
                            continue
                        }
                    }
                    val clients = client.fetchClients()
                    val audit = client.fetchAudit(100)
                    backoffMs = 1500L

                    MonitorStateBus.update {
                        it.copy(
                            connectionState = ConnectionState.ONLINE,
                            adminPort = cfg.port,
                            status = status,
                            clients = clients,
                            auditEntries = audit,
                            lastError = null,
                            refreshing = false,
                        )
                    }
                    updateNotifications(status)
                    requestTileRefresh()
                    syncBleP2pPosture(status)

                    client.subscribe(
                        onSocketOpened = { sock -> activeSocket.set(sock) },
                        onEvent = { event -> handlePushEvent(client, event) },
                    )
                } catch (_: Exception) {
                    closeActiveSocket()
                    bleServer.stop()
                    p2pController.stopGroup()
                    MonitorStateBus.update {
                        it.copy(
                            connectionState = ConnectionState.OFFLINE,
                            status = null,
                            lastError = "Daemon unreachable on 127.0.0.1:${cfg.port}",
                            refreshing = false,
                        )
                    }
                    updateNotifications(null)
                    requestTileRefresh()
                    publishP2pUiState(p2pController.currentSnapshot)

                    // Autonomous resurrection: if daemon dropped, revive it via Local ADB or Shizuku
                    if (localAdbManager.isPaired()) {
                        Log.i("MonitorService", "Daemon offline; attempting autonomous resurrection via Local ADB...")
                        val res = localAdbManager.spawnDaemon()
                        Log.i("MonitorService", "Autonomous resurrection result: $res")
                    } else if (shizukuManager.isRunning() && shizukuManager.hasPermission()) {
                        Log.i("MonitorService", "Daemon offline; attempting autonomous resurrection via Shizuku...")
                        val res = shizukuManager.spawnDaemon()
                        Log.i("MonitorService", "Autonomous resurrection result: $res")
                    }

                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                }
            }
        }
    }

    private fun handlePushEvent(client: AdminClient, event: PushEvent) {
        when (event) {
            is PushEvent.StateUpdate -> {
                MonitorStateBus.update {
                    it.copy(
                        connectionState = ConnectionState.ONLINE,
                        status = event.status,
                        lastError = null,
                    )
                }
                updateNotifications(event.status)
                requestTileRefresh()
                scope.launch {
                    syncBleP2pPosture(event.status)
                }
                // Refresh paired client list if count changed
                val currentClientsCount = MonitorStateBus.snapshot.value.clients.size
                if (currentClientsCount != event.status.pairedCount) {
                    scope.launch {
                        runCatching { client.fetchClients() }.onSuccess { list ->
                            MonitorStateBus.update { it.copy(clients = list) }
                        }
                    }
                }
                if (event.status.activeSession == null && localAdbManager.needsServerSyncForUpdatedApp()) {
                    scope.launch {
                        val upgraded = localAdbManager.upgradeDaemonIfServerChanged().getOrDefault(false)
                        if (upgraded) {
                            Log.i(TAG, "Daemon upgraded after session end; restarting monitor...")
                            restartMonitorLoop()
                        }
                    }
                }
            }
            is PushEvent.AuditUpdate -> {
                MonitorStateBus.prependAudit(event.entry)
                if (event.entry.isSecurityAlert) {
                    postSecurityAlert(event.entry)
                }
            }
        }
    }

    private fun hasConnectedDevicePermission(): Boolean {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }
        return perms.any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensureForeground(status: DaemonStatus?) {
        val notification = buildMonitorNotification(status)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val baseType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            var desiredType = baseType
            if (hasConnectedDevicePermission()) {
                desiredType = desiredType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            try {
                startForeground(NOTIFICATION_ID_MONITOR, notification, desiredType)
            } catch (e: Exception) {
                // Catches both SecurityException and ForegroundServiceStartNotAllowedException
                Log.w(TAG, "startForeground(type=$desiredType) fallback to SPECIAL_USE: ${e.javaClass.simpleName}")
                try {
                    startForeground(NOTIFICATION_ID_MONITOR, notification, baseType)
                } catch (fallbackErr: Exception) {
                    Log.w(TAG, "startForeground(SPECIAL_USE) rejected: ${fallbackErr.javaClass.simpleName}")
                }
            }
        } else {
            runCatching { startForeground(NOTIFICATION_ID_MONITOR, notification) }
        }
    }

    private fun updateNotifications(status: DaemonStatus?) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID_MONITOR, buildMonitorNotification(status))

        val session = status?.activeSession
        if (session != null) {
            nm.notify(NOTIFICATION_ID_ACTIVE_SESSION, buildActiveSessionNotification(session))
        } else {
            nm.cancel(NOTIFICATION_ID_ACTIVE_SESSION)
        }
    }

    private fun buildMonitorNotification(status: DaemonStatus?): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val activeSession = status?.activeSession
        val (title, text, icon) = when {
            status == null -> Triple(
                getString(R.string.app_name),
                "Daemon offline or not linked",
                R.drawable.ic_shield_off,
            )
            activeSession != null -> Triple(
                "Mirroring active",
                "Connected to ${activeSession.label} (${activeSession.remoteIp})",
                R.drawable.ic_cast_connected,
            )
            status.armed -> Triple(
                "${getString(R.string.app_name)} armed",
                "Listening over pinned TLS 1.3 on port ${status.tlsPort}",
                R.drawable.ic_shield_lock,
            )
            else -> Triple(
                "${getString(R.string.app_name)} disarmed",
                "Kill switch engaged — all connections rejected",
                R.drawable.ic_shield_off,
            )
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(openIntent)

        if (status?.activeSession != null) {
            val killIntent = PendingIntent.getForegroundService(
                this,
                4,
                Intent(this, MonitorService::class.java).setAction(ACTION_KILL_AND_DISARM),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(R.drawable.ic_stop_circle, "Stop & disarm", killIntent)
        }

        return builder.build()
    }

    private fun buildActiveSessionNotification(session: ActiveSession): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val killIntent = PendingIntent.getForegroundService(
            this,
            2,
            Intent(this, MonitorService::class.java).setAction(ACTION_KILL_AND_DISARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val startedStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            .format(Date(session.startedAtMs))

        return NotificationCompat.Builder(this, CHANNEL_ACTIVE_SESSION)
            .setSmallIcon(R.drawable.ic_cast_connected)
            .setContentTitle("Active mirroring session")
            .setContentText("${session.label} (${session.remoteIp}) since $startedStr")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Client: ${session.label}\n" +
                        "Source IP: ${session.remoteIp}\n" +
                        "Key ID: ${session.fingerprintPrefix}\n" +
                        "Started: $startedStr",
                ),
            )
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stop_circle, "Stop & disarm", killIntent)
            .build()
    }

    private fun postSecurityAlert(entry: AuditEntry) {
        val nm = getSystemService(NotificationManager::class.java)
        val openIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            .format(Date(entry.timestampMs))
        val title = when (entry.type) {
            "REJECTED_UNPAIRED" -> "Blocked unpaired connection attempt"
            "REJECTED_RATE_LIMIT" -> "Rate-limited repeated attempts"
            "REJECTED_ROLE" -> "Blocked invalid stream role"
            "ADMIN_AUTH_FAILED" -> "Blocked local admin auth attempt"
            else -> "Blocked connection attempt"
        }
        val body = "${entry.ip} at $timeStr" +
            if (entry.fingerprintPrefix.isNotEmpty()) " (key ${entry.fingerprintPrefix})" else ""

        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(openIntent)
            .build()

        nm.notify(NOTIFICATION_ID_ALERT_BASE + (entry.id % 20).toInt(), notification)
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ACTIVE_SESSION,
                getString(R.string.channel_session_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = getString(R.string.channel_session_desc)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_MONITOR,
                getString(R.string.channel_monitor_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.channel_monitor_desc)
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALERTS,
                getString(R.string.channel_alerts_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = getString(R.string.channel_alerts_desc)
            },
        )
    }

    private suspend fun syncBleP2pPosture(status: DaemonStatus?) = p2pSyncMutex.withLock {
        val cfg = configStore.load()
        val activeNow = status?.activeSession != null

        if (activeNow) {
            val wasAlreadyActive = hadActiveSession
            hadActiveSession = true
            p2pController.onTlsSessionStarted()

            // When a streaming session begins or is active, automatically enforce 5 GHz posture
            if (!wasAlreadyActive) {
                scope.launch {
                    Log.i(TAG, "Streaming session active: automatically enforcing 5 GHz posture via Shizuku...")
                    if (shizukuManager.isRunning() && shizukuManager.hasPermission()) {
                        val r = shizukuManager.enforce5GHzStreamingPosture()
                        Log.i(TAG, "Shizuku 5GHz result: $r")
                    } else if (localAdbManager.isPaired()) {
                        val r = localAdbManager.enforce5GHzStreamingPosture()
                        Log.i(TAG, "Local ADB 5GHz result: $r")
                    }
                }
            }
        } else if (hadActiveSession) {
            hadActiveSession = false
            // Tear down short-lived P2P group immediately when the mTLS session ends
            if (p2pController.currentSnapshot.active) {
                p2pController.stopGroup()
            }
            // Restore client Wi-Fi posture so device reconnects to campus WLAN
            scope.launch {
                Log.i(TAG, "Streaming session ended: restoring client Wi-Fi posture...")
                if (shizukuManager.isRunning() && shizukuManager.hasPermission()) {
                    shizukuManager.restoreWifiClientPosture()
                } else if (localAdbManager.isPaired()) {
                    localAdbManager.restoreWifiClientPosture()
                }
            }
        }

        val shouldAdvertise = status != null && status.armed && cfg.hasBleKey && cfg.p2pEnabled
        if (!shouldAdvertise) {
            bleServer.stop()
            if (status == null || !status.armed || !cfg.p2pEnabled) {
                if (p2pController.currentSnapshot.active) {
                    p2pController.stopGroup()
                }
            }
        } else {
            bleServer.start()
        }
        publishP2pUiState(p2pController.currentSnapshot)
    }

    private fun publishP2pUiState(group: WifiP2pGroupController.GroupSnapshot) {
        val cfg = configStore.load()
        val detail = group.lastError ?: bleStatusDetail
        MonitorStateBus.update { snap ->
            snap.copy(
                p2p = P2pUiState(
                    paired = cfg.hasBleKey,
                    enabled = cfg.p2pEnabled,
                    permissionsGranted = bleServer.hasRequiredPermissions(),
                    advertising = bleAdvertising,
                    groupActive = group.active,
                    ownerIp = group.ownerIp,
                    band = group.band,
                    statusDetail = detail,
                ),
            )
        }
    }

    private fun postBleSecurityAlert(reason: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val openIntent = PendingIntent.getActivity(
            this,
            5,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle("Blocked rogue BLE P2P wake attempt")
            .setContentText("$reason at $timeStr")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(openIntent)
            .build()
        nm.notify(NOTIFICATION_ID_ALERT_BASE + 25, notification)
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, ArmTileService::class.java),
            )
        }
    }

    companion object {
        private const val TAG = "MirrorGuardMonitor"
        const val ACTION_START = "com.genymobile.scrcpy.companion.action.START"
        const val ACTION_RELOAD_CONFIG = "com.genymobile.scrcpy.companion.action.RELOAD_CONFIG"
        const val ACTION_KILL_AND_DISARM = "com.genymobile.scrcpy.companion.action.KILL_AND_DISARM"
        const val ACTION_STOP_P2P = "com.genymobile.scrcpy.companion.action.STOP_P2P"
        const val ACTION_REFRESH_P2P = "com.genymobile.scrcpy.companion.action.REFRESH_P2P"
        const val ACTION_REVIVE_DAEMON = "com.genymobile.scrcpy.companion.action.REVIVE_DAEMON"

        private const val CHANNEL_ACTIVE_SESSION = "active_session"
        private const val CHANNEL_MONITOR = "daemon_monitor"
        private const val CHANNEL_ALERTS = "security_alerts"

        private const val NOTIFICATION_ID_MONITOR = 1001
        private const val NOTIFICATION_ID_ACTIVE_SESSION = 1002
        private const val NOTIFICATION_ID_ALERT_BASE = 2000

        fun start(context: Context, action: String = ACTION_START) {
            val intent = Intent(context, MonitorService::class.java).setAction(action)
            context.startForegroundService(intent)
        }
    }
}
