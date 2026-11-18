package com.genymobile.scrcpy.companion.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import com.genymobile.scrcpy.companion.MainActivity
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.data.ActiveSession
import com.genymobile.scrcpy.companion.data.AdminClient
import com.genymobile.scrcpy.companion.data.AdminConfigStore
import com.genymobile.scrcpy.companion.data.AuditEntry
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.data.DaemonStatus
import com.genymobile.scrcpy.companion.data.MonitorStateBus
import com.genymobile.scrcpy.companion.data.PushEvent
import com.genymobile.scrcpy.companion.tile.ArmTileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    private var monitorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground(MonitorStateBus.snapshot.value.status)

        when (intent?.action) {
            ACTION_KILL_AND_DISARM -> {
                scope.launch {
                    val cfg = AdminConfigStore(this@MonitorService).load()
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
            ACTION_RELOAD_CONFIG -> {
                restartMonitorLoop()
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

                    client.subscribe(
                        onSocketOpened = { sock -> activeSocket.set(sock) },
                        onEvent = { event -> handlePushEvent(client, event) },
                    )
                } catch (_: Exception) {
                    closeActiveSocket()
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
                // Refresh paired client list if count changed
                val currentClientsCount = MonitorStateBus.snapshot.value.clients.size
                if (currentClientsCount != event.status.pairedCount) {
                    scope.launch {
                        runCatching { client.fetchClients() }.onSuccess { list ->
                            MonitorStateBus.update { it.copy(clients = list) }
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

    private fun ensureForeground(status: DaemonStatus?) {
        val notification = buildMonitorNotification(status)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID_MONITOR,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID_MONITOR, notification)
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

        val (title, text, icon) = when {
            status == null -> Triple(
                "Scrcpy Shield",
                "Daemon offline or not linked",
                R.drawable.ic_shield_off,
            )
            status.activeSession != null -> Triple(
                "Mirroring active",
                "Connected to ${status.activeSession.label} (${status.activeSession.remoteIp})",
                R.drawable.ic_cast_connected,
            )
            status.armed -> Triple(
                "Scrcpy Shield armed",
                "Listening over pinned TLS 1.3 on port ${status.tlsPort}",
                R.drawable.ic_shield_lock,
            )
            else -> Triple(
                "Scrcpy Shield disarmed",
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

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, ArmTileService::class.java),
            )
        }
    }

    companion object {
        const val ACTION_START = "com.genymobile.scrcpy.companion.action.START"
        const val ACTION_RELOAD_CONFIG = "com.genymobile.scrcpy.companion.action.RELOAD_CONFIG"
        const val ACTION_KILL_AND_DISARM = "com.genymobile.scrcpy.companion.action.KILL_AND_DISARM"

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
