package com.genymobile.scrcpy.companion.data

data class AdminConfig(
    val port: Int = DEFAULT_ADMIN_PORT,
    val token: String = "",
    val bleKey: String = "",
    val p2pEnabled: Boolean = true,
) {
    val isConfigured: Boolean
        get() = port in 1..65535 && token.length >= 32

    val hasBleKey: Boolean
        get() = bleKey.length == 64

    companion object {
        const val DEFAULT_ADMIN_PORT = 27184
    }
}

data class ActiveSession(
    val label: String,
    val fingerprintPrefix: String,
    val remoteIp: String,
    val startedAtMs: Long,
)

data class DaemonStatus(
    val armed: Boolean,
    val tlsPort: Int,
    val mdnsName: String,
    val pairedCount: Int,
    val uptimeMs: Long,
    val activeSession: ActiveSession?,
    val serverSpki: String = "",
)

data class PairedClient(
    val fingerprint: String,
    val label: String,
)

data class AuditEntry(
    val id: Long,
    val timestampMs: Long,
    val type: String,
    val ip: String,
    val label: String,
    val fingerprintPrefix: String,
    val detail: String,
) {
    val isSecurityAlert: Boolean
        get() = type == "REJECTED_UNPAIRED" ||
            type == "REJECTED_RATE_LIMIT" ||
            type == "REJECTED_ROLE" ||
            type == "ADMIN_AUTH_FAILED"

    val isBlocked: Boolean
        get() = type.startsWith("REJECTED_") || type == "ADMIN_AUTH_FAILED"

    val isSessionEvent: Boolean
        get() = type == "SESSION_START" || type == "SESSION_END" || type == "SESSION_KILLED"
}

enum class ConnectionState {
    UNLINKED,
    CONNECTING,
    ONLINE,
    OFFLINE,
}

enum class AuditFilter {
    ALL,
    SESSIONS,
    BLOCKED,
}

sealed interface PushEvent {
    data class StateUpdate(val status: DaemonStatus) : PushEvent
    data class AuditUpdate(val entry: AuditEntry) : PushEvent
}

data class P2pUiState(
    val paired: Boolean = false,
    val enabled: Boolean = true,
    val permissionsGranted: Boolean = false,
    val advertising: Boolean = false,
    val groupActive: Boolean = false,
    val ownerIp: String = "",
    val band: Byte = 0,
    val statusDetail: String? = null,
)

data class CompanionSnapshot(
    val connectionState: ConnectionState = ConnectionState.UNLINKED,
    val adminPort: Int = AdminConfig.DEFAULT_ADMIN_PORT,
    val status: DaemonStatus? = null,
    val clients: List<PairedClient> = emptyList(),
    val auditEntries: List<AuditEntry> = emptyList(),
    val p2p: P2pUiState = P2pUiState(),
    val lastError: String? = null,
    val refreshing: Boolean = false,
)
