package com.genymobile.scrcpy.companion.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.data.AdminConfig
import com.genymobile.scrcpy.companion.data.AdminProtocol
import com.genymobile.scrcpy.companion.data.PairedClient
import com.genymobile.scrcpy.companion.engine.localadb.LocalAdbStatusSnapshot
import com.genymobile.scrcpy.companion.ui.CompanionUiHelpers
import com.genymobile.scrcpy.companion.ui.pressScale

@Composable
internal fun RevokeClientDialog(
    target: PairedClient,
    reducedMotion: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (PairedClient) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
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
                onClick = { onConfirm(target) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier.pressScale(reducedMotion = reducedMotion),
            ) {
                Text("Revoke")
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
internal fun LinkDaemonDialog(
    initialPort: Int,
    reducedMotion: Boolean = false,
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
                        Text(
                            if (portError) {
                                "Enter a port from 1 to 65535"
                            } else {
                                "127.0.0.1 only (default ${AdminConfig.DEFAULT_ADMIN_PORT})"
                            },
                        )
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
                        Text(
                            if (tokenError) {
                                "Must be 32–128 hexadecimal characters"
                            } else {
                                "Stored privately; never backed up or logged"
                            },
                        )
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
            Button(
                onClick = { submit() },
                modifier = Modifier.pressScale(reducedMotion = reducedMotion),
            ) {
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

@Composable
internal fun WirelessPairingDialog(
    initialPort: Int,
    adbStatus: LocalAdbStatusSnapshot,
    reducedMotion: Boolean = false,
    onDismiss: () -> Unit,
    onStartNotificationPairing: () -> Unit,
    onPairCode: (String, Int?) -> Unit,
    onConnectLegacyPort: (Int) -> Unit,
    onToggleAutoDisableWifiAdb: (Boolean) -> Unit,
    onResetAdbPairing: () -> Unit,
) {
    var pairingCode by rememberSaveable { mutableStateOf("") }
    var manualPairPort by rememberSaveable { mutableStateOf("") }
    var legacyPortText by rememberSaveable { mutableStateOf(initialPort.toString()) }
    var codeSubmitted by rememberSaveable { mutableStateOf(false) }
    val codeFocusRequester = remember { FocusRequester() }

    val cleanCode = pairingCode.trim()
    val codeError = codeSubmitted && !cleanCode.matches(Regex("^\\d{6}$"))
    val parsedManualPort = manualPairPort.trim().takeIf { it.isNotEmpty() }?.let { CompanionUiHelpers.parseValidPort(it) }

    AlertDialog(
        modifier = Modifier.imePadding(),
        onDismissRequest = onDismiss,
        title = { Text("Wireless debugging") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Pair once with Android Wireless debugging so Sidekick can revive the daemon after reboots without a Mac.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FilledTonalButton(
                    onClick = onStartNotificationPairing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .pressScale(reducedMotion = reducedMotion),
                ) {
                    Text("Pair via notification (Recommended)")
                }

                HorizontalDivider()

                OutlinedTextField(
                    value = pairingCode,
                    onValueChange = { if (it.length <= 6 && it.all(Char::isDigit)) pairingCode = it },
                    label = { Text("6-digit pairing code") },
                    supportingText = {
                        Text(
                            if (codeError) {
                                "Enter all 6 digits from 'Pair device with pairing code'"
                            } else {
                                "Pairing port is auto-discovered on 127.0.0.1"
                            },
                        )
                    },
                    isError = codeError,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            codeSubmitted = true
                            if (cleanCode.matches(Regex("^\\d{6}$"))) {
                                onPairCode(cleanCode, parsedManualPort)
                            } else {
                                codeFocusRequester.requestFocus()
                            }
                        },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(codeFocusRequester),
                )

                OutlinedTextField(
                    value = manualPairPort,
                    onValueChange = { manualPairPort = it },
                    label = { Text("Pairing port (optional)") },
                    supportingText = { Text("Leave blank for automatic mDNS discovery") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (adbStatus.hasWriteSecureSettings) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Auto-disable after revival",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = "Turns Wireless debugging off once daemon is online",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = adbStatus.autoDisableWifiAdb,
                            onCheckedChange = onToggleAutoDisableWifiAdb,
                        )
                    }
                }

                OutlinedTextField(
                    value = legacyPortText,
                    onValueChange = { legacyPortText = it },
                    label = { Text("Legacy tcpip port (optional)") },
                    supportingText = { Text("Default 5555 if enabled via USB") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = onResetAdbPairing) {
                        Text("Rotate ADB keys")
                    }
                    TextButton(
                        onClick = {
                            CompanionUiHelpers.parseValidPort(legacyPortText)?.let(onConnectLegacyPort)
                        },
                    ) {
                        Text("Revive via port")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    codeSubmitted = true
                    if (cleanCode.matches(Regex("^\\d{6}$"))) {
                        onPairCode(cleanCode, parsedManualPort)
                    } else {
                        codeFocusRequester.requestFocus()
                    }
                },
                modifier = Modifier.pressScale(reducedMotion = reducedMotion),
            ) {
                Text("Pair now")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
