package com.genymobile.scrcpy.companion.p2p

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * BLE GATT peripheral & rotating-identifier advertiser for signed P2P wake handoff.
 *
 * Security invariants:
 *  - Advertises ONLY an 8-byte rotating HMAC-derived proximity identifier (RPI) in
 *    16-bit Service Data (0xF5C2), rotating every 10 minutes — zero device name or static ID.
 *  - Never transmits Wi-Fi SSIDs or passphrases over BLE.
 *  - Validates every command via single-use challenge + monotonic counter + 32-byte HMAC-SHA256.
 *  - Refuses START_P2P when the TLS daemon is disarmed or busy.
 */
class BleGattP2pServer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val processor: BleCommandProcessor,
    private val keyProvider: () -> ByteArray?,
    private val isDaemonArmed: () -> Boolean,
    private val hasActiveTlsSession: () -> Boolean,
    private val tlsPortProvider: () -> Int,
    private val p2pController: WifiP2pGroupController,
    private val onAuthFailureAlert: (String) -> Unit,
    private val onAdvertiserStateChanged: (Boolean, String?) -> Unit,
) {

    private val btManager: BluetoothManager? =
        context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private var gattServer: BluetoothGattServer? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var rotationJob: Job? = null
    private val subscribedDevices = ConcurrentHashMap.newKeySet<String>()
    private val lastChallengePayloads = ConcurrentHashMap<String, ByteArray>()
    private val preparedWrites = ConcurrentHashMap<String, java.io.ByteArrayOutputStream>()

    @Volatile
    private var running = false

    @Volatile
    private var advertisingActive = false

    @Volatile
    private var advertisingStartedOnce = false

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertisingActive = true
            advertisingStartedOnce = true
            onAdvertiserStateChanged(true, null)
        }

        override fun onStartFailure(errorCode: Int) {
            advertisingActive = false
            Log.w(TAG, "BLE advertise start failed (code=$errorCode)")
            onAdvertiserStateChanged(false, "BLE advertise failed (code $errorCode)")
        }
    }

    fun hasRequiredPermissions(): Boolean {
        val perms = requiredPermissions()
        return perms.all { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val adapter: BluetoothAdapter? = btManager?.adapter
        if (running && advertisingActive && gattServer != null && adapter != null && adapter.isEnabled) {
            return true
        }
        if (running) {
            // Adapter was toggled or GATT/advertising stopped; cleanly reset before re-opening
            stop()
        }
        val key = keyProvider()
        if (key == null || key.size != BleP2pCrypto.KEY_LENGTH) {
            onAdvertiserStateChanged(false, "BLE key not paired")
            return false
        }
        if (!hasRequiredPermissions()) {
            onAdvertiserStateChanged(false, "Bluetooth / Nearby Wi-Fi permissions required")
            return false
        }
        if (adapter == null || !adapter.isEnabled) {
            onAdvertiserStateChanged(false, "Bluetooth is turned off")
            return false
        }

        val leAdvertiser = adapter.bluetoothLeAdvertiser
        if (leAdvertiser == null) {
            onAdvertiserStateChanged(false, "BLE peripheral mode unsupported")
            return false
        }

        val server = btManager?.openGattServer(context.applicationContext, gattCallback)
        if (server == null) {
            onAdvertiserStateChanged(false, "Could not open GATT server")
            return false
        }

        val service = BluetoothGattService(
            UUID.fromString(BleP2pCrypto.GATT_SERVICE_UUID),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )

        val challengeChar = BluetoothGattCharacteristic(
            UUID.fromString(BleP2pCrypto.GATT_CHAR_CHALLENGE_UUID),
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )

        val cmdChar = BluetoothGattCharacteristic(
            UUID.fromString(BleP2pCrypto.GATT_CHAR_COMMAND_UUID),
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val cccd = BluetoothGattDescriptor(
            UUID.fromString(BleP2pCrypto.GATT_CCCD_UUID),
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        cmdChar.addDescriptor(cccd)

        service.addCharacteristic(challengeChar)
        service.addCharacteristic(cmdChar)
        if (!server.addService(service)) {
            runCatching { server.close() }
            onAdvertiserStateChanged(false, "Could not register GATT service")
            return false
        }

        gattServer = server
        commandCharacteristic = cmdChar
        advertiser = leAdvertiser
        running = true

        startRotationLoop()
        return true
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        running = false
        advertisingActive = false
        advertisingStartedOnce = false
        rotationJob?.cancel()
        rotationJob = null
        subscribedDevices.clear()
        lastChallengePayloads.clear()
        preparedWrites.clear()
        advertiser?.let { adv ->
            runCatching { adv.stopAdvertising(advertiseCallback) }
        }
        advertiser = null
        gattServer?.let { srv ->
            runCatching { srv.clearServices() }
            runCatching { srv.close() }
        }
        gattServer = null
        commandCharacteristic = null
        onAdvertiserStateChanged(false, null)
    }

    @SuppressLint("MissingPermission")
    private fun startRotationLoop() {
        rotationJob?.cancel()
        rotationJob = scope.launch {
            var currentEpoch = Long.MIN_VALUE
            while (isActive && running) {
                val nowSec = System.currentTimeMillis() / 1000L
                val epoch = BleP2pCrypto.currentEpoch(nowSec)
                if (epoch != currentEpoch || !advertisingActive) {
                    val key = keyProvider()
                    if (key != null && key.size == BleP2pCrypto.KEY_LENGTH) {
                        restartAdvertisingWithRpi(BleP2pCrypto.computeRpi(key, epoch))
                        currentEpoch = epoch
                    }
                }
                // Wake up shortly after the next 10-minute epoch boundary (or every 30s)
                val nextBoundarySec = (epoch + 1L) * BleP2pCrypto.RPI_ROTATION_SECONDS
                val waitMs = ((nextBoundarySec - nowSec).coerceIn(5L, 30L)) * 1000L
                delay(waitMs)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun restartAdvertisingWithRpi(rpi: ByteArray) {
        val adv = advertiser ?: return
        if (advertisingActive || advertisingStartedOnce) {
            runCatching { adv.stopAdvertising(advertiseCallback) }
            advertisingActive = false
            // Brief settle pause avoids ADVERTISE_FAILED_ALREADY_STARTED (code 3) on Android BT stacks
            delay(150L)
        }
        if (!running) return

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()

        // Privacy-preserving primary payload: ONLY 16-bit Service Data (0xF5C2) + 8-byte rotating RPI.
        // No device name, no TX power, no static identifier.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(ParcelUuid.fromString(BleP2pCrypto.ADV_SERVICE_DATA_UUID_16), rpi)
            .build()

        runCatching { adv.startAdvertising(settings, data, advertiseCallback) }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            if (mtu < MIN_RESPONSE_MTU) {
                Log.w(TAG, "Negotiated BLE MTU=$mtu is below $MIN_RESPONSE_MTU; response notifications may truncate")
            } else {
                Log.i(TAG, "Negotiated BLE MTU=$mtu")
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val id = device.address ?: return
                subscribedDevices.remove(id)
                lastChallengePayloads.remove(id)
                preparedWrites.remove(id)
                processor.clearPeer(id)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val srv = gattServer ?: return
            if (characteristic.uuid.toString().equals(BleP2pCrypto.GATT_CHAR_CHALLENGE_UUID, ignoreCase = true)) {
                val peerId = device.address ?: "unknown"
                val slice = if (offset == 0) {
                    val fresh = processor.issueChallenge(peerId)
                    if (fresh != null) {
                        lastChallengePayloads[peerId] = fresh
                    }
                    fresh
                } else {
                    val cached = lastChallengePayloads[peerId]
                    if (cached != null && offset in 1 until cached.size) {
                        cached.copyOfRange(offset, cached.size)
                    } else {
                        null
                    }
                }
                if (slice != null) {
                    srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                } else {
                    srv.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                }
            } else {
                srv.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            val srv = gattServer ?: return
            if (descriptor.uuid.toString().equals(BleP2pCrypto.GATT_CCCD_UUID, ignoreCase = true)) {
                val peerId = device.address ?: "unknown"
                val cccdVal = if (subscribedDevices.contains(peerId)) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                if (offset == 0) {
                    srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, cccdVal)
                } else {
                    srv.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                }
            } else {
                srv.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val srv = gattServer ?: return
            if (descriptor.uuid.toString().equals(BleP2pCrypto.GATT_CCCD_UUID, ignoreCase = true)) {
                val peerId = device.address ?: "unknown"
                if (value != null && (
                        value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ||
                            value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
                        )
                ) {
                    subscribedDevices.add(peerId)
                } else {
                    subscribedDevices.remove(peerId)
                }
                if (responseNeeded) {
                    srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
                }
            } else if (responseNeeded) {
                srv.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val srv = gattServer ?: return
            if (!characteristic.uuid.toString().equals(BleP2pCrypto.GATT_CHAR_COMMAND_UUID, ignoreCase = true)) {
                if (responseNeeded) {
                    srv.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                }
                return
            }

            val peerId = device.address ?: "unknown"
            if (preparedWrite) {
                val buf = preparedWrites.computeIfAbsent(peerId) { java.io.ByteArrayOutputStream() }
                val chunk = value ?: ByteArray(0)
                if (offset == 0) {
                    buf.reset()
                } else if (offset != buf.size()) {
                    preparedWrites.remove(peerId)
                    if (responseNeeded) {
                        srv.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                    }
                    return
                }
                if (buf.size() + chunk.size > MAX_PREPARED_WRITE_BYTES) {
                    preparedWrites.remove(peerId)
                    if (responseNeeded) {
                        srv.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, offset, null)
                    }
                    return
                }
                buf.write(chunk)
                if (responseNeeded) {
                    srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, chunk)
                }
                return
            }

            if (responseNeeded) {
                srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }

            val payload = value?.copyOf() ?: ByteArray(0)
            handleCommandPayload(device, peerId, payload)
        }

        @SuppressLint("MissingPermission")
        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val srv = gattServer ?: return
            val peerId = device.address ?: "unknown"
            val buf = preparedWrites.remove(peerId)
            srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (execute && buf != null) {
                handleCommandPayload(device, peerId, buf.toByteArray())
            }
        }
    }

    private fun handleCommandPayload(device: BluetoothDevice, peerId: String, payload: ByteArray) {
        lastChallengePayloads.remove(peerId)
        scope.launch {
            val action = processor.processCommand(peerId, payload, isDaemonArmed)
            val key = keyProvider()
            when (action) {
                is BleCommandProcessor.ActionResult.Rejected -> {
                    Log.w(TAG, "BLE command rejected: status=${action.status} reason=${action.reason}")
                    if (action.authFailure) {
                        onAuthFailureAlert(action.reason)
                    }
                    action.responseBytes?.let { sendNotification(device, it) }
                }

                is BleCommandProcessor.ActionResult.StartP2p -> {
                    val startRes = p2pController.startGroup(
                        credentials = action.credentials,
                        hasActiveTlsSession = hasActiveTlsSession(),
                    )
                    // Re-check armed posture after group formation in case kill switch fired mid-creation
                    if (startRes.ok && !isDaemonArmed()) {
                        p2pController.stopGroup()
                        if (key != null && key.size == BleP2pCrypto.KEY_LENGTH) {
                            val rsp = BleP2pCrypto.signResponse(
                                bleKey = key,
                                status = BleP2pCrypto.STATUS_ERR_DISARMED,
                                ipv4Be = 0,
                                tlsPort = 0,
                                band = BleP2pCrypto.BAND_UNKNOWN,
                                challenge = action.challenge,
                                clientNonce = action.clientNonce,
                            )
                            sendNotification(device, rsp)
                        }
                        return@launch
                    }
                    if (!startRes.ok) {
                        Log.w(TAG, "START_P2P failed: status=${startRes.status} errorCode=${startRes.errorCode} detail=${startRes.error}")
                    }
                    if (key != null && key.size == BleP2pCrypto.KEY_LENGTH) {
                        val includeEndpoint = startRes.ok ||
                            (startRes.errorCode == BleP2pCrypto.ERROR_HOTSPOT_ACTIVE && startRes.ownerIp.isNotEmpty())
                        val rsp = BleP2pCrypto.signResponse(
                            bleKey = key,
                            status = startRes.status,
                            ipv4Be = if (includeEndpoint) BleP2pCrypto.ipv4ToBigEndianInt(startRes.ownerIp) else 0,
                            tlsPort = if (includeEndpoint) tlsPortProvider() else 0,
                            band = startRes.band,
                            challenge = action.challenge,
                            clientNonce = action.clientNonce,
                            errorCode = startRes.errorCode,
                        )
                        sendNotification(device, rsp)
                    }
                }

                is BleCommandProcessor.ActionResult.StopP2p -> {
                    p2pController.stopGroup()
                    if (key != null && key.size == BleP2pCrypto.KEY_LENGTH) {
                        val rsp = BleP2pCrypto.signResponse(
                            bleKey = key,
                            status = BleP2pCrypto.STATUS_OK,
                            ipv4Be = 0,
                            tlsPort = 0,
                            band = BleP2pCrypto.BAND_UNKNOWN,
                            challenge = action.challenge,
                            clientNonce = action.clientNonce,
                        )
                        sendNotification(device, rsp)
                    }
                }

                is BleCommandProcessor.ActionResult.StatusQuery -> {
                    val snap = p2pController.currentSnapshot
                    if (key != null && key.size == BleP2pCrypto.KEY_LENGTH) {
                        val rsp = BleP2pCrypto.signResponse(
                            bleKey = key,
                            status = if (isDaemonArmed()) BleP2pCrypto.STATUS_OK else BleP2pCrypto.STATUS_ERR_DISARMED,
                            ipv4Be = if (snap.active) BleP2pCrypto.ipv4ToBigEndianInt(snap.ownerIp) else 0,
                            tlsPort = tlsPortProvider(),
                            band = snap.band,
                            challenge = action.challenge,
                            clientNonce = action.clientNonce,
                        )
                        sendNotification(device, rsp)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun sendNotification(device: BluetoothDevice, payload: ByteArray) {
        val srv = gattServer ?: return
        val ch = commandCharacteristic ?: return
        val peerId = device.address
        if (peerId != null && !subscribedDevices.contains(peerId)) {
            Log.w(TAG, "Skipping BLE response notification: peer did not subscribe to CCCD")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { srv.notifyCharacteristicChanged(device, ch, false, payload) }
        } else {
            ch.value = payload
            runCatching { srv.notifyCharacteristicChanged(device, ch, false) }
        }
    }

    companion object {
        private const val TAG = "MirrorGuardBLE"
        private const val MAX_PREPARED_WRITE_BYTES = 64
        private const val MIN_RESPONSE_MTU = BleP2pCrypto.RESPONSE_PAYLOAD_LENGTH + 3

        fun requiredPermissions(): List<String> = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
    }
}
