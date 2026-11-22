package com.genymobile.scrcpy.companion

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import android.content.Context
import android.content.Intent
import android.util.Log
import android.provider.Settings
import com.genymobile.scrcpy.companion.auth.GoogleAuthManager
import com.genymobile.scrcpy.companion.cloud.CloudSyncManager
import com.genymobile.scrcpy.companion.engine.localadb.LocalAdbManager
import com.genymobile.scrcpy.companion.engine.shizuku.ShizukuManager
import com.genymobile.scrcpy.companion.data.AdminClient
import com.genymobile.scrcpy.companion.data.AdminConfig
import com.genymobile.scrcpy.companion.data.AdminConfigStore
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.data.MonitorStateBus
import com.genymobile.scrcpy.companion.data.PairedClient
import com.genymobile.scrcpy.companion.p2p.BleGattP2pServer
import com.genymobile.scrcpy.companion.service.MonitorService
import com.genymobile.scrcpy.companion.tile.ArmTileService
import com.genymobile.scrcpy.companion.ui.CompanionApp
import com.genymobile.scrcpy.companion.ui.theme.RelayTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var configStore: AdminConfigStore

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        startMonitorIfLinked()
    }

    private val p2pPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        MonitorService.start(this, MonitorService.ACTION_REFRESH_P2P)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        configStore = AdminConfigStore(this)

        handleIntent(intent)
        requestNotificationsAndStartMonitor()

        setContent {
            RelayTheme {
                val snapshot by MonitorStateBus.snapshot.collectAsState()
                val snackbarHostState = remember { SnackbarHostState() }
                val uiScope = rememberCoroutineScope()
                var actionBusy by remember { mutableStateOf(false) }

                val authManager = remember { GoogleAuthManager(this@MainActivity) }
                val cloudSyncManager = remember { CloudSyncManager(this@MainActivity) }
                val localAdbManager = remember { LocalAdbManager(this@MainActivity) }
                val shizukuManager = remember { ShizukuManager(this@MainActivity) }
                val googleUser by authManager.currentUser.collectAsState()
                val cloudSnapshot by cloudSyncManager.state.collectAsState()

                val accountPickerLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    if (result.resultCode == RESULT_OK) {
                        val accountName = result.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)
                        if (!accountName.isNullOrBlank()) {
                            val user = authManager.signInWithEmail(accountName)
                            uiScope.launch {
                                snackbarHostState.showSnackbar("Connected Google Account: ${user.email}")
                            }
                        }
                    }
                }

                LaunchedEffect(googleUser) {
                    val user = googleUser
                    if (user != null) {
                        val cfg = withContext(Dispatchers.IO) { configStore.load() }
                        if (cfg.isConfigured) {
                            cloudSyncManager.updateAdminClient(AdminClient(cfg))
                        }
                        cloudSyncManager.startSync(user)
                    } else {
                        cloudSyncManager.stopSync()
                    }
                }

                CompanionApp(
                    snapshot = snapshot,
                    snackbarHostState = snackbarHostState,
                    actionBusy = actionBusy,
                    googleUser = googleUser,
                    cloudSnapshot = cloudSnapshot,
                    onSignInGoogle = {
                        try {
                            val intent = android.accounts.AccountManager.newChooseAccountIntent(
                                null,
                                null,
                                arrayOf("com.google"),
                                null,
                                null,
                                null,
                                null
                            )
                            accountPickerLauncher.launch(intent)
                        } catch (e: Exception) {
                            uiScope.launch {
                                actionBusy = true
                                val result = authManager.signIn()
                                result.onSuccess {
                                    snackbarHostState.showSnackbar("Signed in as ${it.displayName}")
                                }.onFailure {
                                    snackbarHostState.showSnackbar("Select account or enter Google email")
                                }
                                actionBusy = false
                            }
                        }
                    },
                    onSignInWithEmail = { email ->
                        val user = authManager.signInWithEmail(email)
                        uiScope.launch {
                            snackbarHostState.showSnackbar("Connected Google Account: ${user.email}")
                        }
                    },
                    onSignOutGoogle = {
                        authManager.signOut()
                        uiScope.launch {
                            snackbarHostState.showSnackbar("Signed out of Google")
                        }
                    },
                    localAdbPort = localAdbManager.getSavedPort(),
                    isLocalAdbPaired = localAdbManager.isPaired(),
                    isShizukuAvailable = shizukuManager.isRunning() && shizukuManager.hasPermission(),
                    onReviveDaemonShell = { port ->
                        uiScope.launch {
                            actionBusy = true
                            val res = if (shizukuManager.isRunning() && shizukuManager.hasPermission()) {
                                shizukuManager.spawnDaemon()
                            } else {
                                localAdbManager.spawnDaemon(port)
                            }
                            res.onSuccess { msg ->
                                snackbarHostState.showSnackbar("Daemon resurrected: $msg")
                                refreshNow(snackbarHostState)
                            }.onFailure { err ->
                                snackbarHostState.showSnackbar("Resurrection failed: ${err.message}")
                            }
                            actionBusy = false
                        }
                    },
                    onRefresh = {
                        uiScope.launch { refreshNow(snackbarHostState) }
                    },
                    onSetArmed = { targetArmed ->
                        uiScope.launch {
                            actionBusy = true
                            val ok = runAdminAction(
                                snackbarHostState,
                                successMsg = if (targetArmed) "Daemon armed" else "Kill switch engaged",
                            ) { client ->
                                val updated = client.setArmed(targetArmed)
                                MonitorStateBus.update {
                                    it.copy(connectionState = ConnectionState.ONLINE, status = updated, lastError = null)
                                }
                                MonitorService.start(
                                    this@MainActivity,
                                    MonitorService.ACTION_REFRESH_P2P,
                                )
                                requestTileRefresh()
                            }
                            if (ok) {
                                refreshAuditQuietly()
                            }
                            actionBusy = false
                        }
                    },
                    onKillSession = {
                        uiScope.launch {
                            actionBusy = true
                            runAdminAction(snackbarHostState, successMsg = "Active session stopped") { client ->
                                client.killSession()
                                val updated = client.fetchStatus()
                                val audit = client.fetchAudit(100)
                                MonitorStateBus.update {
                                    it.copy(
                                        connectionState = ConnectionState.ONLINE,
                                        status = updated,
                                        auditEntries = audit,
                                        lastError = null,
                                    )
                                }
                                MonitorService.start(this@MainActivity, MonitorService.ACTION_STOP_P2P)
                                requestTileRefresh()
                            }
                            actionBusy = false
                        }
                    },
                    onRevokeClient = { clientInfo: PairedClient ->
                        uiScope.launch {
                            actionBusy = true
                            runAdminAction(snackbarHostState, successMsg = "Revoked ${clientInfo.label}") { client ->
                                client.revokeClient(clientInfo.fingerprint)
                                val updated = client.fetchStatus()
                                val clients = client.fetchClients()
                                val audit = client.fetchAudit(100)
                                MonitorStateBus.update {
                                    it.copy(
                                        connectionState = ConnectionState.ONLINE,
                                        status = updated,
                                        clients = clients,
                                        auditEntries = audit,
                                        lastError = null,
                                    )
                                }
                                requestTileRefresh()
                            }
                            actionBusy = false
                        }
                    },
                    onSaveLinkConfig = { port, token ->
                        uiScope.launch {
                            withContext(Dispatchers.IO) {
                                val existing = configStore.load()
                                configStore.save(
                                    existing.copy(
                                        port = port,
                                        token = token,
                                    ),
                                )
                            }
                            MonitorService.start(this@MainActivity, MonitorService.ACTION_RELOAD_CONFIG)
                            refreshNow(snackbarHostState)
                            snackbarHostState.showSnackbar("Saved local daemon link")
                        }
                    },
                    onSetP2pEnabled = { enabled ->
                        uiScope.launch {
                            withContext(Dispatchers.IO) {
                                configStore.setP2pEnabled(enabled)
                            }
                            MonitorStateBus.update {
                                it.copy(p2p = it.p2p.copy(enabled = enabled))
                            }
                            MonitorService.start(this@MainActivity, MonitorService.ACTION_REFRESH_P2P)
                            snackbarHostState.showSnackbar(
                                if (enabled) "Routerless BLE P2P standby enabled" else "Routerless BLE P2P disabled",
                            )
                        }
                    },
                    onStopP2pGroup = {
                        MonitorService.start(this@MainActivity, MonitorService.ACTION_STOP_P2P)
                        uiScope.launch {
                            snackbarHostState.showSnackbar("Stopped temporary Wi-Fi Direct group")
                        }
                    },
                    onRequestP2pPermissions = {
                        val perms = BleGattP2pServer.requiredPermissions().toTypedArray()
                        p2pPermissionsLauncher.launch(perms)
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            refreshNow(snackbarHostState = null)
        }
    }

    private fun requestNotificationsAndStartMonitor() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startMonitorIfLinked()
    }

    private fun startMonitorIfLinked() {
        lifecycleScope.launch(Dispatchers.IO) {
            if (configStore.load().isConfigured) {
                MonitorService.start(this@MainActivity, MonitorService.ACTION_START)
            }
        }
    }

    private fun hasP2pPermissions(): Boolean =
        BleGattP2pServer.requiredPermissions().all { perm ->
            ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }

    private suspend fun refreshNow(snackbarHostState: SnackbarHostState?) {
        MonitorStateBus.update { it.copy(refreshing = true) }
        val cfg = withContext(Dispatchers.IO) { configStore.load() }
        val p2pPermsGranted = hasP2pPermissions()
        MonitorStateBus.update {
            it.copy(
                p2p = it.p2p.copy(
                    paired = cfg.hasBleKey,
                    enabled = cfg.p2pEnabled,
                    permissionsGranted = p2pPermsGranted,
                ),
            )
        }
        if (!cfg.isConfigured) {
            MonitorStateBus.update {
                it.copy(
                    connectionState = ConnectionState.UNLINKED,
                    adminPort = cfg.port,
                    status = null,
                    clients = emptyList(),
                    refreshing = false,
                )
            }
            return
        }

        val err = withContext(Dispatchers.IO) {
            try {
                val client = AdminClient(cfg)
                val status = client.fetchStatus()
                val clients = client.fetchClients()
                val audit = client.fetchAudit(100)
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
                requestTileRefresh()
                null
            } catch (_: Exception) {
                MonitorStateBus.update {
                    it.copy(
                        connectionState = ConnectionState.OFFLINE,
                        adminPort = cfg.port,
                        status = null,
                        lastError = "Daemon unreachable on 127.0.0.1:${cfg.port}",
                        refreshing = false,
                    )
                }
                "Could not reach local daemon on 127.0.0.1:${cfg.port}"
            }
        }
        if (err != null && snackbarHostState != null) {
            snackbarHostState.showSnackbar(err)
        }
    }

    private suspend fun refreshAuditQuietly() {
        withContext(Dispatchers.IO) {
            val cfg = configStore.load()
            if (cfg.isConfigured) {
                runCatching { AdminClient(cfg).fetchAudit(100) }.onSuccess { audit ->
                    MonitorStateBus.update { it.copy(auditEntries = audit) }
                }
            }
        }
    }

    private suspend fun runAdminAction(
        snackbarHostState: SnackbarHostState,
        successMsg: String,
        block: (AdminClient) -> Unit,
    ): Boolean {
        val error = withContext(Dispatchers.IO) {
            val cfg = configStore.load()
            if (!cfg.isConfigured) {
                return@withContext "Companion app is not linked"
            }
            try {
                block(AdminClient(cfg))
                null
            } catch (_: Exception) {
                "Action failed — check daemon connection"
            }
        }
        return if (error != null) {
            snackbarHostState.showSnackbar(error)
            false
        } else {
            snackbarHostState.showSnackbar(successMsg)
            true
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == "com.genymobile.scrcpy.companion.action.REVIVE_DAEMON") {
            lifecycleScope.launch(Dispatchers.IO) {
                val localAdbManager = LocalAdbManager(applicationContext)
                val shizukuManager = ShizukuManager(applicationContext)
                Log.i("MainActivity", "Handling external REVIVE_DAEMON intent...")
                val res = if (shizukuManager.isRunning() && shizukuManager.hasPermission()) {
                    shizukuManager.spawnDaemon()
                } else {
                    localAdbManager.spawnDaemon()
                }
                Log.i("MainActivity", "REVIVE_DAEMON result: $res")
            }
        }
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, ArmTileService::class.java),
            )
        }
    }
}
