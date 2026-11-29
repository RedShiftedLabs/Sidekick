package com.genymobile.scrcpy.companion.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.data.CompanionSnapshot
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.engine.localadb.LocalAdbLiveState
import com.genymobile.scrcpy.companion.engine.localadb.LocalAdbStatusSnapshot
import com.genymobile.scrcpy.companion.ui.RelayMotionSpecs
import com.genymobile.scrcpy.companion.ui.pressScale
import com.genymobile.scrcpy.companion.ui.theme.RelayThemeTokens

private data class ReadinessStepModel(
    val stepNumber: Int,
    val title: String,
    val summary: String,
    val passed: Boolean,
    val detail: String,
    val primaryActionLabel: String?,
    val onPrimaryAction: (() -> Unit)?,
    val secondaryActionLabel: String? = null,
    val onSecondaryAction: (() -> Unit)? = null,
)

/**
 * 3-step progressive disclosure readiness checklist:
 *  1. Daemon Link
 *  2. Wireless Pairing
 *  3. Background Reliability
 *
 * Automatically collapses into a compact "All Systems Ready" pill when all checks pass.
 */
@Composable
internal fun ReadinessCard(
    snapshot: CompanionSnapshot,
    adbStatus: LocalAdbStatusSnapshot,
    localAdbPort: Int,
    isShizukuAvailable: Boolean,
    batteryOptimizationIgnored: Boolean,
    notificationsGranted: Boolean,
    actionBusy: Boolean,
    reducedMotion: Boolean,
    onOpenLinkDialog: () -> Unit,
    onRefresh: () -> Unit,
    onReviveDaemon: () -> Unit,
    onOpenPairDialog: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val semanticColors = RelayThemeTokens.semanticColors
    var expandedWhenReady by rememberSaveable { mutableStateOf(false) }
    var manuallySelectedStep by rememberSaveable { mutableStateOf<Int?>(null) }

    val daemonReady = snapshot.connectionState == ConnectionState.ONLINE
    val wirelessReady = adbStatus.isPaired || isShizukuAvailable
    val backgroundReady = batteryOptimizationIgnored && notificationsGranted

    val steps = listOf(
        ReadinessStepModel(
            stepNumber = 1,
            title = "Daemon Link",
            summary = when (snapshot.connectionState) {
                ConnectionState.ONLINE -> "Connected on 127.0.0.1:${snapshot.adminPort}"
                ConnectionState.CONNECTING -> "Checking 127.0.0.1:${snapshot.adminPort}…"
                ConnectionState.OFFLINE -> "Token saved, daemon offline on 127.0.0.1:${snapshot.adminPort}"
                ConnectionState.UNLINKED -> "Not linked yet"
            },
            passed = daemonReady,
            detail = when (snapshot.connectionState) {
                ConnectionState.UNLINKED ->
                    "Pair over USB from your Mac or enter the loopback link token manually."
                ConnectionState.OFFLINE ->
                    if (wirelessReady) {
                        "Revive the local TLS daemon directly on-device or retry the loopback check."
                    } else {
                        "Start the persistent daemon over USB from your Mac, or retry the loopback check."
                    }
                else -> "Loopback control plane verified."
            },
            primaryActionLabel = when (snapshot.connectionState) {
                ConnectionState.UNLINKED -> "Link local daemon"
                ConnectionState.OFFLINE -> if (wirelessReady) "Revive daemon" else "Retry connection"
                else -> null
            },
            onPrimaryAction = when (snapshot.connectionState) {
                ConnectionState.UNLINKED -> onOpenLinkDialog
                ConnectionState.OFFLINE -> if (wirelessReady) onReviveDaemon else onRefresh
                else -> null
            },
            secondaryActionLabel = if (snapshot.connectionState == ConnectionState.OFFLINE && wirelessReady) {
                "Retry"
            } else {
                null
            },
            onSecondaryAction = if (snapshot.connectionState == ConnectionState.OFFLINE && wirelessReady) {
                onRefresh
            } else {
                null
            },
        ),
        ReadinessStepModel(
            stepNumber = 2,
            title = "Wireless Pairing",
            summary = when {
                isShizukuAvailable && adbStatus.isPaired -> "Wireless ADB paired & Shizuku active"
                isShizukuAvailable -> "Shizuku shell engine active"
                adbStatus.liveState == LocalAdbLiveState.TLS_ACTIVE ->
                    "Wireless ADB active (port ${adbStatus.activeTlsPort})"
                adbStatus.liveState == LocalAdbLiveState.TCP_5555 ->
                    "Local ADB ready (port $localAdbPort)"
                adbStatus.isPaired ->
                    if (adbStatus.hasWriteSecureSettings) "Paired • Auto-toggle ready" else "Paired for daemon revival"
                else -> "Not paired yet"
            },
            passed = wirelessReady,
            detail = "Pair once with Android Wireless debugging so Sidekick can revive the daemon after reboots without a Mac.",
            primaryActionLabel = if (wirelessReady) "Options" else "Pair Wireless Debugging",
            onPrimaryAction = onOpenPairDialog,
        ),
        ReadinessStepModel(
            stepNumber = 3,
            title = "Background Reliability",
            summary = when {
                !batteryOptimizationIgnored -> "Battery optimization can pause monitor"
                !notificationsGranted -> "Notification permission disabled"
                else -> "Unrestricted battery & alerts active"
            },
            passed = backgroundReady,
            detail = when {
                !batteryOptimizationIgnored ->
                    "Allow unrestricted background battery usage so the TLS monitor and BLE standby stay responsive."
                !notificationsGranted ->
                    "Allow notifications for active session controls, blocked-client alerts, and file transfers."
                else -> "Background service exemption and alert channels verified."
            },
            primaryActionLabel = when {
                !batteryOptimizationIgnored -> "Allow unrestricted"
                !notificationsGranted -> "Enable notifications"
                else -> null
            },
            onPrimaryAction = when {
                !batteryOptimizationIgnored -> onRequestBatteryUnrestricted
                !notificationsGranted -> onOpenNotificationSettings
                else -> null
            },
        ),
    )

    val passedCount = steps.count { it.passed }
    val allReady = passedCount == steps.size
    val showCollapsedPill = allReady && !expandedWhenReady
    val firstIncompleteStep = steps.firstOrNull { !it.passed }?.stepNumber
    val activeStepNumber = manuallySelectedStep ?: firstIncompleteStep

    AnimatedContent(
        targetState = showCollapsedPill,
        transitionSpec = {
            if (reducedMotion) {
                fadeIn(tween(0)) togetherWith fadeOut(tween(0))
            } else {
                (fadeIn(tween(200)) + expandVertically(animationSpec = RelayMotionSpecs.contentSizeSpring)) togetherWith
                    (fadeOut(tween(150)) + shrinkVertically(animationSpec = RelayMotionSpecs.contentSizeSpring))
            }
        },
        modifier = modifier.fillMaxWidth(),
        label = "readiness_pill_or_card",
    ) { isCollapsed ->
        if (isCollapsed) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Surface(
                    color = semanticColors.successContainer,
                    contentColor = semanticColors.onSuccessContainer,
                    shape = CircleShape,
                    modifier = Modifier
                        .pressScale(reducedMotion = reducedMotion)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Inspect readiness checks",
                        ) { expandedWhenReady = true }
                        .semantics {
                            stateDescription = "3 of 3 checks passed"
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check_circle),
                            contentDescription = null,
                            tint = semanticColors.onSuccessContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "All Systems Ready",
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                        Text(
                            text = "• 3/3",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontFeatureSettings = "tnum",
                            ),
                            color = semanticColors.onSuccessContainer.copy(alpha = 0.8f),
                        )
                        Icon(
                            painter = painterResource(R.drawable.ic_expand_more),
                            contentDescription = "Expand readiness details",
                            tint = semanticColors.onSuccessContainer.copy(alpha = 0.8f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        } else {
            val progress by animateFloatAsState(
                targetValue = passedCount / steps.size.toFloat(),
                animationSpec = if (reducedMotion) {
                    tween(0)
                } else {
                    spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow)
                },
                label = "readiness_progress",
            )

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
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (allReady) {
                                    Modifier.clickable(
                                        role = Role.Button,
                                        onClickLabel = "Collapse readiness checklist",
                                    ) { expandedWhenReady = false }
                                } else {
                                    Modifier
                                },
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (allReady) "All Systems Ready" else "Setup checklist",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "$passedCount of ${steps.size} checks passed",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFeatureSettings = "tnum",
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (allReady) {
                            Icon(
                                painter = painterResource(R.drawable.ic_expand_more),
                                contentDescription = "Collapse",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .size(20.dp)
                                    .graphicsLayer { rotationZ = 180f },
                            )
                        }
                    }

                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp),
                        color = if (allReady) semanticColors.success else MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )

                    steps.forEachIndexed { index, step ->
                        val isStepExpanded = activeStepNumber == step.stepNumber
                        ReadinessStepRow(
                            step = step,
                            expanded = isStepExpanded,
                            actionBusy = actionBusy,
                            reducedMotion = reducedMotion,
                            onToggle = {
                                manuallySelectedStep = if (isStepExpanded) -1 else step.stepNumber
                            },
                        )
                        if (index < steps.lastIndex) {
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

@Composable
private fun ReadinessStepRow(
    step: ReadinessStepModel,
    expanded: Boolean,
    actionBusy: Boolean,
    reducedMotion: Boolean,
    onToggle: () -> Unit,
) {
    val semanticColors = RelayThemeTokens.semanticColors
    val badgeBg = when {
        step.passed -> semanticColors.successContainer
        expanded -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val badgeFg = when {
        step.passed -> semanticColors.onSuccessContainer
        expanded -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(badgeBg),
                contentAlignment = Alignment.Center,
            ) {
                if (step.passed) {
                    Icon(
                        painter = painterResource(R.drawable.ic_check),
                        contentDescription = "Complete",
                        tint = badgeFg,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    Text(
                        text = step.stepNumber.toString(),
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = badgeFg,
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = step.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = step.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (step.passed) semanticColors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            val chevronAngle by animateFloatAsState(
                targetValue = if (expanded) 180f else 0f,
                animationSpec = if (reducedMotion) tween(0) else tween(180),
                label = "step_chevron",
            )
            Icon(
                painter = painterResource(R.drawable.ic_expand_more),
                contentDescription = if (expanded) "Collapse step" else "Expand step",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(18.dp)
                    .graphicsLayer { rotationZ = chevronAngle },
            )
        }

        AnimatedVisibility(
            visible = expanded && (!step.passed || step.onPrimaryAction != null),
            enter = RelayMotionSpecs.expandEnter(reducedMotion),
            exit = RelayMotionSpecs.shrinkExit(reducedMotion),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 40.dp, top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = step.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (step.primaryActionLabel != null && step.onPrimaryAction != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = step.onPrimaryAction,
                            enabled = !actionBusy,
                            modifier = Modifier
                                .weight(1f)
                                .pressScale(enabled = !actionBusy, reducedMotion = reducedMotion),
                        ) {
                            Text(
                                text = step.primaryActionLabel,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (step.secondaryActionLabel != null && step.onSecondaryAction != null) {
                            OutlinedButton(
                                onClick = step.onSecondaryAction,
                                enabled = !actionBusy,
                                modifier = Modifier.pressScale(
                                    enabled = !actionBusy,
                                    reducedMotion = reducedMotion,
                                ),
                            ) {
                                Text(step.secondaryActionLabel)
                            }
                        }
                    }
                }
            }
        }
    }
}
