package com.genymobile.scrcpy.companion.p2p

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages short-lived, single-client Wi-Fi Direct Group Owner sessions on Android 10+.
 *
 * Security & lifecycle invariants:
 *  - Ephemeral SSID and WPA2 passphrase are supplied by HKDF derivation (never sent over BLE,
 *    never written to Logcat).
 *  - Non-persistent ephemeral group (`enablePersistentMode(false)`).
 *  - Auto-tears down after {@link IDLE_TIMEOUT_MS} if no authenticated mTLS session begins.
 *  - Immediately tears down on mTLS session end, daemon disarm, STOP_P2P, or service destroy.
 *  - Refuses overlapping group creations while an authenticated mirroring session is active.
 */
class WifiP2pGroupController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onStateChanged: (GroupSnapshot) -> Unit,
) {

    data class GroupSnapshot(
        val active: Boolean = false,
        val ownerIp: String = "",
        val band: Byte = BleP2pCrypto.BAND_UNKNOWN,
        val clientCount: Int = 0,
        val idleDeadlineMs: Long = 0L,
        val lastError: String? = null,
    )

    data class StartResult(
        val ok: Boolean,
        val status: Byte,
        val ownerIp: String = "",
        val band: Byte = BleP2pCrypto.BAND_UNKNOWN,
        val errorCode: Byte = BleP2pCrypto.ERROR_NONE,
        val error: String? = null,
    )

    private sealed interface CreateOutcome {
        data object Success : CreateOutcome
        data class Failure(val reason: Int) : CreateOutcome
        data class ExceptionError(val errorCode: Byte, val message: String) : CreateOutcome
        data object Timeout : CreateOutcome
    }

    private data class GroupAttempt(
        val label: String,
        val bandConst: Int?, // null => omit setGroupOperatingBand (framework auto)
        val bandHint: Byte,
    )

    private data class FormedGroup(
        val ownerIp: String,
        val band: Byte,
    )

    private val mutex = Mutex()
    private val appContext: Context = context.applicationContext
    private val manager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val wifiManager: WifiManager? =
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    @Volatile
    private var channel: WifiP2pManager.Channel? = null
    private var idleJob: Job? = null
    private var monitorJob: Job? = null

    @Volatile
    private var tlsSessionActive = false

    @Volatile
    var currentSnapshot: GroupSnapshot = GroupSnapshot()
        private set

    private fun hasWifiP2pPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.NEARBY_WIFI_DEVICES,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensureChannel(): WifiP2pManager.Channel? {
        val mgr = manager ?: return null
        if (channel == null) {
            channel = mgr.initialize(appContext, Looper.getMainLooper()) {
                Log.w(TAG, "WifiP2pManager channel disconnected")
                channel = null
            }
        }
        return channel
    }

    private fun resetChannel(): WifiP2pManager.Channel? {
        val old = channel
        channel = null
        if (old != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching { old.close() }
        }
        return ensureChannel()
    }

    @SuppressLint("MissingPermission")
    suspend fun startGroup(
        credentials: BleP2pCrypto.P2pCredentials,
        hasActiveTlsSession: Boolean,
    ): StartResult = mutex.withLock {
        if (hasActiveTlsSession) {
            return StartResult(
                ok = false,
                status = BleP2pCrypto.STATUS_ERR_BUSY,
                error = "A mirroring session is already active",
            )
        }

        if (!hasWifiP2pPermission()) {
            val msg = "Nearby Wi-Fi permission required"
            Log.w(TAG, "startGroup aborted: $msg")
            updateState(GroupSnapshot(active = false, lastError = msg))
            return StartResult(
                ok = false,
                status = BleP2pCrypto.STATUS_ERR_P2P_FAILED,
                errorCode = BleP2pCrypto.ERROR_NO_PERMISSION,
                error = msg,
            )
        }

        val hotspotIp = findHotspotIpv4()
        val hotspotActive = hotspotIp != null
        if (wifiManager != null && !wifiManager.isWifiEnabled) {
            val (code, msg) = if (hotspotActive) {
                BleP2pCrypto.ERROR_HOTSPOT_ACTIVE to
                    "Wi-Fi Hotspot is active (turn off Hotspot for Wi-Fi Direct, or use --tls over Hotspot)"
            } else {
                BleP2pCrypto.ERROR_WIFI_DISABLED to "Wi-Fi is turned off on phone"
            }
            Log.w(TAG, "startGroup aborted: $msg")
            updateState(GroupSnapshot(active = false, lastError = msg))
            return StartResult(
                ok = false,
                status = BleP2pCrypto.STATUS_ERR_P2P_FAILED,
                ownerIp = hotspotIp.orEmpty(),
                errorCode = code,
                error = msg,
            )
        }

        val mgr = manager
        var ch = ensureChannel()
        if (mgr == null || ch == null) {
            val msg = "Wi-Fi Direct unavailable"
            Log.w(TAG, "startGroup aborted: $msg")
            updateState(GroupSnapshot(active = false, lastError = msg))
            return StartResult(
                ok = false,
                status = BleP2pCrypto.STATUS_ERR_P2P_FAILED,
                errorCode = BleP2pCrypto.ERROR_NO_CHANNEL,
                error = msg,
            )
        }

        val overallDeadlineMs = System.currentTimeMillis() + TOTAL_START_BUDGET_MS

        // Cancel any prior group's timers/monitors so they cannot fire during or after the new group forms
        idleJob?.cancel()
        idleJob = null
        monitorJob?.cancel()
        monitorJob = null

        // Only remove a pre-existing group if one is actually present (skip slow stopPeerDiscovery/
        // cancelConnect on the happy path; those run on BUSY recovery if needed).
        if (!hotspotActive) {
            removeGroupIfPresentLocked(mgr, ch)
        }

        // Thread-safe deferred shared with BroadcastReceiver (Main thread) and startGroup (IO dispatcher).
        // Ignores sticky broadcasts and verifies networkName == credentials.ssid whenever present.
        val activeDeferredRef = AtomicReference<CompletableDeferred<FormedGroup>?>(null)
        val expectedSsid = credentials.ssid
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (isInitialStickyBroadcast) return
                if (intent.action != WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) return
                val target = activeDeferredRef.get() ?: return
                val info = getParcelableExtraCompat(intent, WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                val group = getParcelableExtraCompat(intent, WifiP2pManager.EXTRA_WIFI_P2P_GROUP, WifiP2pGroup::class.java)
                val groupName = group?.networkName
                if (!groupName.isNullOrBlank() && groupName != expectedSsid) {
                    return
                }
                if (info != null && info.groupFormed && info.isGroupOwner) {
                    val ip = (info.groupOwnerAddress as? Inet4Address)?.hostAddress ?: DEFAULT_GO_IP
                    val freqBand = group?.let { bandFromFrequency(it) } ?: BleP2pCrypto.BAND_UNKNOWN
                    target.complete(FormedGroup(ownerIp = ip, band = freqBand))
                } else if (group != null && group.isGroupOwner && groupName == expectedSsid) {
                    val freqBand = bandFromFrequency(group)
                    target.complete(FormedGroup(ownerIp = DEFAULT_GO_IP, band = freqBand))
                }
            }
        }
        val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        var receiverRegistered = false
        try {
            ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true

            // If Hotspot (Soft-AP) is active, only try AUTO once (dual-AP hardware may succeed;
            // single-AP hardware like Pixel 6a will fail fast and report ERROR_HOTSPOT_ACTIVE).
            val plan = if (hotspotActive) {
                listOf(
                    GroupAttempt("auto", null, BleP2pCrypto.BAND_UNKNOWN),
                )
            } else {
                listOf(
                    GroupAttempt("5GHz", WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, BleP2pCrypto.BAND_5GHZ),
                    GroupAttempt("auto", null, BleP2pCrypto.BAND_UNKNOWN),
                    GroupAttempt("2.4GHz", WifiP2pConfig.GROUP_OWNER_BAND_2GHZ, BleP2pCrypto.BAND_2GHZ),
                )
            }

            var lastErrorCode = BleP2pCrypto.ERROR_P2P_DRIVER
            var lastErrorMsg = "Could not create Wi-Fi Direct group"

            for ((attemptIdx, attempt) in plan.withIndex()) {
                val hasMoreAttempts = attemptIdx + 1 < plan.size
                if (System.currentTimeMillis() >= overallDeadlineMs) {
                    Log.w(TAG, "startGroup budget exhausted before band=${attempt.label}")
                    break
                }
                val maxRetries = if (hotspotActive) 0 else 1
                // Allow one retry on BUSY after a short settle delay
                for (retry in 0..maxRetries) {
                    val remainingBudget = overallDeadlineMs - System.currentTimeMillis()
                    if (remainingBudget <= 500L) {
                        break
                    }
                    val currentCh = ch ?: ensureChannel()
                    if (currentCh == null) {
                        lastErrorCode = BleP2pCrypto.ERROR_NO_CHANNEL
                        lastErrorMsg = "Wi-Fi Direct channel unavailable"
                        break
                    }
                    ch = currentCh
                    val groupFormedDeferred = CompletableDeferred<FormedGroup>()
                    activeDeferredRef.set(groupFormedDeferred)

                    Log.i(TAG, "Creating ephemeral Wi-Fi Direct group (band=${attempt.label}, try=${retry + 1})")
                    val createTimeout = minOf(CREATE_GROUP_TIMEOUT_MS, remainingBudget)
                    val outcome = createGroupOnce(mgr, currentCh, credentials, attempt.bandConst, createTimeout)
                    when (outcome) {
                        is CreateOutcome.Success -> {
                            val formBudget = minOf(
                                GROUP_FORM_WAIT_MS,
                                (overallDeadlineMs - System.currentTimeMillis()).coerceAtLeast(500L),
                            )
                            val formed = waitForGroupFormedLocked(
                                mgr = mgr,
                                ch = currentCh,
                                expectedSsid = expectedSsid,
                                broadcastDeferred = groupFormedDeferred,
                                bandHint = attempt.bandHint,
                                waitMs = formBudget,
                            )
                            activeDeferredRef.set(null)
                            if (formed != null) {
                                Log.i(TAG, "Wi-Fi Direct GO active on ${formed.ownerIp} (band=${bandLabel(formed.band)})")
                                val deadline = System.currentTimeMillis() + IDLE_TIMEOUT_MS
                                tlsSessionActive = false
                                scheduleIdleTeardownLocked()
                                startGroupClientMonitorLocked()
                                updateState(
                                    GroupSnapshot(
                                        active = true,
                                        ownerIp = formed.ownerIp,
                                        band = formed.band,
                                        clientCount = 0,
                                        idleDeadlineMs = deadline,
                                        lastError = null,
                                    ),
                                )
                                return StartResult(
                                    ok = true,
                                    status = BleP2pCrypto.STATUS_OK,
                                    ownerIp = formed.ownerIp,
                                    band = formed.band,
                                )
                            } else {
                                Log.w(TAG, "createGroup(${attempt.label}) succeeded but GO never formed; cleaning up")
                                lastErrorCode = BleP2pCrypto.ERROR_GROUP_NOT_FORMED
                                lastErrorMsg = "Wi-Fi Direct group did not finish forming"
                                removeGroupAndWaitLocked(mgr, currentCh)
                                break
                            }
                        }

                        is CreateOutcome.Timeout -> {
                            activeDeferredRef.set(null)
                            // Some devices form the group even when ActionListener callback is dropped
                            val formed = checkExistingGoLocked(mgr, currentCh, expectedSsid, attempt.bandHint)
                            if (formed != null) {
                                Log.i(TAG, "Wi-Fi Direct GO confirmed after callback timeout on ${formed.ownerIp} (band=${bandLabel(formed.band)})")
                                val deadline = System.currentTimeMillis() + IDLE_TIMEOUT_MS
                                tlsSessionActive = false
                                scheduleIdleTeardownLocked()
                                startGroupClientMonitorLocked()
                                updateState(
                                    GroupSnapshot(
                                        active = true,
                                        ownerIp = formed.ownerIp,
                                        band = formed.band,
                                        clientCount = 0,
                                        idleDeadlineMs = deadline,
                                        lastError = null,
                                    ),
                                )
                                return StartResult(
                                    ok = true,
                                    status = BleP2pCrypto.STATUS_OK,
                                    ownerIp = formed.ownerIp,
                                    band = formed.band,
                                )
                            }
                            Log.w(TAG, "createGroup(${attempt.label}) timed out; resetting P2P channel")
                            lastErrorCode = BleP2pCrypto.ERROR_TIMEOUT
                            lastErrorMsg = "Wi-Fi Direct createGroup timed out"
                            ch = resetChannel()
                            delay(200L)
                            break
                        }

                        is CreateOutcome.ExceptionError -> {
                            activeDeferredRef.set(null)
                            Log.w(TAG, "createGroup(${attempt.label}) threw exception: ${outcome.message}")
                            lastErrorCode = outcome.errorCode
                            lastErrorMsg = outcome.message
                            // Permission or invalid config errors will not succeed on other bands
                            if (outcome.errorCode == BleP2pCrypto.ERROR_NO_PERMISSION ||
                                outcome.errorCode == BleP2pCrypto.ERROR_INVALID_CONFIG
                            ) {
                                updateState(GroupSnapshot(active = false, lastError = lastErrorMsg))
                                return StartResult(
                                    ok = false,
                                    status = BleP2pCrypto.STATUS_ERR_P2P_FAILED,
                                    errorCode = lastErrorCode,
                                    error = lastErrorMsg,
                                )
                            }
                            break
                        }

                        is CreateOutcome.Failure -> {
                            activeDeferredRef.set(null)
                            Log.w(TAG, "createGroup(${attempt.label}) failed: reason=${reasonName(outcome.reason)} (${outcome.reason})")
                            when (outcome.reason) {
                                WifiP2pManager.P2P_UNSUPPORTED -> {
                                    lastErrorCode = BleP2pCrypto.ERROR_P2P_UNSUPPORTED
                                    lastErrorMsg = "Wi-Fi Direct unsupported on device"
                                    updateState(GroupSnapshot(active = false, lastError = lastErrorMsg))
                                    return StartResult(
                                        ok = false,
                                        status = BleP2pCrypto.STATUS_ERR_P2P_FAILED,
                                        errorCode = lastErrorCode,
                                        error = lastErrorMsg,
                                    )
                                }

                                WifiP2pManager.BUSY -> {
                                    lastErrorCode = BleP2pCrypto.ERROR_P2P_BUSY
                                    lastErrorMsg = "Wi-Fi Direct busy (reason=BUSY)"
                                    if (retry < maxRetries) {
                                        prepareCleanStateLocked(mgr, currentCh)
                                        delay(250L)
                                        continue
                                    }
                                    if (hasMoreAttempts) {
                                        delay(150L)
                                    }
                                    break
                                }

                                else -> {
                                    lastErrorCode = mapFailureReason(outcome.reason)
                                    lastErrorMsg = "Wi-Fi Direct rejected group (${reasonName(outcome.reason)})"
                                    if (hasMoreAttempts) {
                                        delay(100L)
                                    }
                                    break
                                }
                            }
                        }
                    }
                }
            }

            // If Hotspot is active and group creation failed, surface the actionable Hotspot conflict
            // along with the tethered Soft-AP IPv4 so a paired Mac on the Hotspot can connect over mTLS.
            val finalHotspotIp = hotspotIp ?: findHotspotIpv4()
            if (finalHotspotIp != null) {
                lastErrorCode = BleP2pCrypto.ERROR_HOTSPOT_ACTIVE
                lastErrorMsg = "Wi-Fi Hotspot is active (turn off Hotspot for Wi-Fi Direct, or use --tls over Hotspot)"
            }

            updateState(GroupSnapshot(active = false, lastError = lastErrorMsg))
            return StartResult(
                ok = false,
                status = BleP2pCrypto.STATUS_ERR_P2P_FAILED,
                ownerIp = finalHotspotIp.orEmpty(),
                errorCode = lastErrorCode,
                error = lastErrorMsg,
            )
        } finally {
            activeDeferredRef.set(null)
            if (receiverRegistered) {
                runCatching { appContext.unregisterReceiver(receiver) }
            }
        }
    }

    /** Cancel the idle timeout once an authenticated mTLS session starts over the P2P link. */
    suspend fun onTlsSessionStarted() = mutex.withLock {
        tlsSessionActive = true
        idleJob?.cancel()
        idleJob = null
        if (currentSnapshot.active) {
            updateState(currentSnapshot.copy(idleDeadlineMs = 0L, clientCount = currentSnapshot.clientCount.coerceAtLeast(1)))
        }
    }

    /** Tear down the short-lived P2P group immediately (session ended, disarmed, STOP_P2P, or timeout). */
    @SuppressLint("MissingPermission")
    suspend fun stopGroup() = mutex.withLock {
        tlsSessionActive = false
        idleJob?.cancel()
        idleJob = null
        monitorJob?.cancel()
        monitorJob = null
        val mgr = manager
        val ch = channel
        if (mgr != null && ch != null) {
            removeGroupIfPresentLocked(mgr, ch)
        }
        updateState(GroupSnapshot(active = false))
    }

    fun close() {
        tlsSessionActive = false
        idleJob?.cancel()
        idleJob = null
        monitorJob?.cancel()
        monitorJob = null
        val mgr = manager
        val ch = channel
        if (mgr != null && ch != null) {
            runCatching { mgr.removeGroup(ch, null) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { ch.close() }
            }
        }
        channel = null
        updateState(GroupSnapshot(active = false))
    }

    private fun scheduleIdleTeardownLocked() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            stopGroup()
        }
    }

    /**
     * Enforces single-client isolation and prompt disconnect teardown while the ephemeral P2P group is active:
     *  - If more than 1 Wi-Fi Direct client associates, tears down immediately.
     *  - If the associated client disconnects and no mTLS session is running, tears down promptly.
     */
    private fun startGroupClientMonitorLocked() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var seenClient = false
            var emptyTicksAfterJoin = 0
            var consecutiveMissingGroup = 0
            while (currentSnapshot.active) {
                delay(2_000L)
                val mgr = manager ?: break
                val ch = channel ?: break
                val group = requestGroupInfo(mgr, ch)
                if (group == null) {
                    consecutiveMissingGroup++
                    // Require 3 consecutive misses (6s) so a transient IPC hiccup during active
                    // streaming never tears down a healthy P2P mirroring session.
                    if (consecutiveMissingGroup >= 3) {
                        Log.i(TAG, "Wi-Fi Direct group disappeared from system; updating state")
                        if (currentSnapshot.active) {
                            stopGroup()
                        }
                        break
                    }
                    continue
                }
                consecutiveMissingGroup = 0
                val count = group.clientList?.size ?: 0
                if (count > 1) {
                    Log.w(TAG, "Security invariant violated: $count P2P clients joined single-client group; tearing down")
                    stopGroup()
                    break
                }
                if (count == 1) {
                    seenClient = true
                    emptyTicksAfterJoin = 0
                    mutex.withLock {
                        if (currentSnapshot.active && currentSnapshot.clientCount != 1) {
                            updateState(currentSnapshot.copy(clientCount = 1))
                        }
                    }
                } else if (seenClient && !tlsSessionActive) {
                    emptyTicksAfterJoin++
                    if (emptyTicksAfterJoin >= 2) {
                        Log.i(TAG, "P2P client disconnected with no active TLS session; tearing down ephemeral group")
                        stopGroup()
                        break
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun prepareCleanStateLocked(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ) {
        // Run stopPeerDiscovery + cancelConnect concurrently with a tight 350ms cap
        coroutineScope {
            val stopJob = async {
                val stopDisc = CompletableDeferred<Unit>()
                runCatching {
                    mgr.stopPeerDiscovery(ch, simpleListener { stopDisc.complete(Unit) })
                }.onFailure { stopDisc.complete(Unit) }
                withTimeoutOrNull(350L) { stopDisc.await() }
            }
            val cancelJob = async {
                val cancelConn = CompletableDeferred<Unit>()
                runCatching {
                    mgr.cancelConnect(ch, simpleListener { cancelConn.complete(Unit) })
                }.onFailure { cancelConn.complete(Unit) }
                withTimeoutOrNull(350L) { cancelConn.await() }
            }
            awaitAll(stopJob, cancelJob)
        }

        removeGroupIfPresentLocked(mgr, ch)
    }

    @SuppressLint("MissingPermission")
    private suspend fun removeGroupIfPresentLocked(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ) {
        val existing = requestGroupInfo(mgr, ch)
        if (existing != null) {
            Log.i(TAG, "Removing pre-existing Wi-Fi Direct group before creating ephemeral group")
            removeGroupAndWaitLocked(mgr, ch)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun removeGroupAndWaitLocked(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ) {
        val deferred = CompletableDeferred<Unit>()
        runCatching {
            mgr.removeGroup(ch, simpleListener { deferred.complete(Unit) })
        }.onFailure { deferred.complete(Unit) }
        withTimeoutOrNull(1_500L) { deferred.await() }

        // Wait for wpa_supplicant to finish transitioning out of GroupCreatedState
        for (i in 0 until 6) {
            if (requestGroupInfo(mgr, ch) == null) {
                break
            }
            delay(150L)
        }
        delay(200L)
    }

    @SuppressLint("MissingPermission")
    private suspend fun createGroupOnce(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        credentials: BleP2pCrypto.P2pCredentials,
        bandConst: Int?,
        timeoutMs: Long,
    ): CreateOutcome {
        val config = try {
            val builder = WifiP2pConfig.Builder()
                .setNetworkName(credentials.ssid)
                .setPassphrase(credentials.passphrase)
                .enablePersistentMode(false)
            if (bandConst != null) {
                builder.setGroupOperatingBand(bandConst)
            }
            builder.build()
        } catch (e: IllegalArgumentException) {
            return CreateOutcome.ExceptionError(
                BleP2pCrypto.ERROR_INVALID_CONFIG,
                "Invalid WifiP2pConfig (${e.javaClass.simpleName})",
            )
        } catch (e: Exception) {
            return CreateOutcome.ExceptionError(
                BleP2pCrypto.ERROR_P2P_DRIVER,
                "WifiP2pConfig build failed (${e.javaClass.simpleName})",
            )
        }

        val deferred = CompletableDeferred<CreateOutcome>()
        try {
            mgr.createGroup(
                ch,
                config,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        deferred.complete(CreateOutcome.Success)
                    }

                    override fun onFailure(reason: Int) {
                        deferred.complete(CreateOutcome.Failure(reason))
                    }
                },
            )
        } catch (_: SecurityException) {
            return CreateOutcome.ExceptionError(
                BleP2pCrypto.ERROR_NO_PERMISSION,
                "Missing Nearby Wi-Fi / Location permission",
            )
        } catch (e: Exception) {
            return CreateOutcome.ExceptionError(
                BleP2pCrypto.ERROR_P2P_DRIVER,
                "createGroup failed (${e.javaClass.simpleName})",
            )
        }

        return withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: CreateOutcome.Timeout
    }

    @SuppressLint("MissingPermission")
    private suspend fun waitForGroupFormedLocked(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        expectedSsid: String,
        broadcastDeferred: CompletableDeferred<FormedGroup>,
        bandHint: Byte,
        waitMs: Long,
    ): FormedGroup? {
        val deadlineMs = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadlineMs) {
            if (broadcastDeferred.isCompleted) {
                val formed = broadcastDeferred.await()
                val resolvedBand = if (formed.band != BleP2pCrypto.BAND_UNKNOWN) {
                    formed.band
                } else {
                    bandHint
                }
                return formed.copy(band = resolvedBand)
            }

            val polled = checkExistingGoLocked(mgr, ch, expectedSsid, bandHint)
            if (polled != null) {
                return polled
            }

            // Wait briefly for either the broadcast or next poll tick
            val fromBroadcast = withTimeoutOrNull(120L) { broadcastDeferred.await() }
            if (fromBroadcast != null) {
                val resolvedBand = if (fromBroadcast.band != BleP2pCrypto.BAND_UNKNOWN) {
                    fromBroadcast.band
                } else {
                    bandHint
                }
                return fromBroadcast.copy(band = resolvedBand)
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun checkExistingGoLocked(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        expectedSsid: String,
        bandHint: Byte,
    ): FormedGroup? {
        val info = requestConnectionInfo(mgr, ch)
        val group = requestGroupInfo(mgr, ch)
        val groupName = group?.networkName
        if (!groupName.isNullOrBlank() && groupName != expectedSsid) {
            return null
        }

        val freqBand = group?.let { bandFromFrequency(it) } ?: BleP2pCrypto.BAND_UNKNOWN
        val resolvedBand = when {
            freqBand != BleP2pCrypto.BAND_UNKNOWN -> freqBand
            bandHint != BleP2pCrypto.BAND_UNKNOWN -> bandHint
            else -> BleP2pCrypto.BAND_UNKNOWN
        }

        val addr = info?.groupOwnerAddress
        if (info != null && info.groupFormed && info.isGroupOwner && addr is Inet4Address) {
            return FormedGroup(ownerIp = addr.hostAddress ?: DEFAULT_GO_IP, band = resolvedBand)
        }
        if (group != null && group.isGroupOwner && groupName == expectedSsid) {
            val ip = (addr as? Inet4Address)?.hostAddress ?: DEFAULT_GO_IP
            return FormedGroup(ownerIp = ip, band = resolvedBand)
        }
        return null
    }

    /**
     * Detects whether Android's Personal Wi-Fi Hotspot (Soft-AP / tethering) is currently active,
     * returning its IPv4 address (e.g. "10.x.x.x" or "192.168.43.1") when discoverable, "" if
     * detected via WifiManager without an IPv4, or null when Hotspot is inactive.
     */
    private fun findHotspotIpv4(): String? {
        // 1. Standard Java NetworkInterface check (zero reflection; works on Android 10–17)
        val softApIp = runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            var foundIp: String? = null
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name?.lowercase(Locale.US) ?: continue
                val isApName = name.startsWith("ap") ||
                    name.startsWith("swlan") ||
                    name.startsWith("softap") ||
                    name == "wlan1" ||
                    name == "wlan2"
                if (!isApName) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        foundIp = addr.hostAddress
                        break
                    }
                }
                if (foundIp != null) break
            }
            foundIp
        }.getOrNull()
        if (softApIp != null) return softApIp

        // 2. Best-effort WifiManager hidden API fallback on older Android versions
        val wm = wifiManager ?: return null
        val enabled = runCatching {
            val method = wm.javaClass.getDeclaredMethod("isWifiApEnabled")
            method.isAccessible = true
            (method.invoke(wm) as? Boolean) == true
        }.getOrDefault(false)
        return if (enabled) "" else null
    }

    private fun bandLabel(band: Byte): String = when (band) {
        BleP2pCrypto.BAND_5GHZ -> "5GHz"
        BleP2pCrypto.BAND_2GHZ -> "2.4GHz"
        else -> "auto"
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestConnectionInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ): WifiP2pInfo? {
        val deferred = CompletableDeferred<WifiP2pInfo?>()
        runCatching {
            mgr.requestConnectionInfo(ch) { info -> deferred.complete(info) }
        }.onFailure { deferred.complete(null) }
        return withTimeoutOrNull(800L) { deferred.await() }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestGroupInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ): WifiP2pGroup? {
        val deferred = CompletableDeferred<WifiP2pGroup?>()
        runCatching {
            mgr.requestGroupInfo(ch) { group -> deferred.complete(group) }
        }.onFailure { deferred.complete(null) }
        return withTimeoutOrNull(800L) { deferred.await() }
    }

    private fun bandFromFrequency(group: WifiP2pGroup): Byte {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val freq = group.frequency
            if (freq >= 5000) return BleP2pCrypto.BAND_5GHZ
            if (freq in 2400..2500) return BleP2pCrypto.BAND_2GHZ
        }
        return BleP2pCrypto.BAND_UNKNOWN
    }

    private fun mapFailureReason(reason: Int): Byte = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> BleP2pCrypto.ERROR_P2P_UNSUPPORTED
        WifiP2pManager.BUSY -> BleP2pCrypto.ERROR_P2P_BUSY
        WifiP2pManager.ERROR -> BleP2pCrypto.ERROR_P2P_DRIVER
        else -> {
            // WifiP2pManager.NO_PERMISSION was added in newer API levels (value 4)
            if (reason == REASON_NO_PERMISSION) {
                BleP2pCrypto.ERROR_NO_PERMISSION
            } else {
                BleP2pCrypto.ERROR_P2P_DRIVER
            }
        }
    }

    private fun reasonName(reason: Int): String = when (reason) {
        WifiP2pManager.ERROR -> "ERROR"
        WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED"
        WifiP2pManager.BUSY -> "BUSY"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS"
        REASON_NO_PERMISSION -> "NO_PERMISSION"
        else -> "CODE_$reason"
    }

    private fun simpleListener(onDone: () -> Unit): WifiP2pManager.ActionListener =
        object : WifiP2pManager.ActionListener {
            override fun onSuccess() = onDone()
            override fun onFailure(reason: Int) = onDone()
        }

    @Suppress("DEPRECATION")
    private fun <T> getParcelableExtraCompat(intent: Intent, name: String, clazz: Class<T>): T? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(name, clazz)
        } else {
            @Suppress("UNCHECKED_CAST")
            intent.getParcelableExtra(name) as? T
        }
    }

    private fun updateState(snapshot: GroupSnapshot) {
        currentSnapshot = snapshot
        onStateChanged(snapshot)
    }

    companion object {
        private const val TAG = "MirrorGuardP2P"
        const val DEFAULT_GO_IP = "192.168.49.1"
        const val IDLE_TIMEOUT_MS = 60_000L
        private const val TOTAL_START_BUDGET_MS = 14_000L
        private const val CREATE_GROUP_TIMEOUT_MS = 3_500L
        private const val GROUP_FORM_WAIT_MS = 3_500L
        private const val REASON_NO_PERMISSION = 4
    }
}
