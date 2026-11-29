package com.genymobile.scrcpy.companion.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.genymobile.scrcpy.companion.data.CompanionSnapshot
import com.genymobile.scrcpy.companion.ui.pressScale

@Composable
internal fun SectionHeading(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(horizontal = 4.dp, vertical = 8.dp)
            .semantics { heading() },
    )
}

@Composable
internal fun TelemetryRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
) {
    ListItem(
        modifier = modifier,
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

internal data class TelemetryItem(
    val label: String,
    val value: String,
    val monospace: Boolean = false,
)

@Composable
internal fun TelemetryList(
    items: List<TelemetryItem>,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        items.forEachIndexed { index, item ->
            TelemetryRow(
                label = item.label,
                value = item.value,
                monospace = item.monospace,
            )
            if (index < items.lastIndex) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

@Composable
internal fun DaemonTelemetrySection(
    snapshot: CompanionSnapshot,
    modifier: Modifier = Modifier,
) {
    val status = snapshot.status
    val items = listOf(
        TelemetryItem(
            label = "TLS listener",
            value = if (status != null) {
                "Port ${status.tlsPort} • TLS 1.3 mTLS (SPKI pinned)"
            } else {
                "Unavailable"
            },
        ),
        TelemetryItem(
            label = "Anonymous mDNS ID",
            value = when {
                status == null -> "Unavailable"
                status.mdnsName.isBlank() -> "Disabled (static IP mode)"
                !status.armed -> "${status.mdnsName} (paused while disarmed)"
                else -> status.mdnsName
            },
            monospace = status?.mdnsName?.isNotBlank() == true,
        ),
        TelemetryItem(
            label = "Paired clients",
            value = if (status != null) "${status.pairedCount} authorized via USB" else "—",
        ),
        TelemetryItem(
            label = "Trust boundary",
            value = "Loopback 127.0.0.1:${snapshot.adminPort} • No shell, screen, or input access",
        ),
        TelemetryItem(
            label = "Blocked attempts recorded",
            value = "${snapshot.auditEntries.count { it.isBlocked }} recent events",
        ),
    )

    Column(modifier = modifier.fillMaxWidth()) {
        SectionHeading("Daemon posture")
        TelemetryList(items = items)
    }
}

@Composable
internal fun EmptyStateBlock(
    @DrawableRes iconRes: Int,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    reducedMotion: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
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
            FilledTonalButton(
                onClick = onAction,
                modifier = Modifier.pressScale(reducedMotion = reducedMotion),
            ) {
                Text(actionLabel)
            }
        }
    }
}
