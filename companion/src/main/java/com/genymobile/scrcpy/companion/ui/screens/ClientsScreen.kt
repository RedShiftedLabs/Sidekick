package com.genymobile.scrcpy.companion.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.data.AdminProtocol
import com.genymobile.scrcpy.companion.data.CompanionSnapshot
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.data.PairedClient
import com.genymobile.scrcpy.companion.ui.components.EmptyStateBlock
import com.genymobile.scrcpy.companion.ui.theme.RelayThemeTokens

@Composable
internal fun ClientsScreen(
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
                reducedMotion = reducedMotion,
                actionLabel = "Link local daemon",
                onAction = onOpenLinkDialog,
            )
            ConnectionState.CONNECTING -> EmptyStateBlock(
                iconRes = R.drawable.ic_devices,
                title = "Connecting to daemon…",
                body = "Checking local control plane on 127.0.0.1:${snapshot.adminPort}.",
                reducedMotion = reducedMotion,
            )
            ConnectionState.OFFLINE -> EmptyStateBlock(
                iconRes = R.drawable.ic_devices,
                title = "Daemon offline",
                body = "Connect to the local TLS daemon to inspect or revoke USB-paired clients.",
                reducedMotion = reducedMotion,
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
            reducedMotion = reducedMotion,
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
