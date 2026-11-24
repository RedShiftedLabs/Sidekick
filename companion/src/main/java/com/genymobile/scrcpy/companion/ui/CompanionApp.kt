package com.genymobile.scrcpy.companion.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColor
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.auth.GoogleUserProfile
import com.genymobile.scrcpy.companion.cloud.CloudSyncSnapshot
import com.genymobile.scrcpy.companion.cloud.CloudSyncStatus
import com.genymobile.scrcpy.companion.data.AdminConfig
import com.genymobile.scrcpy.companion.data.AdminProtocol
import com.genymobile.scrcpy.companion.data.AuditEntry
import com.genymobile.scrcpy.companion.data.AuditFilter
import com.genymobile.scrcpy.companion.data.CompanionSnapshot
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.data.PairedClient
import com.genymobile.scrcpy.companion.ui.theme.RelayThemeTokens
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

private enum class BannerMode {
    UNLINKED,
    CONNECTING,
    OFFLINE,
    DISARMED,
    ARMED,
    ACTIVE,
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
                                transitionSpec = {
                                    if (reducedMotion) {
                                        fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                                    } else {
                                        fadeIn(tween(180)) togetherWith fadeOut(tween(120))
                                    }
                                },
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
                                if (reducedMotion) {
                                    fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                                } else {
                                    val forward = targetState.ordinal >= initialState.ordinal
                                    val enterSlide = slideInHorizontally(
                                        animationSpec = tween(220),
                                        initialOffsetX = { if (forward) slideOffsetPx else -slideOffsetPx },
                                    ) + fadeIn(tween(220))
                                    val exitSlide = slideOutHorizontally(
                                        animationSpec = tween(160),
                                        targetOffsetX = { if (forward) -slideOffsetPx / 2 else slideOffsetPx / 2 },
                                    ) + fadeOut(tween(140))
                                    enterSlide togetherWith exitSlide
                                }
                            },
                            label = "destination_content",
                        ) { dest ->
                            when (dest) {
                                Destination.STATUS -> StatusDestination(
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
                                    reducedMotion = reducedMotion,
                                    onRefresh = onRefresh,
                                    onOpenLinkDialog = { showLinkDialog = true },
                                    onRequestRevoke = { clientFingerprintToRevoke = it.fingerprint },
                                )
                                Destination.AUDIT -> AuditDestination(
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
        AlertDialog(
            onDismissRequest = { clientFingerprintToRevoke = null },
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusDestination(
    snapshot: CompanionSnapshot,
    actionBusy: Boolean,
    useTwoPane: Boolean,
    reducedMotion: Boolean,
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
    var googleEmailInitial by rememberSaveable { mutableStateOf("") }
    var showPairDialog by rememberSaveable { mutableStateOf(false) }
    var committedAdbPort by rememberSaveable(localAdbPort) { mutableStateOf(localAdbPort) }

    val status = snapshot.status
    val activeSession = status?.activeSession
    val semanticColors = RelayThemeTokens.semanticColors

    val bannerMode = when {
        snapshot.connectionState == ConnectionState.UNLINKED -> BannerMode.UNLINKED
        snapshot.connectionState == ConnectionState.OFFLINE -> BannerMode.OFFLINE
        status == null -> BannerMode.CONNECTING
        activeSession != null -> BannerMode.ACTIVE
        status.armed -> BannerMode.ARMED
        else -> BannerMode.DISARMED
    }

    val primaryBanner: @Composable () -> Unit = {
        val bannerTransition = updateTransition(targetState = bannerMode, label = "hero_banner")
        val containerColor by bannerTransition.animateColor(
            transitionSpec = {
                if (reducedMotion) tween(0) else RelayMotionSpecs.colorSpring
            },
            label = "hero_container_color",
        ) { mode ->
            when (mode) {
                BannerMode.ACTIVE -> semanticColors.successContainer
                BannerMode.ARMED -> MaterialTheme.colorScheme.secondaryContainer
                BannerMode.DISARMED,
                BannerMode.CONNECTING,
                BannerMode.OFFLINE,
                BannerMode.UNLINKED,
                -> MaterialTheme.colorScheme.surfaceContainerHigh
            }
        }
        val contentColor by bannerTransition.animateColor(
            transitionSpec = {
                if (reducedMotion) tween(0) else RelayMotionSpecs.colorSpring
            },
            label = "hero_content_color",
        ) { mode ->
            when (mode) {
                BannerMode.ACTIVE -> semanticColors.onSuccessContainer
                BannerMode.ARMED -> MaterialTheme.colorScheme.onSecondaryContainer
                BannerMode.DISARMED,
                BannerMode.CONNECTING,
                BannerMode.OFFLINE,
                BannerMode.UNLINKED,
                -> MaterialTheme.colorScheme.onSurface
            }
        }

        val statusIcon = when (bannerMode) {
            BannerMode.ACTIVE -> R.drawable.ic_cast_connected
            BannerMode.ARMED -> R.drawable.ic_shield_lock
            BannerMode.OFFLINE -> R.drawable.ic_warning
            BannerMode.DISARMED,
            BannerMode.CONNECTING,
            BannerMode.UNLINKED,
            -> R.drawable.ic_shield_off
        }

        val headline = when (bannerMode) {
            BannerMode.UNLINKED -> "Daemon not linked"
            BannerMode.OFFLINE -> "Daemon offline"
            BannerMode.CONNECTING -> "Connecting…"
            BannerMode.ACTIVE -> "Mirroring active"
            BannerMode.ARMED -> "Armed & listening"
            BannerMode.DISARMED -> "Kill switch on"
        }

        val subtitle = when (bannerMode) {
            BannerMode.UNLINKED ->
                "Pair over USB from your Mac or enter the local link token."
            BannerMode.OFFLINE ->
                snapshot.lastError ?: "Start the persistent TLS daemon via USB or shell recovery."
            BannerMode.CONNECTING ->
                "Checking local control plane on 127.0.0.1:${snapshot.adminPort}."
            BannerMode.ACTIVE ->
                CompanionUiHelpers.formatActiveSessionSubtitle(
                    activeSession?.label,
                    activeSession?.remoteIp,
                )
            BannerMode.ARMED ->
                "Accepting USB-paired TLS 1.3 clients only. Unpaired peers are blocked and logged."
            BannerMode.DISARMED ->
                "All incoming connections are rejected and mDNS discovery is paused."
        }

        Surface(
            color = containerColor,
            contentColor = contentColor,
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (reducedMotion) Modifier
                    else Modifier.animateContentSize(animationSpec = RelayMotionSpecs.contentSizeSpring),
                ),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(
                                when (bannerMode) {
                                    BannerMode.OFFLINE -> MaterialTheme.colorScheme.errorContainer
                                    BannerMode.DISARMED -> semanticColors.warningContainer
                                    else -> contentColor.copy(alpha = 0.14f)
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        AnimatedContent(
                            targetState = statusIcon,
                            transitionSpec = {
                                if (reducedMotion) {
                                    fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                                } else {
                                    (fadeIn(tween(200)) + scaleIn(initialScale = 0.85f)) togetherWith
                                        (fadeOut(tween(120)) + scaleOut(targetScale = 0.9f))
                                }
                            },
                            label = "hero_icon",
                        ) { icon ->
                            Icon(
                                painter = painterResource(icon),
                                contentDescription = null,
                                tint = when (bannerMode) {
                                    BannerMode.OFFLINE -> MaterialTheme.colorScheme.onErrorContainer
                                    BannerMode.DISARMED -> semanticColors.onWarningContainer
                                    else -> contentColor
                                },
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = headline,
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier
                                    .align(Alignment.CenterVertically)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            AnimatedVisibility(
                                visible = bannerMode == BannerMode.ACTIVE,
                                enter = if (reducedMotion) fadeIn(tween(0)) else fadeIn(tween(180)) + scaleIn(initialScale = 0.9f),
                                exit = if (reducedMotion) fadeOut(tween(0)) else fadeOut(tween(120)) + scaleOut(targetScale = 0.9f),
                                modifier = Modifier.align(Alignment.CenterVertically),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(semanticColors.success)
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                ) {
                                    LivePulseDot(
                                        color = semanticColors.onSuccess,
                                        animate = !reducedMotion,
                                        dotSize = 6.dp,
                                    )
                                    Text(
                                        text = "LIVE",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = semanticColors.onSuccess,
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = contentColor.copy(alpha = 0.88f),
                        )

                        if (activeSession != null && activeSession.fingerprintPrefix.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "Key ${activeSession.fingerprintPrefix}",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = contentColor.copy(alpha = 0.80f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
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

                AnimatedVisibility(
                    visible = activeSession != null ||
                        snapshot.connectionState == ConnectionState.UNLINKED ||
                        snapshot.connectionState == ConnectionState.OFFLINE,
                    enter = if (reducedMotion) {
                        fadeIn(tween(0))
                    } else {
                        fadeIn(tween(200)) + expandVertically(
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioLowBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                        )
                    },
                    exit = if (reducedMotion) {
                        fadeOut(tween(0))
                    } else {
                        fadeOut(tween(150)) + shrinkVertically()
                    },
                ) {
                    when {
                        activeSession != null -> {
                            FilledTonalButton(
                                onClick = onKillSession,
                                enabled = !actionBusy,
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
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
                                Icon(
                                    painter = painterResource(R.drawable.ic_key),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Link local daemon")
                            }
                        }
                        snapshot.connectionState == ConnectionState.OFFLINE -> {
                            FilledTonalButton(
                                onClick = onRefresh,
                                enabled = !snapshot.refreshing && !actionBusy,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_refresh),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Retry connection")
                            }
                        }
                    }
                }
            }
        }
    }

    val googleCloudSection: @Composable () -> Unit = {
        val isSignedIn = googleUser != null && !googleUser.email.contains("mirrorguard.local")

        Column(modifier = Modifier.fillMaxWidth()) {
            SectionHeading("Cloud sync")
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (reducedMotion) Modifier
                        else Modifier.animateContentSize(animationSpec = RelayMotionSpecs.contentSizeSpring),
                    ),
            ) {
                AnimatedContent(
                    targetState = isSignedIn,
                    transitionSpec = {
                        if (reducedMotion) {
                            fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                        } else {
                            fadeIn(tween(200)) togetherWith fadeOut(tween(140))
                        }
                    },
                    label = "cloud_auth_state",
                ) { signedIn ->
                    Column(
                        modifier = Modifier.padding(16.dp),
                    ) {
                        if (signedIn && googleUser != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.secondaryContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = googleUser.displayName.take(1).uppercase(),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = googleUser.displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = googleUser.email,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            Spacer(Modifier.height(10.dp))

                            val (statusColor, syncText) = when (cloudSnapshot.status) {
                                CloudSyncStatus.SYNCED -> semanticColors.success to
                                    "Cloud synced • ${cloudSnapshot.syncedDevicesCount} peer ${if (cloudSnapshot.syncedDevicesCount == 1) "device" else "devices"}"
                                CloudSyncStatus.CONNECTING -> semanticColors.warning to
                                    "Connecting to cloud sync…"
                                CloudSyncStatus.OFFLINE -> MaterialTheme.colorScheme.outline to
                                    "Cloud offline • Local mTLS active"
                                CloudSyncStatus.ERROR -> MaterialTheme.colorScheme.error to
                                    (cloudSnapshot.errorMessage ?: "Sync error")
                                CloudSyncStatus.DISABLED -> MaterialTheme.colorScheme.outline to
                                    "Cloud sync inactive"
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                LivePulseDot(
                                    color = statusColor,
                                    animate = cloudSnapshot.status == CloudSyncStatus.CONNECTING && !reducedMotion,
                                    dotSize = 8.dp,
                                )
                                Text(
                                    text = syncText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            AnimatedVisibility(
                                visible = cloudSnapshot.peerDevices.isNotEmpty(),
                                enter = RelayMotionSpecs.expandEnter(reducedMotion),
                                exit = RelayMotionSpecs.shrinkExit(reducedMotion),
                            ) {
                                Text(
                                    text = "Paired peers: " + cloudSnapshot.peerDevices.joinToString { it.deviceName },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }

                            Spacer(Modifier.height(10.dp))
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Spacer(Modifier.height(4.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    onClick = {
                                        googleEmailInitial = googleUser.email
                                        showGoogleEmailDialog = true
                                    },
                                    enabled = !actionBusy,
                                ) {
                                    Text("Switch account")
                                }
                                TextButton(
                                    onClick = onSignOutGoogle,
                                    enabled = !actionBusy,
                                ) {
                                    Text("Sign out")
                                }
                            }
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_cloud),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                                Text(
                                    text = "Connect a Google account to sync public keys and discover Relay on your Mac over the network.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = onSignInGoogle,
                                    enabled = !actionBusy,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = "Choose account",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        googleEmailInitial = ""
                                        showGoogleEmailDialog = true
                                    },
                                    enabled = !actionBusy,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = "Enter email",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val daemonRecoverySection: @Composable () -> Unit = {
        val shizukuText = if (isShizukuAvailable) "Shizuku active" else "Shizuku idle"
        val adbText = if (isLocalAdbPaired) "ADB paired ($committedAdbPort)" else "ADB ready ($committedAdbPort)"

        Column(modifier = Modifier.fillMaxWidth()) {
            SectionHeading("Daemon recovery")
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_terminal),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Local shell engine",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "$adbText • $shizukuText",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFeatureSettings = "tnum",
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        FilledTonalButton(
                            onClick = { onReviveDaemonShell(committedAdbPort) },
                            enabled = !actionBusy,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = "Revive daemon",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = { showPairDialog = true },
                            enabled = !actionBusy,
                        ) {
                            Text("Port $committedAdbPort")
                        }
                    }
                }
            }
        }
    }

    val p2pSection: @Composable () -> Unit = {
        val p2p = snapshot.p2p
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

        Column(modifier = Modifier.fillMaxWidth()) {
            SectionHeading("Wireless P2P")
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (reducedMotion) Modifier
                        else Modifier.animateContentSize(animationSpec = RelayMotionSpecs.contentSizeSpring),
                    ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        p2p.groupActive -> semanticColors.successContainer
                                        p2p.advertising -> MaterialTheme.colorScheme.secondaryContainer
                                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_wifi_tethering),
                                contentDescription = null,
                                tint = when {
                                    p2p.groupActive -> semanticColors.onSuccessContainer
                                    p2p.advertising -> MaterialTheme.colorScheme.onSecondaryContainer
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Signed BLE standby",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = p2pStateText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (p2p.paired) {
                            Switch(
                                checked = p2p.enabled,
                                onCheckedChange = onSetP2pEnabled,
                                enabled = !actionBusy,
                                modifier = Modifier.semantics {
                                    contentDescription = "Enable routerless BLE Wi-Fi P2P standby"
                                },
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = p2pWarning != null,
                        enter = RelayMotionSpecs.expandEnter(reducedMotion),
                        exit = RelayMotionSpecs.shrinkExit(reducedMotion),
                    ) {
                        val warningText = if (p2p.advertising) "Last P2P wake error: $p2pWarning" else p2pWarning.orEmpty()
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(MaterialTheme.colorScheme.errorContainer)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_warning),
                                contentDescription = "P2P warning",
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = warningText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = (p2p.paired && p2p.enabled && !p2p.permissionsGranted) || p2p.groupActive,
                        enter = RelayMotionSpecs.expandEnter(reducedMotion),
                        exit = RelayMotionSpecs.shrinkExit(reducedMotion),
                    ) {
                        if (p2p.paired && p2p.enabled && !p2p.permissionsGranted) {
                            FilledTonalButton(
                                onClick = onRequestP2pPermissions,
                                modifier = Modifier.fillMaxWidth(),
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
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Stop temporary P2P group")
                            }
                        }
                    }
                }
            }
        }
    }

    val telemetrySection: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
            SectionHeading("Daemon posture")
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
                daemonRecoverySection()
                p2pSection()
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                googleCloudSection()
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
            daemonRecoverySection()
            p2pSection()
            telemetrySection()
            Spacer(Modifier.height(8.dp))
        }
    }

    if (showPairDialog) {
        LocalAdbPortDialog(
            initialPort = committedAdbPort,
            onDismiss = { showPairDialog = false },
            onConfirm = { validPort ->
                committedAdbPort = validPort
                showPairDialog = false
                onReviveDaemonShell(validPort)
            },
        )
    }

    if (showGoogleEmailDialog) {
        GoogleEmailDialog(
            initialEmail = googleEmailInitial,
            onDismiss = { showGoogleEmailDialog = false },
            onConfirm = { validEmail ->
                showGoogleEmailDialog = false
                onSignInWithEmail(validEmail)
            },
        )
    }
}

@Composable
private fun LocalAdbPortDialog(
    initialPort: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var portText by rememberSaveable { mutableStateOf(initialPort.toString()) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    val portFocusRequester = remember { FocusRequester() }

    val parsedPort = CompanionUiHelpers.parseValidPort(portText)
    val portError = submitted && parsedPort == null

    fun submit() {
        submitted = true
        val valid = CompanionUiHelpers.parseValidPort(portText)
        if (valid == null) {
            portFocusRequester.requestFocus()
        } else {
            onConfirm(valid)
        }
    }

    AlertDialog(
        modifier = Modifier.imePadding(),
        onDismissRequest = onDismiss,
        title = { Text("Local ADB port") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Enter the local adbd port (default 5555, or from Developer Options -> Wireless Debugging):",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it },
                    label = { Text("Port") },
                    supportingText = {
                        Text(if (portError) "Enter a port from 1 to 65535" else "Loopback TCP port (1–65535)")
                    },
                    isError = portError,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(portFocusRequester),
                )
            }
        },
        confirmButton = {
            Button(onClick = { submit() }) {
                Text("Connect & revive")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun GoogleEmailDialog(
    initialEmail: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var emailText by rememberSaveable { mutableStateOf(initialEmail) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    val emailFocusRequester = remember { FocusRequester() }

    val trimmed = emailText.trim()
    val emailError = submitted && !CompanionUiHelpers.isValidEmail(trimmed)

    fun submit() {
        submitted = true
        if (!CompanionUiHelpers.isValidEmail(emailText)) {
            emailFocusRequester.requestFocus()
        } else {
            onConfirm(emailText.trim())
        }
    }

    AlertDialog(
        modifier = Modifier.imePadding(),
        onDismissRequest = onDismiss,
        title = { Text("Connect Google account") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Enter your Google Account email address to synchronize Relay with your Mac:",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = emailText,
                    onValueChange = { emailText = it },
                    label = { Text("Google email") },
                    placeholder = { Text("name@gmail.com") },
                    supportingText = {
                        if (emailError) {
                            Text("Enter a valid email address (for example, name@gmail.com)")
                        }
                    },
                    isError = emailError,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Email,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(emailFocusRequester),
                )
            }
        },
        confirmButton = {
            Button(onClick = { submit() }) {
                Text("Connect")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .padding(horizontal = 4.dp, vertical = 8.dp)
            .semantics { heading() },
    )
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
                    fontFeatureSettings = "tnum",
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
    reducedMotion: Boolean,
    onRefresh: () -> Unit,
    onOpenLinkDialog: () -> Unit,
    onRequestRevoke: (PairedClient) -> Unit,
) {
    val semanticColors = RelayThemeTokens.semanticColors

    if (snapshot.connectionState != ConnectionState.ONLINE) {
        when (snapshot.connectionState) {
            ConnectionState.UNLINKED -> EmptyStateBlock(
                iconRes = R.drawable.ic_devices,
                title = "Companion not linked",
                body = "Connect to the local TLS daemon to inspect or revoke USB-paired clients.",
                actionLabel = "Link local daemon",
                onAction = onOpenLinkDialog,
            )
            ConnectionState.CONNECTING -> EmptyStateBlock(
                iconRes = R.drawable.ic_devices,
                title = "Connecting to daemon…",
                body = "Checking local control plane on 127.0.0.1:${snapshot.adminPort}.",
            )
            ConnectionState.OFFLINE -> EmptyStateBlock(
                iconRes = R.drawable.ic_devices,
                title = "Daemon offline",
                body = "Connect to the local TLS daemon to inspect or revoke USB-paired clients.",
                actionLabel = "Retry connection",
                onAction = onRefresh,
            )
            ConnectionState.ONLINE -> Unit
        }
        return
    }

    if (snapshot.clients.isEmpty()) {
        EmptyStateBlock(
            iconRes = R.drawable.ic_devices,
            title = "No paired clients",
            body = "No devices are paired yet. Plug in via USB and pair from your Mac to authorize a device.",
        )
        return
    }

    val activeFpPrefix = snapshot.status?.activeSession?.fingerprintPrefix.orEmpty()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
        itemsIndexed(snapshot.clients, key = { _, client -> client.fingerprint }) { index, client ->
            val isActive = activeFpPrefix.isNotEmpty() && client.fingerprint.startsWith(activeFpPrefix)
            Column(
                modifier = if (reducedMotion) Modifier else Modifier.animateItem(),
            ) {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isActive) {
                                        semanticColors.successContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (isActive) R.drawable.ic_cast_connected else R.drawable.ic_devices,
                                ),
                                contentDescription = null,
                                tint = if (isActive) {
                                    semanticColors.onSuccessContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    },
                    headlineContent = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = client.label,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (isActive) {
                                Box(
                                    modifier = Modifier
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(semanticColors.successContainer)
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = "Active",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = semanticColors.onSuccessContainer,
                                    )
                                }
                            }
                        }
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
                if (index < snapshot.clients.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun AuditDestination(
    snapshot: CompanionSnapshot,
    filter: AuditFilter,
    reducedMotion: Boolean,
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
                painter = painterResource(R.drawable.ic_check),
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

        AnimatedContent(
            targetState = filtered.isEmpty(),
            transitionSpec = {
                if (reducedMotion) {
                    fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                } else {
                    fadeIn(tween(180)) togetherWith fadeOut(tween(120))
                }
            },
            modifier = Modifier.weight(1f),
            label = "audit_empty_or_list",
        ) { isEmpty ->
            if (isEmpty) {
                val (emptyTitle, emptyBody) = when {
                    snapshot.auditEntries.isEmpty() && snapshot.connectionState == ConnectionState.UNLINKED ->
                        "Companion not linked" to "Link the local daemon to record and inspect connection events."
                    snapshot.auditEntries.isEmpty() && snapshot.connectionState == ConnectionState.OFFLINE ->
                        "Daemon offline" to "Audit events will appear once the companion reconnects to the daemon."
                    snapshot.auditEntries.isEmpty() && snapshot.connectionState == ConnectionState.CONNECTING ->
                        "Loading audit log…" to "Fetching recent connection and security events."
                    else ->
                        "No matching events" to "Connection attempts, active sessions, kill switch changes, and revocations appear here with timestamps."
                }
                EmptyStateBlock(
                    iconRes = R.drawable.ic_history,
                    title = emptyTitle,
                    body = emptyBody,
                )
            } else {
                val timeFormatter = remember { SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()) }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    itemsIndexed(filtered, key = { _, entry -> entry.id }) { index, entry ->
                        Column(
                            modifier = if (reducedMotion) Modifier else Modifier.animateItem(),
                        ) {
                            AuditEntryRow(
                                entry = entry,
                                timeText = timeFormatter.format(Date(entry.timestampMs)),
                            )
                            if (index < filtered.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class AuditVisual(
    @param:DrawableRes val iconRes: Int,
    val badgeBg: Color,
    val iconTint: Color,
    val title: String,
)

@Composable
private fun AuditEntryRow(entry: AuditEntry, timeText: String) {
    val semanticColors = RelayThemeTokens.semanticColors
    val visual = when (entry.type) {
        "SESSION_START" -> AuditVisual(
            R.drawable.ic_cast_connected,
            semanticColors.successContainer,
            semanticColors.onSuccessContainer,
            "Session started",
        )
        "SESSION_END" -> AuditVisual(
            R.drawable.ic_check_circle,
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "Session ended",
        )
        "SESSION_KILLED" -> AuditVisual(
            R.drawable.ic_stop_circle,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Session terminated",
        )
        "REJECTED_UNPAIRED" -> AuditVisual(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Blocked: unpaired key",
        )
        "REJECTED_DISARMED" -> AuditVisual(
            R.drawable.ic_shield_off,
            semanticColors.warningContainer,
            semanticColors.onWarningContainer,
            "Blocked: daemon disarmed",
        )
        "REJECTED_RATE_LIMIT" -> AuditVisual(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Blocked: rate limited",
        )
        "REJECTED_HANDSHAKE" -> AuditVisual(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Blocked: TLS handshake failed",
        )
        "REJECTED_ROLE" -> AuditVisual(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Blocked: invalid stream role",
        )
        "ARMED" -> AuditVisual(
            R.drawable.ic_shield_lock,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            "Daemon armed",
        )
        "DISARMED" -> AuditVisual(
            R.drawable.ic_shield_off,
            semanticColors.warningContainer,
            semanticColors.onWarningContainer,
            "Kill switch engaged",
        )
        "CLIENT_REVOKED" -> AuditVisual(
            R.drawable.ic_delete,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Client revoked",
        )
        "ADMIN_AUTH_FAILED" -> AuditVisual(
            R.drawable.ic_warning,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Blocked: local admin auth failed",
        )
        else -> AuditVisual(
            R.drawable.ic_history,
            MaterialTheme.colorScheme.surfaceContainerHigh,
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
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(visual.badgeBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(visual.iconRes),
                    contentDescription = null,
                    tint = visual.iconTint,
                    modifier = Modifier.size(18.dp),
                )
            }
        },
        headlineContent = {
            Text(text = visual.title, style = MaterialTheme.typography.titleSmall)
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = metaParts.joinToString(" • "),
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (entry.detail.isNotBlank() && !entry.detail.equals(visual.title, ignoreCase = true)) {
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
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(30.dp),
            )
        }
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
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(20.dp))
            FilledTonalButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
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

    val parsedPort = CompanionUiHelpers.parseValidPort(portText)
    val portError = submitted && parsedPort == null
    val tokenError = submitted && !AdminProtocol.isValidToken(tokenText)

    fun submit() {
        submitted = true
        val p = CompanionUiHelpers.parseValidPort(portText)
        val tokenOk = AdminProtocol.isValidToken(tokenText)
        when {
            p == null -> portFocusRequester.requestFocus()
            !tokenOk -> tokenFocusRequester.requestFocus()
            else -> onConfirm(p, tokenText.trim())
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
                        TextButton(
                            onClick = { tokenVisible = !tokenVisible },
                            modifier = Modifier.semantics {
                                contentDescription = if (tokenVisible) "Hide companion token" else "Show companion token"
                            },
                        ) {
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
