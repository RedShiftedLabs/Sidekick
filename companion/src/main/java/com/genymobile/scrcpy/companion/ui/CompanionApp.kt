package com.genymobile.scrcpy.companion.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import com.genymobile.scrcpy.companion.auth.GoogleUserProfile
import com.genymobile.scrcpy.companion.cloud.CloudDevice
import com.genymobile.scrcpy.companion.cloud.CloudSyncSnapshot
import com.genymobile.scrcpy.companion.cloud.CloudSyncStatus
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.data.AdminConfig
import com.genymobile.scrcpy.companion.data.AdminProtocol
import com.genymobile.scrcpy.companion.data.AuditEntry
import com.genymobile.scrcpy.companion.data.AuditFilter
import com.genymobile.scrcpy.companion.data.CompanionSnapshot
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.data.PairedClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class Destination(
    val label: String,
    @param:DrawableRes val iconRes: Int,
) {
    STATUS("Status", R.drawable.ic_shield_lock),
    CLIENTS("Clients", R.drawable.ic_devices),
    AUDIT("Audit", R.drawable.ic_history),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompanionApp(
    snapshot: CompanionSnapshot,
    snackbarHostState: SnackbarHostState,
    actionBusy: Boolean,
    onRefresh: () -> Unit,
    onSetArmed: (Boolean) -> Unit,
    onKillSession: () -> Unit,
    onRevokeClient: (PairedClient) -> Unit,
    onSaveLinkConfig: (Int, String) -> Unit,
    onSetP2pEnabled: (Boolean) -> Unit = {},
    onStopP2pGroup: () -> Unit = {},
    onRequestP2pPermissions: () -> Unit = {},
    googleUser: GoogleUserProfile? = null,
    cloudSnapshot: CloudSyncSnapshot = CloudSyncSnapshot(),
    onSignInGoogle: () -> Unit = {},
    onSignInWithEmail: (String) -> Unit = {},
    onSignOutGoogle: () -> Unit = {},
    onReviveDaemonShell: (Int) -> Unit = {},
    localAdbPort: Int = 5555,
    isLocalAdbPaired: Boolean = false,
    isShizukuAvailable: Boolean = false,
) {
    var selectedDest by rememberSaveable { mutableStateOf(Destination.STATUS) }
    var auditFilter by rememberSaveable { mutableStateOf(AuditFilter.ALL) }
    var clientFingerprintToRevoke by rememberSaveable { mutableStateOf<String?>(null) }
    val clientToRevoke = remember(clientFingerprintToRevoke, snapshot.clients) {
        clientFingerprintToRevoke?.let { fp -> snapshot.clients.firstOrNull { it.fingerprint == fp } }
    }
    var showLinkDialog by rememberSaveable { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val appTitle = stringResource(R.string.app_name)

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val compactHeight = maxHeight < 480.dp
        val useRail = maxWidth >= 600.dp || compactHeight
        val useTwoPane = maxWidth >= 840.dp

        Row(modifier = Modifier.fillMaxSize()) {
            if (useRail) {
                NavigationRail(
                    windowInsets = NavigationRailDefaults.windowInsets.union(
                        WindowInsets.displayCutout.only(WindowInsetsSides.Start),
                    ),
                ) {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (!compactHeight) {
                            Spacer(Modifier.height(12.dp))
                        }
                        Destination.entries.forEach { dest ->
                            NavigationRailItem(
                                selected = selectedDest == dest,
                                onClick = { selectedDest = dest },
                                icon = {
                                    Icon(
                                        painter = painterResource(dest.iconRes),
                                        contentDescription = null,
                                    )
                                },
                                label = { Text(dest.label) },
                            )
                        }
                    }
                }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }

            Scaffold(
                modifier = Modifier
                    .weight(1f)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentWindowInsets = if (useRail) {
                    ScaffoldDefaults.contentWindowInsets
                        .union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Vertical + WindowInsetsSides.End)
                } else {
                    ScaffoldDefaults.contentWindowInsets
                },
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    TopAppBar(
                        scrollBehavior = scrollBehavior,
                        windowInsets = if (useRail) {
                            TopAppBarDefaults.windowInsets
                                .union(WindowInsets.displayCutout)
                                .only(WindowInsetsSides.Top + WindowInsetsSides.End)
                        } else {
                            TopAppBarDefaults.windowInsets
                        },
                        title = {
                            Text(
                                text = when (selectedDest) {
                                    Destination.STATUS -> appTitle
                                    Destination.CLIENTS -> "Paired Clients"
                                    Destination.AUDIT -> "Audit Log"
                                },
                            )
                        },
                        actions = {
                            TooltipBox(
                                positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                                tooltip = { PlainTooltip { Text("Link local daemon") } },
                                state = rememberTooltipState(),
                            ) {
                                IconButton(onClick = { showLinkDialog = true }) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_key),
                                        contentDescription = "Link local daemon",
                                    )
                                }
                            }
                            TooltipBox(
                                positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                                tooltip = { PlainTooltip { Text("Refresh status") } },
                                state = rememberTooltipState(),
                            ) {
                                IconButton(
                                    onClick = onRefresh,
                                    enabled = !snapshot.refreshing && !actionBusy,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_refresh),
                                        contentDescription = "Refresh status",
                                    )
                                }
                            }
                        },
                    )
                },
                bottomBar = {
                    if (!useRail) {
                        NavigationBar {
                            Destination.entries.forEach { dest ->
                                NavigationBarItem(
                                    selected = selectedDest == dest,
                                    onClick = { selectedDest = dest },
                                    icon = {
                                        Icon(
                                            painter = painterResource(dest.iconRes),
                                            contentDescription = null,
                                        )
                                    },
                                    label = { Text(dest.label) },
                                )
                            }
                        }
                    }
                },
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Fixed 4dp progress slot prevents vertical layout jumps during refresh/actions
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp),
                    ) {
                        if (snapshot.refreshing || actionBusy || snapshot.connectionState == ConnectionState.CONNECTING) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxSize())
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .widthIn(max = if (useTwoPane && selectedDest == Destination.STATUS) 1040.dp else 720.dp)
                            .fillMaxWidth(),
                    ) {
                        when (selectedDest) {
                            Destination.STATUS -> StatusDestination(
                                snapshot = snapshot,
                                actionBusy = actionBusy,
                                useTwoPane = useTwoPane,
                                onSetArmed = onSetArmed,
                                onKillSession = onKillSession,
                                onRefresh = onRefresh,
                                onOpenLinkDialog = { showLinkDialog = true },
                                onSetP2pEnabled = onSetP2pEnabled,
                                onStopP2pGroup = onStopP2pGroup,
                                onRequestP2pPermissions = onRequestP2pPermissions,
                                googleUser = googleUser,
                                cloudSnapshot = cloudSnapshot,
                                onSignInGoogle = onSignInGoogle,
                                onSignInWithEmail = onSignInWithEmail,
                                onSignOutGoogle = onSignOutGoogle,
                                onReviveDaemonShell = onReviveDaemonShell,
                                localAdbPort = localAdbPort,
                                isLocalAdbPaired = isLocalAdbPaired,
                                isShizukuAvailable = isShizukuAvailable,
                            )
                            Destination.CLIENTS -> ClientsDestination(
                                snapshot = snapshot,
                                actionBusy = actionBusy,
                                onRequestRevoke = { clientFingerprintToRevoke = it.fingerprint },
                            )
                            Destination.AUDIT -> AuditDestination(
                                snapshot = snapshot,
                                filter = auditFilter,
                                onFilterChange = { auditFilter = it },
                            )
                        }
                    }
                }
            }
        }
    }

    clientToRevoke?.let { target ->
        AlertDialog(
            onDismissRequest = { clientFingerprintToRevoke = null },
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                )
            },
            title = { Text("Revoke paired client?") },
            text = {
                Text(
                    "\"${target.label}\" (${AdminProtocol.formatShortFingerprint(target.fingerprint)}) " +
                        "will be disconnected immediately and must re-pair over USB to connect again.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        clientFingerprintToRevoke = null
                        onRevokeClient(target)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Revoke")
                }
            },
            dismissButton = {
                TextButton(onClick = { clientFingerprintToRevoke = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showLinkDialog) {
        LinkDaemonDialog(
            initialPort = snapshot.adminPort,
            onDismiss = { showLinkDialog = false },
            onConfirm = { port, token ->
                showLinkDialog = false
                onSaveLinkConfig(port, token)
            },
        )
    }
}

@Composable
private fun StatusDestination(
    snapshot: CompanionSnapshot,
    actionBusy: Boolean,
    useTwoPane: Boolean,
    onSetArmed: (Boolean) -> Unit,
    onKillSession: () -> Unit,
    onRefresh: () -> Unit,
    onOpenLinkDialog: () -> Unit,
    onSetP2pEnabled: (Boolean) -> Unit,
    onStopP2pGroup: () -> Unit,
    onRequestP2pPermissions: () -> Unit,
    googleUser: GoogleUserProfile?,
    cloudSnapshot: CloudSyncSnapshot,
    onSignInGoogle: () -> Unit,
    onSignInWithEmail: (String) -> Unit = {},
    onSignOutGoogle: () -> Unit,
    onReviveDaemonShell: (Int) -> Unit = {},
    localAdbPort: Int = 5555,
    isLocalAdbPaired: Boolean = false,
    isShizukuAvailable: Boolean = false,
) {
    var showGoogleEmailDialog by rememberSaveable { mutableStateOf(false) }
    var googleEmailInput by rememberSaveable { mutableStateOf("") }
    val status = snapshot.status
    val activeSession = status?.activeSession

    val primaryBanner: @Composable () -> Unit = {
        // Primary control surface — single explicit container (zero nested containers inside)
        val containerColor = when {
            activeSession != null -> MaterialTheme.colorScheme.errorContainer
            status?.armed == true -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
        val contentColor = when {
            activeSession != null -> MaterialTheme.colorScheme.onErrorContainer
            status?.armed == true -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        }
        val statusIcon = when {
            activeSession != null -> R.drawable.ic_cast_connected
            status?.armed == true -> R.drawable.ic_shield_lock
            else -> R.drawable.ic_shield_off
        }
        val headline = when {
            snapshot.connectionState == ConnectionState.UNLINKED -> "Not linked to daemon"
            snapshot.connectionState == ConnectionState.OFFLINE -> "Daemon offline"
            status == null -> "Connecting to daemon"
            activeSession != null -> "Mirroring session active"
            status.armed -> "Armed and listening"
            else -> "Disarmed — kill switch on"
        }
        val subtitle = when {
            snapshot.connectionState == ConnectionState.UNLINKED ->
                "Pair over USB from your Mac or enter the local link token."
            snapshot.connectionState == ConnectionState.OFFLINE ->
                snapshot.lastError ?: "Start the persistent TLS daemon via USB."
            status == null -> "Checking local loopback control plane on 127.0.0.1:${snapshot.adminPort}."
            activeSession != null ->
                "${activeSession.label} (${activeSession.remoteIp}) • Key ${activeSession.fingerprintPrefix}"
            status.armed ->
                "Accepting USB-paired TLS 1.3 clients only. Unpaired peers are blocked and logged."
            else ->
                "All incoming connections are rejected and mDNS discovery is paused."
        }

        Surface(
            color = containerColor,
            contentColor = contentColor,
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Icon(
                        painter = painterResource(statusIcon),
                        contentDescription = null,
                        modifier = Modifier.size(32.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = headline,
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.semantics {
                                liveRegion = LiveRegionMode.Polite
                            },
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (status != null) {
                        Switch(
                            checked = status.armed,
                            onCheckedChange = onSetArmed,
                            enabled = !actionBusy,
                            modifier = Modifier.semantics {
                                contentDescription = "Arm mirroring daemon"
                            },
                        )
                    }
                }

                when {
                    activeSession != null -> {
                        Button(
                            onClick = onKillSession,
                            enabled = !actionBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_stop_circle),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Stop active session")
                        }
                    }
                    snapshot.connectionState == ConnectionState.UNLINKED -> {
                        FilledTonalButton(
                            onClick = onOpenLinkDialog,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Link local daemon")
                        }
                    }
                    snapshot.connectionState == ConnectionState.OFFLINE -> {
                        FilledTonalButton(
                            onClick = onRefresh,
                            enabled = !snapshot.refreshing,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Retry connection")
                        }
                    }
                }
            }
        }
    }

    val googleCloudSection: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Google Account & Cloud Sync",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(horizontal = 4.dp, vertical = 8.dp)
                    .semantics { heading() },
            )
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (googleUser != null && !googleUser.email.contains("mirrorguard.local")) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = MaterialTheme.shapes.extraLarge,
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.size(40.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = googleUser.displayName.take(1).uppercase(),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = googleUser.displayName,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = googleUser.email,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                TextButton(
                                    onClick = {
                                        googleEmailInput = googleUser.email
                                        showGoogleEmailDialog = true
                                    },
                                    enabled = !actionBusy,
                                ) {
                                    Text("Switch")
                                }
                                OutlinedButton(
                                    onClick = onSignOutGoogle,
                                    enabled = !actionBusy,
                                ) {
                                    Text("Sign Out")
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val dotColor = when (cloudSnapshot.status) {
                                CloudSyncStatus.SYNCED -> Color(0xFF4CAF50)
                                CloudSyncStatus.CONNECTING -> Color(0xFFFF9800)
                                CloudSyncStatus.OFFLINE -> Color(0xFF9E9E9E)
                                CloudSyncStatus.ERROR -> Color(0xFFF44336)
                                CloudSyncStatus.DISABLED -> Color(0xFF9E9E9E)
                            }
                            val syncText = when (cloudSnapshot.status) {
                                CloudSyncStatus.SYNCED -> "Cloud Synced • ${cloudSnapshot.syncedDevicesCount} Peer Devices"
                                CloudSyncStatus.CONNECTING -> "Connecting to Cloud Sync..."
                                CloudSyncStatus.OFFLINE -> "Cloud Offline (Local mTLS active)"
                                CloudSyncStatus.ERROR -> cloudSnapshot.errorMessage ?: "Sync error"
                                CloudSyncStatus.DISABLED -> "Cloud Sync Inactive"
                            }
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = dotColor,
                                modifier = Modifier.size(8.dp),
                            ) {}
                            Text(
                                text = syncText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        if (cloudSnapshot.peerDevices.isNotEmpty()) {
                            Text(
                                text = "Paired Peers: " + cloudSnapshot.peerDevices.joinToString { it.deviceName },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        Text(
                            text = "Connect your Google Account to automatically sync public keys and discover Relay on your Mac without USB cables.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = onSignInGoogle,
                                enabled = !actionBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Choose Account")
                            }
                            Button(
                                onClick = { showGoogleEmailDialog = true },
                                enabled = !actionBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Enter Google Email")
                            }
                        }
                    }
                }
            }
        }
    }

    val dualEngineSection: @Composable () -> Unit = {
        var showPairDialog by rememberSaveable { mutableStateOf(false) }
        var portInput by rememberSaveable { mutableStateOf(localAdbPort.toString()) }

        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Autonomous Daemon & Dual Engine",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(horizontal = 4.dp, vertical = 8.dp)
                    .semantics { heading() },
            )
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Mode 1: Shell Engine
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_key),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Mode 1: Shell Engine (Local ADB & Shizuku)",
                                style = MaterialTheme.typography.titleMedium
                            )
                            val shizukuText = if (isShizukuAvailable) "Shizuku Active" else "Shizuku Idle"
                            val adbText = if (isLocalAdbPaired) "Local ADB Paired ($localAdbPort)" else "Local ADB Ready ($localAdbPort)"
                            Text(
                                text = "$adbText • $shizukuText • 60 FPS Native",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        FilledTonalButton(
                            onClick = { onReviveDaemonShell(portInput.toIntOrNull() ?: localAdbPort) },
                            enabled = !actionBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Revive Daemon")
                        }
                        OutlinedButton(
                            onClick = { showPairDialog = true },
                            enabled = !actionBusy
                        ) {
                            Text("Port ($portInput)")
                        }
                    }
                }
            }
        }

        if (showPairDialog) {
            AlertDialog(
                onDismissRequest = { showPairDialog = false },
                title = { Text("Local ADB Port") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Enter local adbd port (default 5555, or from Developer Options -> Wireless Debugging):",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OutlinedTextField(
                            value = portInput,
                            onValueChange = { portInput = it },
                            label = { Text("Port") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        showPairDialog = false
                        onReviveDaemonShell(portInput.toIntOrNull() ?: localAdbPort)
                    }) {
                        Text("Connect & Revive")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showPairDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }

    val p2pSection: @Composable () -> Unit = {
        val p2p = snapshot.p2p
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Routerless P2P (Signed BLE)",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(horizontal = 4.dp, vertical = 8.dp)
                    .semantics { heading() },
            )
            val p2pWarning = p2p.statusDetail?.takeIf {
                it.isNotBlank() && !p2p.groupActive && p2p.paired && p2p.enabled && p2p.permissionsGranted
            }
            val p2pStateText = when {
                !p2p.paired -> "Not paired — run USB pairing from your Mac"
                !p2p.enabled -> "Disabled — LAN Wi-Fi only"
                !p2p.permissionsGranted -> "Permissions needed for BLE standby and Wi-Fi Direct"
                p2p.groupActive -> {
                    val bandPrefix = when (p2p.band.toInt()) {
                        5 -> "5 GHz "
                        2 -> "2.4 GHz "
                        else -> ""
                    }
                    "Direct ${bandPrefix}group active (${p2p.ownerIp}) • Ephemeral HKDF credentials"
                }
                status?.armed != true -> "Paused while daemon is disarmed"
                p2p.advertising -> "Rotating BLE standby active (rotates every 10 min)"
                p2pWarning != null -> "BLE standby unavailable"
                else -> "BLE standby idle"
            }
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                headlineContent = {
                    Text(
                        text = "BLE P2P standby",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                },
                supportingContent = {
                    Text(
                        text = p2pStateText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingContent = if (p2p.paired) {
                    {
                        Switch(
                            checked = p2p.enabled,
                            onCheckedChange = onSetP2pEnabled,
                            enabled = !actionBusy,
                            modifier = Modifier.semantics {
                                contentDescription = "Enable routerless BLE Wi-Fi P2P standby"
                            },
                        )
                    }
                } else {
                    null
                },
            )
            if (p2pWarning != null) {
                val warningText = if (p2p.advertising) "Last P2P wake error: $p2pWarning" else p2pWarning
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = {
                        Icon(
                            painter = painterResource(R.drawable.ic_warning),
                            contentDescription = "P2P warning",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    },
                    headlineContent = {
                        Text(
                            text = warningText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    },
                )
            }
            if (p2p.paired && p2p.enabled && !p2p.permissionsGranted) {
                FilledTonalButton(
                    onClick = onRequestP2pPermissions,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Text("Grant Bluetooth & Nearby Wi-Fi permissions")
                }
            } else if (p2p.groupActive) {
                FilledTonalButton(
                    onClick = onStopP2pGroup,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Text("Stop temporary P2P group")
                }
            }
        }
    }

    val telemetrySection: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Daemon posture",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(horizontal = 4.dp, vertical = 8.dp)
                    .semantics { heading() },
            )
            TelemetryRow(
                label = "TLS listener",
                value = if (status != null) "Port ${status.tlsPort} • TLS 1.3 mTLS (SPKI pinned)" else "Unavailable",
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TelemetryRow(
                label = "Anonymous mDNS ID",
                value = when {
                    status == null -> "Unavailable"
                    status.mdnsName.isBlank() -> "Disabled (static IP mode)"
                    !status.armed -> "${status.mdnsName} (paused while disarmed)"
                    else -> status.mdnsName
                },
                monospace = status?.mdnsName?.isNotBlank() == true,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TelemetryRow(
                label = "Paired clients",
                value = if (status != null) "${status.pairedCount} authorized via USB" else "—",
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TelemetryRow(
                label = "Trust boundary",
                value = "Loopback 127.0.0.1:${snapshot.adminPort} • No shell, screen, or input access",
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TelemetryRow(
                label = "Blocked attempts recorded",
                value = "${snapshot.auditEntries.count { it.isBlocked }} recent events",
            )
        }
    }

    if (useTwoPane) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                primaryBanner()
                googleCloudSection()
                dualEngineSection()
                p2pSection()
            }
            Column(modifier = Modifier.weight(1f)) {
                telemetrySection()
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            primaryBanner()
            googleCloudSection()
            dualEngineSection()
            p2pSection()
            telemetrySection()
        }
    }

    if (showGoogleEmailDialog) {
        AlertDialog(
            onDismissRequest = { showGoogleEmailDialog = false },
            title = { Text("Connect Google Account") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Enter your Google Account email address to synchronize Relay with your Mac:",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = googleEmailInput,
                        onValueChange = { googleEmailInput = it },
                        label = { Text("Google Email") },
                        placeholder = { Text("name@gmail.com") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val email = googleEmailInput.trim()
                        if (email.isNotEmpty()) {
                            showGoogleEmailDialog = false
                            onSignInWithEmail(email)
                        }
                    },
                    enabled = googleEmailInput.trim().isNotEmpty(),
                ) {
                    Text("Connect")
                }
            },
            dismissButton = {
                TextButton(onClick = { showGoogleEmailDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun TelemetryRow(
    label: String,
    value: String,
    monospace: Boolean = false,
) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        overlineContent = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        headlineContent = {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
    )
}

@Composable
private fun ClientsDestination(
    snapshot: CompanionSnapshot,
    actionBusy: Boolean,
    onRequestRevoke: (PairedClient) -> Unit,
) {
    if (snapshot.connectionState != ConnectionState.ONLINE) {
        EmptyStateBlock(
            iconRes = R.drawable.ic_devices,
            title = if (snapshot.connectionState == ConnectionState.UNLINKED) {
                "Companion not linked"
            } else {
                "Daemon offline"
            },
            body = "Connect to the local TLS daemon to inspect or revoke USB-paired clients.",
        )
        return
    }

    if (snapshot.clients.isEmpty()) {
        EmptyStateBlock(
            iconRes = R.drawable.ic_devices,
            title = "No paired clients",
            body = "All clients have been revoked. Plug in via USB and re-run pairing from your Mac to authorize a device.",
        )
        return
    }

    val activeFpPrefix = snapshot.status?.activeSession?.fingerprintPrefix.orEmpty()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
        items(snapshot.clients, key = { it.fingerprint }) { client ->
            val isActive = activeFpPrefix.isNotEmpty() && client.fingerprint.startsWith(activeFpPrefix)
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                leadingContent = {
                    Icon(
                        painter = painterResource(
                            if (isActive) R.drawable.ic_cast_connected else R.drawable.ic_devices,
                        ),
                        contentDescription = null,
                        tint = if (isActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
                headlineContent = {
                    Text(
                        text = if (isActive) "${client.label} (Active)" else client.label,
                        style = MaterialTheme.typography.titleMedium,
                    )
                },
                supportingContent = {
                    Text(
                        text = "SPKI ${AdminProtocol.formatShortFingerprint(client.fingerprint)}…",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingContent = {
                    IconButton(
                        onClick = { onRequestRevoke(client) },
                        enabled = !actionBusy,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete),
                            contentDescription = "Revoke ${client.label}",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                },
            )
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
        }
    }
}

@Composable
private fun AuditDestination(
    snapshot: CompanionSnapshot,
    filter: AuditFilter,
    onFilterChange: (AuditFilter) -> Unit,
) {
    val filtered = remember(snapshot.auditEntries, filter) {
        when (filter) {
            AuditFilter.ALL -> snapshot.auditEntries
            AuditFilter.SESSIONS -> snapshot.auditEntries.filter { it.isSessionEvent }
            AuditFilter.BLOCKED -> snapshot.auditEntries.filter { it.isBlocked }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        val chipCheckIcon: @Composable () -> Unit = {
            Icon(
                painter = painterResource(R.drawable.ic_check_circle),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = filter == AuditFilter.ALL,
                onClick = { onFilterChange(AuditFilter.ALL) },
                leadingIcon = if (filter == AuditFilter.ALL) chipCheckIcon else null,
                label = { Text("All (${snapshot.auditEntries.size})") },
            )
            FilterChip(
                selected = filter == AuditFilter.SESSIONS,
                onClick = { onFilterChange(AuditFilter.SESSIONS) },
                leadingIcon = if (filter == AuditFilter.SESSIONS) chipCheckIcon else null,
                label = { Text("Sessions (${snapshot.auditEntries.count { it.isSessionEvent }})") },
            )
            FilterChip(
                selected = filter == AuditFilter.BLOCKED,
                onClick = { onFilterChange(AuditFilter.BLOCKED) },
                leadingIcon = if (filter == AuditFilter.BLOCKED) chipCheckIcon else null,
                label = { Text("Blocked (${snapshot.auditEntries.count { it.isBlocked }})") },
            )
        }

        if (filtered.isEmpty()) {
            EmptyStateBlock(
                iconRes = R.drawable.ic_history,
                title = "No matching events",
                body = "Connection attempts, active sessions, kill switch changes, and revocations appear here with timestamps.",
            )
            return
        }

        val timeFormatter = remember { SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()) }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            items(filtered, key = { it.id }) { entry ->
                AuditEntryRow(entry = entry, timeText = timeFormatter.format(Date(entry.timestampMs)))
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
            }
        }
    }
}

@Composable
private fun AuditEntryRow(entry: AuditEntry, timeText: String) {
    val (iconRes, tint, title) = when (entry.type) {
        "SESSION_START" -> Triple(
            R.drawable.ic_cast_connected,
            MaterialTheme.colorScheme.primary,
            "Session started",
        )
        "SESSION_END" -> Triple(
            R.drawable.ic_check_circle,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "Session ended",
        )
        "SESSION_KILLED" -> Triple(
            R.drawable.ic_stop_circle,
            MaterialTheme.colorScheme.error,
            "Session terminated",
        )
        "REJECTED_UNPAIRED" -> Triple(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.error,
            "Blocked: unpaired key",
        )
        "REJECTED_DISARMED" -> Triple(
            R.drawable.ic_shield_off,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "Blocked: daemon disarmed",
        )
        "REJECTED_RATE_LIMIT" -> Triple(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.error,
            "Blocked: rate limited",
        )
        "REJECTED_HANDSHAKE" -> Triple(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.error,
            "Blocked: TLS handshake failed",
        )
        "REJECTED_ROLE" -> Triple(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.error,
            "Blocked: invalid stream role",
        )
        "ARMED" -> Triple(
            R.drawable.ic_shield_lock,
            MaterialTheme.colorScheme.primary,
            "Daemon armed",
        )
        "DISARMED" -> Triple(
            R.drawable.ic_shield_off,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "Kill switch engaged",
        )
        "CLIENT_REVOKED" -> Triple(
            R.drawable.ic_delete,
            MaterialTheme.colorScheme.error,
            "Client revoked",
        )
        "ADMIN_AUTH_FAILED" -> Triple(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.error,
            "Blocked: local admin auth failed",
        )
        else -> Triple(
            R.drawable.ic_history,
            MaterialTheme.colorScheme.onSurfaceVariant,
            entry.type,
        )
    }

    val metaParts = buildList {
        add(timeText)
        if (entry.ip.isNotBlank() && entry.ip != "local") add(entry.ip)
        if (entry.label.isNotBlank()) add(entry.label)
        if (entry.fingerprintPrefix.isNotBlank()) add("key ${entry.fingerprintPrefix}")
    }

    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = tint,
            )
        },
        headlineContent = {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = metaParts.joinToString(" • "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (entry.detail.isNotBlank() && !entry.detail.equals(title, ignoreCase = true)) {
                    Text(
                        text = entry.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

@Composable
private fun EmptyStateBlock(
    @DrawableRes iconRes: Int,
    title: String,
    body: String,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(40.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
    }
}

@Composable
private fun LinkDaemonDialog(
    initialPort: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int, String) -> Unit,
) {
    var portText by rememberSaveable { mutableStateOf(initialPort.toString()) }
    var tokenText by rememberSaveable { mutableStateOf("") }
    var tokenVisible by rememberSaveable { mutableStateOf(false) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    val portFocusRequester = remember { FocusRequester() }
    val tokenFocusRequester = remember { FocusRequester() }

    val parsedPort = portText.trim().toIntOrNull()
    val portError = submitted && (parsedPort == null || parsedPort !in 1..65535)
    val tokenError = submitted && !AdminProtocol.isValidToken(tokenText)

    fun submit() {
        submitted = true
        val p = portText.trim().toIntOrNull()
        val portOk = p != null && p in 1..65535
        val tokenOk = AdminProtocol.isValidToken(tokenText)
        when {
            !portOk -> portFocusRequester.requestFocus()
            !tokenOk -> tokenFocusRequester.requestFocus()
            else -> onConfirm(p!!, tokenText.trim())
        }
    }

    AlertDialog(
        modifier = Modifier.imePadding(),
        onDismissRequest = onDismiss,
        title = { Text("Link local daemon") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Normally provisioned automatically during USB pairing from your Mac. " +
                        "You can also enter the loopback port and 64-hex companion token manually.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it },
                    label = { Text("Loopback port") },
                    supportingText = {
                        Text(if (portError) "Enter a port from 1 to 65535" else "127.0.0.1 only (default ${AdminConfig.DEFAULT_ADMIN_PORT})")
                    },
                    isError = portError,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(portFocusRequester),
                )
                OutlinedTextField(
                    value = tokenText,
                    onValueChange = { tokenText = it },
                    label = { Text("Companion token (hex)") },
                    supportingText = {
                        Text(if (tokenError) "Must be 32–128 hexadecimal characters" else "Stored privately; never backed up or logged")
                    },
                    isError = tokenError,
                    singleLine = true,
                    visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { tokenVisible = !tokenVisible }) {
                            Text(if (tokenVisible) "Hide" else "Show")
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(tokenFocusRequester),
                )
            }
        },
        confirmButton = {
            Button(onClick = { submit() }) {
                Text("Link")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
