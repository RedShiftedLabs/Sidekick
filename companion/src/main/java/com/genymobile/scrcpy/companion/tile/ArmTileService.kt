package com.genymobile.scrcpy.companion.tile

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.genymobile.scrcpy.companion.R
import com.genymobile.scrcpy.companion.data.AdminClient
import com.genymobile.scrcpy.companion.data.AdminConfigStore
import com.genymobile.scrcpy.companion.data.ConnectionState
import com.genymobile.scrcpy.companion.data.DaemonStatus
import com.genymobile.scrcpy.companion.data.MonitorStateBus
import com.genymobile.scrcpy.companion.service.MonitorService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Quick Settings Armed / Kill Switch tile.
 *
 * Security behavior on lock screen:
 *  - Engaging the Kill Switch (Armed -> Disarmed, which also kills any active session) works
 *    immediately even while the phone is locked.
 *  - Re-arming (Disarmed -> Armed) requires unlocking the device via unlockAndRun().
 */
class ArmTileService : TileService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var refreshJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        refreshJob?.cancel()
        refreshJob = serviceScope.launch {
            refreshTileFromDaemon()
        }
    }

    override fun onStopListening() {
        refreshJob?.cancel()
        refreshJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val tile = qsTile ?: return
        if (tile.state == Tile.STATE_UNAVAILABLE) {
            serviceScope.launch { refreshTileFromDaemon() }
            return
        }
        val currentlyArmed = tile.state == Tile.STATE_ACTIVE

        if (currentlyArmed) {
            // Emergency Kill Switch: allow disarming immediately even when locked,
            // and run on serviceScope so collapsing the shade never cancels it.
            toggleArmed(targetArmed = false)
        } else if (isLocked) {
            // Re-arming requires device unlock
            unlockAndRun {
                toggleArmed(targetArmed = true)
            }
        } else {
            toggleArmed(targetArmed = true)
        }
    }

    private fun toggleArmed(targetArmed: Boolean) {
        serviceScope.launch {
            val cfg = AdminConfigStore(this@ArmTileService).load()
            if (!cfg.isConfigured) {
                applyTileStateOnMain(status = null, unlinked = true)
                return@launch
            }
            try {
                val updated = AdminClient(cfg).setArmed(targetArmed)
                MonitorStateBus.update {
                    it.copy(connectionState = ConnectionState.ONLINE, status = updated, lastError = null)
                }
                // ACTION_REFRESH_P2P stops both BLE advertising and any active P2P group when disarmed
                runCatching { MonitorService.start(this@ArmTileService, MonitorService.ACTION_REFRESH_P2P) }
                applyTileStateOnMain(status = updated, unlinked = false)
            } catch (_: Exception) {
                applyTileStateOnMain(status = null, unlinked = false)
            }
        }
    }

    private suspend fun refreshTileFromDaemon() {
        val cfg = AdminConfigStore(this).load()
        if (!cfg.isConfigured) {
            applyTileStateOnMain(status = null, unlinked = true)
            return
        }
        try {
            val status = AdminClient(cfg).fetchStatus()
            MonitorStateBus.update {
                it.copy(connectionState = ConnectionState.ONLINE, status = status, lastError = null)
            }
            applyTileStateOnMain(status = status, unlinked = false)
        } catch (_: Exception) {
            applyTileStateOnMain(status = null, unlinked = false)
        }
    }

    private suspend fun applyTileStateOnMain(status: DaemonStatus?, unlinked: Boolean) {
        withContext(Dispatchers.Main) {
            applyTileState(status = status, unlinked = unlinked)
        }
    }

    private fun applyTileState(status: DaemonStatus?, unlinked: Boolean) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_label)
        when {
            unlinked -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.icon = Icon.createWithResource(this, R.drawable.ic_shield_off)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.tile_subtitle_unlinked)
                }
            }
            status == null -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.icon = Icon.createWithResource(this, R.drawable.ic_shield_off)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.tile_subtitle_offline)
                }
            }
            status.activeSession != null -> {
                tile.state = Tile.STATE_ACTIVE
                tile.icon = Icon.createWithResource(this, R.drawable.ic_cast_connected)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "Live: ${status.activeSession.label}"
                }
            }
            status.armed -> {
                tile.state = Tile.STATE_ACTIVE
                tile.icon = Icon.createWithResource(this, R.drawable.ic_shield_lock)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.tile_subtitle_armed)
                }
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.icon = Icon.createWithResource(this, R.drawable.ic_shield_off)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.tile_subtitle_disarmed)
                }
            }
        }
        tile.updateTile()
    }
}
