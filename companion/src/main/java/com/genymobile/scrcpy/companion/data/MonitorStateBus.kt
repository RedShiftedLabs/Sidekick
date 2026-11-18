package com.genymobile.scrcpy.companion.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * In-process reactive state bus shared between MonitorService, ArmTileService, and MainActivity.
 */
object MonitorStateBus {

    private val _snapshot = MutableStateFlow(CompanionSnapshot())
    val snapshot: StateFlow<CompanionSnapshot> = _snapshot.asStateFlow()

    fun update(transform: (CompanionSnapshot) -> CompanionSnapshot) {
        _snapshot.update(transform)
    }

    fun prependAudit(entry: AuditEntry) {
        _snapshot.update { cur ->
            val deduped = cur.auditEntries.filterNot { it.id == entry.id }
            cur.copy(auditEntries = (listOf(entry) + deduped).take(200))
        }
    }
}
