package com.genymobile.scrcpy.companion.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.data.AuditFilter
import com.genymobile.scrcpy.companion.data.CompanionSnapshot
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.data.PairedClient
import com.genymobile.scrcpy.companion.engine.localadb.LocalAdbLiveState
import com.genymobile.scrcpy.companion.engine.localadb.LocalAdbStatusSnapshot
import com.genymobile.scrcpy.companion.ui.components.LinkDaemonDialog
import com.genymobile.scrcpy.companion.ui.components.RevokeClientDialog
import com.genymobile.scrcpy.companion.ui.screens.AuditScreen
import com.genymobile.scrcpy.companion.ui.screens.ClientsScreen
import com.genymobile.scrcpy.companion.ui.screens.StatusScreen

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
    onReviveDaemonShell: (Int) -> Unit = {},
    localAdbPort: Int = 5555,
    isLocalAdbPaired: Boolean = false,
    isShizukuAvailable: Boolean = false,
    adbStatus: LocalAdbStatusSnapshot = LocalAdbStatusSnapshot(
        liveState = if (isLocalAdbPaired) LocalAdbLiveState.WIFI_DEBUG_OFF else LocalAdbLiveState.UNPAIRED,
        isPaired = isLocalAdbPaired,
    ),
    onPairWireless: (String, Int?) -> Unit = { _, _ -> },
    onStartNotificationPairing: () -> Unit = {},
    onResetAdbPairing: () -> Unit = {},
    onToggleAutoDisableWifiAdb: (Boolean) -> Unit = {},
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
    val reducedMotion = rememberReducedMotion()
    val slideOffsetPx = with(LocalDensity.current) { 24.dp.roundToPx() }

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
                            AnimatedContent(
                                targetState = selectedDest,
                                transitionSpec = { RelayMotionSpecs.crossfadeTransform(reducedMotion) },
                                label = "topbar_title",
                            ) { dest ->
                                Text(
                                    text = when (dest) {
                                        Destination.STATUS -> appTitle
                                        Destination.CLIENTS -> "Paired Clients"
                                        Destination.AUDIT -> "Audit Log"
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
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
                                RefreshActionButton(
                                    refreshing = snapshot.refreshing,
                                    enabled = !snapshot.refreshing && !actionBusy,
                                    reducedMotion = reducedMotion,
                                    onClick = onRefresh,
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
                    // Fixed 4dp progress slot prevents vertical layout jumps during refresh/actions
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp),
                    ) {
                        val showProgress = snapshot.refreshing ||
                            actionBusy ||
                            snapshot.connectionState == ConnectionState.CONNECTING
                        androidx.compose.animation.AnimatedVisibility(
                            visible = showProgress,
                            enter = if (reducedMotion) fadeIn(tween(0)) else fadeIn(tween(150)),
                            exit = if (reducedMotion) fadeOut(tween(0)) else fadeOut(tween(220)),
                        ) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxSize())
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .widthIn(max = if (useTwoPane && selectedDest == Destination.STATUS) 1040.dp else 720.dp)
                            .fillMaxWidth(),
                    ) {
                        AnimatedContent(
                            targetState = selectedDest,
                            transitionSpec = {
                                RelayMotionSpecs.directionalTabTransform(
                                    forward = targetState.ordinal >= initialState.ordinal,
                                    reducedMotion = reducedMotion,
                                    slideOffsetPx = slideOffsetPx,
                                )
                            },
                            label = "destination_content",
                        ) { dest ->
                            when (dest) {
                                Destination.STATUS -> StatusScreen(
                                    snapshot = snapshot,
                                    actionBusy = actionBusy,
                                    useTwoPane = useTwoPane,
                                    reducedMotion = reducedMotion,
                                    onSetArmed = onSetArmed,
                                    onKillSession = onKillSession,
                                    onRefresh = onRefresh,
                                    onOpenLinkDialog = { showLinkDialog = true },
                                    onSetP2pEnabled = onSetP2pEnabled,
                                    onStopP2pGroup = onStopP2pGroup,
                                    onRequestP2pPermissions = onRequestP2pPermissions,
                                    onReviveDaemonShell = onReviveDaemonShell,
                                    localAdbPort = localAdbPort,
                                    isLocalAdbPaired = isLocalAdbPaired,
                                    isShizukuAvailable = isShizukuAvailable,
                                    adbStatus = adbStatus,
                                    onPairWireless = onPairWireless,
                                    onStartNotificationPairing = onStartNotificationPairing,
                                    onResetAdbPairing = onResetAdbPairing,
                                    onToggleAutoDisableWifiAdb = onToggleAutoDisableWifiAdb,
                                )
                                Destination.CLIENTS -> ClientsScreen(
                                    snapshot = snapshot,
                                    actionBusy = actionBusy,
                                    reducedMotion = reducedMotion,
                                    onRefresh = onRefresh,
                                    onOpenLinkDialog = { showLinkDialog = true },
                                    onRequestRevoke = { clientFingerprintToRevoke = it.fingerprint },
                                )
                                Destination.AUDIT -> AuditScreen(
                                    snapshot = snapshot,
                                    filter = auditFilter,
                                    reducedMotion = reducedMotion,
                                    onFilterChange = { auditFilter = it },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    clientToRevoke?.let { target ->
        RevokeClientDialog(
            target = target,
            reducedMotion = reducedMotion,
            onDismiss = { clientFingerprintToRevoke = null },
            onConfirm = { client ->
                clientFingerprintToRevoke = null
                onRevokeClient(client)
            },
        )
    }

    if (showLinkDialog) {
        LinkDaemonDialog(
            initialPort = snapshot.adminPort,
            reducedMotion = reducedMotion,
            onDismiss = { showLinkDialog = false },
            onConfirm = { port, token ->
                showLinkDialog = false
                onSaveLinkConfig(port, token)
            },
        )
    }
}

internal object CompanionUiHelpers {
    private val EMAIL_REGEX = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

    fun parseValidPort(raw: String): Int? =
        raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    fun isValidEmail(raw: String): Boolean =
        EMAIL_REGEX.matches(raw.trim())

    fun formatActiveSessionSubtitle(label: String?, remoteIp: String?): String {
        val cleanLabel = label?.trim().orEmpty()
        val cleanIp = remoteIp?.trim().orEmpty()
        return when {
            cleanLabel.isNotEmpty() && cleanIp.isNotEmpty() -> "$cleanLabel ($cleanIp)"
            cleanLabel.isNotEmpty() -> cleanLabel
            cleanIp.isNotEmpty() -> cleanIp
            else -> "Authenticated client connected"
        }
    }
}

@Composable
private fun RefreshActionButton(
    refreshing: Boolean,
    enabled: Boolean,
    reducedMotion: Boolean,
    onClick: () -> Unit,
) {
    val rotation = remember { Animatable(0f) }

    LaunchedEffect(refreshing, reducedMotion) {
        if (reducedMotion) {
            rotation.snapTo(0f)
        } else if (refreshing) {
            while (true) {
                val nextTarget = rotation.value + 360f
                rotation.animateTo(
                    targetValue = nextTarget,
                    animationSpec = tween(durationMillis = 850, easing = LinearEasing),
                )
            }
        } else if (rotation.value % 360f != 0f) {
            val remainder = rotation.value % 360f
            val settleTarget = rotation.value + (360f - remainder)
            rotation.animateTo(
                targetValue = settleTarget,
                animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
            )
            rotation.snapTo(0f)
        }
    }

    IconButton(
        onClick = onClick,
        enabled = enabled,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_refresh),
            contentDescription = "Refresh status",
            modifier = Modifier.graphicsLayer {
                rotationZ = rotation.value
            },
        )
    }
}
