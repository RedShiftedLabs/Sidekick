package com.genymobile.scrcpy.companion.ui.screens

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.data.AuditEntry
import com.genymobile.scrcpy.companion.data.AuditFilter
import com.genymobile.scrcpy.companion.data.CompanionSnapshot
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.ui.RelayMotionSpecs
import com.genymobile.scrcpy.companion.ui.components.EmptyStateBlock
import com.genymobile.scrcpy.companion.ui.theme.RelayThemeTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun AuditScreen(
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
            transitionSpec = { RelayMotionSpecs.crossfadeTransform(reducedMotion) },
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
                    reducedMotion = reducedMotion,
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
