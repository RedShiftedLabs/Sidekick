package com.genymobile.scrcpy.companion.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColor
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.data.CompanionSnapshot
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.engine.localadb.LocalAdbLiveState
import com.genymobile.scrcpy.companion.engine.localadb.LocalAdbStatusSnapshot
import com.genymobile.scrcpy.companion.ui.CompanionUiHelpers
import com.genymobile.scrcpy.companion.ui.LivePulseDot
import com.genymobile.scrcpy.companion.ui.RelayMotionSpecs
import com.genymobile.scrcpy.companion.ui.components.DaemonTelemetrySection
import com.genymobile.scrcpy.companion.ui.components.ReadinessCard
import com.genymobile.scrcpy.companion.ui.components.SectionHeading
import com.genymobile.scrcpy.companion.ui.components.WirelessPairingDialog
import com.genymobile.scrcpy.companion.ui.pressScale
import com.genymobile.scrcpy.companion.ui.theme.RelayThemeTokens

private enum class BannerMode {
    UNLINKED,
    CONNECTING,
    OFFLINE,
    DISARMED,
    ARMED,
    ACTIVE,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StatusScreen(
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
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var showPairDialog by rememberSaveable { mutableStateOf(false) }
    var committedAdbPort by rememberSaveable(localAdbPort) { mutableStateOf(localAdbPort) }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }

    var batteryOptimizationIgnored by androidx.compose.runtime.remember {
        mutableStateOf(isIgnoringBatteryOptimizations(context))
    }
    var notificationsGranted by androidx.compose.runtime.remember {
        mutableStateOf(areNotificationsGranted(context))
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryOptimizationIgnored = isIgnoringBatteryOptimizations(context)
                notificationsGranted = areNotificationsGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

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

    val heroCard: @Composable () -> Unit = {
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .pressScale(enabled = !actionBusy, reducedMotion = reducedMotion),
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .pressScale(reducedMotion = reducedMotion),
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .pressScale(
                                        enabled = !snapshot.refreshing && !actionBusy,
                                        reducedMotion = reducedMotion,
                                    ),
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

    val readinessSection: @Composable () -> Unit = {
        ReadinessCard(
            snapshot = snapshot,
            adbStatus = adbStatus,
            localAdbPort = committedAdbPort,
            isShizukuAvailable = isShizukuAvailable,
            batteryOptimizationIgnored = batteryOptimizationIgnored,
            notificationsGranted = notificationsGranted,
            actionBusy = actionBusy,
            reducedMotion = reducedMotion,
            onOpenLinkDialog = onOpenLinkDialog,
            onRefresh = onRefresh,
            onReviveDaemon = { onReviveDaemonShell(committedAdbPort) },
            onOpenPairDialog = { showPairDialog = true },
            onRequestBatteryUnrestricted = { requestBatteryUnrestricted(context) },
            onOpenNotificationSettings = { openNotificationSettings(context) },
        )
    }

    val daemonRecoverySection: @Composable () -> Unit = {
        val shizukuText = if (isShizukuAvailable) "Shizuku active" else "Shizuku idle"
        val adbText = when (adbStatus.liveState) {
            LocalAdbLiveState.TLS_ACTIVE -> "Wireless ADB active (${adbStatus.activeTlsPort})"
            LocalAdbLiveState.TCP_5555 -> "Legacy ADB active ($committedAdbPort)"
            LocalAdbLiveState.WIFI_DEBUG_OFF -> if (adbStatus.hasWriteSecureSettings) {
                "Paired • Auto-toggle ready"
            } else {
                "Paired • Wireless debugging off"
            }
            LocalAdbLiveState.UNPAIRED -> "Not paired yet"
        }
        val showPairPrimary = adbStatus.liveState == LocalAdbLiveState.UNPAIRED && !isShizukuAvailable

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
                            onClick = {
                                if (showPairPrimary) {
                                    showPairDialog = true
                                } else {
                                    onReviveDaemonShell(committedAdbPort)
                                }
                            },
                            enabled = !actionBusy,
                            modifier = Modifier
                                .weight(1f)
                                .pressScale(enabled = !actionBusy, reducedMotion = reducedMotion),
                        ) {
                            Text(
                                text = if (showPairPrimary) "Pair Wireless Debugging" else "Revive daemon",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = { showPairDialog = true },
                            enabled = !actionBusy,
                            modifier = Modifier.pressScale(enabled = !actionBusy, reducedMotion = reducedMotion),
                        ) {
                            Text(if (adbStatus.isPaired) "Wireless" else "Options")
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .pressScale(reducedMotion = reducedMotion),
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
                                    .pressScale(reducedMotion = reducedMotion),
                            ) {
                                Text("Stop temporary P2P group")
                            }
                        }
                    }
                }
            }
        }
    }

    val advancedDrawer: @Composable () -> Unit = {
        val chevronAngle by animateFloatAsState(
            targetValue = if (advancedExpanded) 180f else 0f,
            animationSpec = if (reducedMotion) tween(0) else tween(180),
            label = "advanced_chevron",
        )
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier
                    .fillMaxWidth()
                    .pressScale(reducedMotion = reducedMotion)
                    .clip(MaterialTheme.shapes.large)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (advancedExpanded) "Collapse advanced controls" else "Expand advanced controls",
                    ) { advancedExpanded = !advancedExpanded },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Advanced",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Daemon recovery, Wireless P2P & posture telemetry",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        painter = painterResource(R.drawable.ic_expand_more),
                        contentDescription = if (advancedExpanded) "Collapse advanced" else "Expand advanced",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(20.dp)
                            .graphicsLayer { rotationZ = chevronAngle },
                    )
                }
            }

            AnimatedVisibility(
                visible = advancedExpanded,
                enter = RelayMotionSpecs.expandEnter(reducedMotion),
                exit = RelayMotionSpecs.shrinkExit(reducedMotion),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    daemonRecoverySection()
                    p2pSection()
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DaemonTelemetrySection(snapshot = snapshot)
                }
            }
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
                heroCard()
                readinessSection()
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                advancedDrawer()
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
            heroCard()
            readinessSection()
            advancedDrawer()
            Spacer(Modifier.height(8.dp))
        }
    }

    if (showPairDialog) {
        WirelessPairingDialog(
            initialPort = committedAdbPort,
            adbStatus = adbStatus,
            reducedMotion = reducedMotion,
            onDismiss = { showPairDialog = false },
            onStartNotificationPairing = {
                showPairDialog = false
                onStartNotificationPairing()
            },
            onPairCode = { code, manualPort ->
                showPairDialog = false
                onPairWireless(code, manualPort)
            },
            onConnectLegacyPort = { validPort ->
                committedAdbPort = validPort
                showPairDialog = false
                onReviveDaemonShell(validPort)
            },
            onToggleAutoDisableWifiAdb = onToggleAutoDisableWifiAdb,
            onResetAdbPairing = {
                showPairDialog = false
                onResetAdbPairing()
            },
        )
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    val pm = context.getSystemService(PowerManager::class.java) ?: return true
    return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
}

private fun areNotificationsGranted(context: Context): Boolean {
    if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }
    return true
}

private fun requestBatteryUnrestricted(context: Context) {
    val pkgUri = Uri.parse("package:${context.packageName}")
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(direct) }
        .onFailure { runCatching { context.startActivity(fallback) } }
}

private fun openNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}
