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
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
) {
    var selectedDest by rememberSaveable { mutableStateOf(Destination.STATUS) }
    var auditFilter by rememberSaveable { mutableStateOf(AuditFilter.ALL) }
    var clientToRevoke by remember { mutableStateOf<PairedClient?>(null) }
    var showLinkDialog by rememberSaveable { mutableStateOf(false) }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Row(modifier = Modifier.fillMaxSize()) {
            if (useRail) {
                NavigationRail {
                    Spacer(Modifier.height(12.dp))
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

            Scaffold(
                modifier = Modifier.weight(1f),
                contentWindowInsets = if (useRail) {
                    ScaffoldDefaults.contentWindowInsets.only(
                        WindowInsetsSides.Vertical + WindowInsetsSides.End,
                    )
                } else {
                    ScaffoldDefaults.contentWindowInsets
                },
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    TopAppBar(
                        windowInsets = if (useRail) {
                            TopAppBarDefaults.windowInsets.only(
                                WindowInsetsSides.Top + WindowInsetsSides.End,
                            )
                        } else {
                            TopAppBarDefaults.windowInsets
                        },
                        title = {
                            Text(
                                text = when (selectedDest) {
                                    Destination.STATUS -> "Scrcpy Shield"
                                    Destination.CLIENTS -> "Paired Clients"
                                    Destination.AUDIT -> "Audit Log"
                                },
                            )
                        },
                        actions = {
                            IconButton(onClick = { showLinkDialog = true }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_key),
                                    contentDescription = "Link local daemon",
                                )
                            }
                            IconButton(
                                onClick = onRefresh,
                                enabled = !snapshot.refreshing && !actionBusy,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_refresh),
                                    contentDescription = "Refresh status",
                                )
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
                    if (snapshot.refreshing || actionBusy || snapshot.connectionState == ConnectionState.CONNECTING) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .widthIn(max = 720.dp)
                            .fillMaxWidth(),
                    ) {
                        when (selectedDest) {
                            Destination.STATUS -> StatusDestination(
                                snapshot = snapshot,
                                actionBusy = actionBusy,
                                onSetArmed = onSetArmed,
                                onKillSession = onKillSession,
                                onRefresh = onRefresh,
                                onOpenLinkDialog = { showLinkDialog = true },
                            )
                            Destination.CLIENTS -> ClientsDestination(
                                snapshot = snapshot,
                                actionBusy = actionBusy,
                                onRequestRevoke = { clientToRevoke = it },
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
            onDismissRequest = { clientToRevoke = null },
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
                        clientToRevoke = null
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
                TextButton(onClick = { clientToRevoke = null }) {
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
    onSetArmed: (Boolean) -> Unit,
    onKillSession: () -> Unit,
    onRefresh: () -> Unit,
    onOpenLinkDialog: () -> Unit,
) {
    val status = snapshot.status
    val activeSession = status?.activeSession

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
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
                "Run scripts/scrcpy-tls-pair.sh pair over USB or enter the local link token."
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

        // Unframed daemon telemetry list (quiet surface, dividers instead of cards)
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
}

@Composable
private fun TelemetryRow(
    label: String,
    value: String,
    monospace: Boolean = false,
) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        supportingContent = {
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
            body = "All clients have been revoked. Plug in via USB and run scripts/scrcpy-tls-pair.sh pair to authorize a Mac.",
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
                label = { Text("All (${snapshot.auditEntries.size})") },
            )
            FilterChip(
                selected = filter == AuditFilter.SESSIONS,
                onClick = { onFilterChange(AuditFilter.SESSIONS) },
                label = { Text("Sessions (${snapshot.auditEntries.count { it.isSessionEvent }})") },
            )
            FilterChip(
                selected = filter == AuditFilter.BLOCKED,
                onClick = { onFilterChange(AuditFilter.BLOCKED) },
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
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
    var submitted by rememberSaveable { mutableStateOf(false) }

    val parsedPort = portText.trim().toIntOrNull()
    val portError = submitted && (parsedPort == null || parsedPort !in 1..65535)
    val tokenError = submitted && !AdminProtocol.isValidToken(tokenText)

    fun submit() {
        submitted = true
        val p = portText.trim().toIntOrNull()
        if (p != null && p in 1..65535 && AdminProtocol.isValidToken(tokenText)) {
            onConfirm(p, tokenText.trim())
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
                    text = "Normally provisioned automatically by scripts/scrcpy-tls-pair.sh over USB. " +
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
                    modifier = Modifier.fillMaxWidth(),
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
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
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
