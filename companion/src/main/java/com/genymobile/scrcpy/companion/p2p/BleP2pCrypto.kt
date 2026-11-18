package com.genymobile.scrcpy.companion.p2p

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives & replay-protected command state machine for Stage 4
 * Routerless Wi-Fi P2P via Signed BLE.
 *
 * Wire & crypto format is bit-for-bit identical to {@code app/src/util/p2p_crypto.c}:
 *  - Rotating BLE Proximity ID (RPI, 8B): HMAC-SHA256(bleKey, "scrcpy-ble-rpi-v1" || epoch_be64)[0..7]
 *    where epoch = unixSec / 600 (rotates every 10 minutes; matches epoch - 1..+1).
 *  - Challenge READ (24B): challenge[16] || lastCounter_be64[8]
 *  - Command WRITE (58B): version(1) || opcode(1) || counter_be64(8) || clientNonce(16) || mac(32)
 *    mac = HMAC-SHA256(bleKey, "scrcpy-ble-cmd-v1" || version || opcode || counter_be64 || challenge || clientNonce)
 *  - Response NOTIFY (48B): header[16] || mac(32)
 *    header = version(1) || status(1) || ipv4_be(4) || port_be(2) || band(1) || reserved(7)
 *    mac = HMAC-SHA256(bleKey, "scrcpy-ble-rsp-v1" || header[16] || challenge || clientNonce)
 *  - Ephemeral Wi-Fi P2P credentials (NEVER sent over BLE):
 *    salt = challenge[16] || clientNonce[16]
 *    prk  = HMAC-SHA256(key=salt, data=bleKey)
 *    okm  = HMAC-SHA256(key=prk, data="scrcpy-p2p-cred-v1" || counter_be64 || 0x01)
 *    ssid = "DIRECT-SM-" + lower_hex(okm[0..5])   (22 chars, valid Android WifiP2pConfig)
 *    pass = base64url_nopad(okm[6..23])           (24 ASCII chars, 144-bit entropy)
 *
 * Pure JVM (no Android dependency) so it can be unit-tested thoroughly.
 */
object BleP2pCrypto {

    const val PROTOCOL_VERSION: Byte = 0x01
    const val RPI_ROTATION_SECONDS: Long = 600L
    const val KEY_LENGTH = 32
    const val RPI_LENGTH = 8
    const val CHALLENGE_LENGTH = 16
    const val NONCE_LENGTH = 16
    const val CHALLENGE_PAYLOAD_LENGTH = 24
    const val COMMAND_PAYLOAD_LENGTH = 58
    const val RESPONSE_HEADER_LENGTH = 16
    const val RESPONSE_PAYLOAD_LENGTH = 48

    const val OPCODE_START_P2P: Byte = 0x01
    const val OPCODE_STOP_P2P: Byte = 0x02
    const val OPCODE_STATUS: Byte = 0x03

    const val STATUS_OK: Byte = 0x00
    const val STATUS_ERR_AUTH: Byte = 0x01
    const val STATUS_ERR_DISARMED: Byte = 0x02
    const val STATUS_ERR_P2P_FAILED: Byte = 0x03
    const val STATUS_ERR_BUSY: Byte = 0x04

    // Sanitized failure subcodes carried in header[9] (covered by HMAC-SHA256)
    const val ERROR_NONE: Byte = 0x00
    const val ERROR_WIFI_DISABLED: Byte = 0x01
    const val ERROR_P2P_UNSUPPORTED: Byte = 0x02
    const val ERROR_P2P_BUSY: Byte = 0x03
    const val ERROR_P2P_DRIVER: Byte = 0x04
    const val ERROR_NO_PERMISSION: Byte = 0x05
    const val ERROR_INVALID_CONFIG: Byte = 0x06
    const val ERROR_TIMEOUT: Byte = 0x07
    const val ERROR_NO_CHANNEL: Byte = 0x08
    const val ERROR_GROUP_NOT_FORMED: Byte = 0x09
    const val ERROR_HOTSPOT_ACTIVE: Byte = 0x0A

    const val BAND_UNKNOWN: Byte = 0
    const val BAND_2GHZ: Byte = 2
    const val BAND_5GHZ: Byte = 5

    // BLE UUIDs (Service Data 16-bit 0xF5C2 + 128-bit GATT service/characteristics)
    const val ADV_SERVICE_DATA_UUID_16 = "0000F5C2-0000-1000-8000-00805F9B34FB"
    const val GATT_SERVICE_UUID = "7F2D0001-4C9A-4B6E-9E21-8C1A5F4D0001"
    const val GATT_CHAR_CHALLENGE_UUID = "7F2D0002-4C9A-4B6E-9E21-8C1A5F4D0001"
    const val GATT_CHAR_COMMAND_UUID = "7F2D0003-4C9A-4B6E-9E21-8C1A5F4D0001"
    const val GATT_CCCD_UUID = "00002902-0000-1000-8000-00805F9B34FB"

    private val DOMAIN_RPI = "scrcpy-ble-rpi-v1".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_CMD = "scrcpy-ble-cmd-v1".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_RSP = "scrcpy-ble-rsp-v1".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_CRED = "scrcpy-p2p-cred-v1".toByteArray(Charsets.US_ASCII)

    data class P2pCredentials(
        val ssid: String,
        val passphrase: String,
    )

    data class ParsedCommand(
        val opcode: Byte,
        val counter: Long,
        val clientNonce: ByteArray,
    )

    data class ParsedResponse(
        val status: Byte,
        val ipv4Be: Int,
        val tlsPort: Int,
        val band: Byte,
        val errorCode: Byte = ERROR_NONE,
    )

    fun parseHexKey(hex: String?): ByteArray? {
        if (hex == null) return null
        val cleaned = hex.trim().lowercase(Locale.US)
        if (cleaned.length != KEY_LENGTH * 2) return null
        val out = ByteArray(KEY_LENGTH)
        for (i in 0 until KEY_LENGTH) {
            val hi = Character.digit(cleaned[i * 2], 16)
            val lo = Character.digit(cleaned[i * 2 + 1], 16)
            if (hi == -1 || lo == -1) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun isValidHexKey(hex: String?): Boolean = parseHexKey(hex) != null

    fun currentEpoch(unixSec: Long): Long = Math.floorDiv(unixSec, RPI_ROTATION_SECONDS)

    fun computeRpi(bleKey: ByteArray, epoch: Long): ByteArray {
        require(bleKey.size == KEY_LENGTH) { "bleKey must be 32 bytes" }
        val msg = ByteBuffer.allocate(DOMAIN_RPI.size + 8)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DOMAIN_RPI)
            .putLong(epoch)
            .array()
        return hmacSha256(bleKey, msg).copyOfRange(0, RPI_LENGTH)
    }

    fun matchesRpi(bleKey: ByteArray, rpi: ByteArray, unixSec: Long): Boolean {
        if (bleKey.size != KEY_LENGTH || rpi.size != RPI_LENGTH) return false
        val epoch = currentEpoch(unixSec)
        var matched = false
        for (delta in -1L..1L) {
            if (MessageDigest.isEqual(computeRpi(bleKey, epoch + delta), rpi)) {
                matched = true
            }
        }
        return matched
    }

    fun encodeChallengePayload(challenge: ByteArray, lastCounter: Long): ByteArray {
        require(challenge.size == CHALLENGE_LENGTH)
        return ByteBuffer.allocate(CHALLENGE_PAYLOAD_LENGTH)
            .order(ByteOrder.BIG_ENDIAN)
            .put(challenge)
            .putLong(lastCounter)
            .array()
    }

    fun signCommand(
        bleKey: ByteArray,
        opcode: Byte,
        counter: Long,
        challenge: ByteArray,
        clientNonce: ByteArray,
    ): ByteArray {
        require(bleKey.size == KEY_LENGTH)
        require(challenge.size == CHALLENGE_LENGTH)
        require(clientNonce.size == NONCE_LENGTH)
        require(counter > 0L) { "counter must be positive" }

        val macInput = ByteBuffer.allocate(DOMAIN_CMD.size + 1 + 1 + 8 + CHALLENGE_LENGTH + NONCE_LENGTH)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DOMAIN_CMD)
            .put(PROTOCOL_VERSION)
            .put(opcode)
            .putLong(counter)
            .put(challenge)
            .put(clientNonce)
            .array()
        val mac = hmacSha256(bleKey, macInput)
        macInput.fill(0)

        return ByteBuffer.allocate(COMMAND_PAYLOAD_LENGTH)
            .order(ByteOrder.BIG_ENDIAN)
            .put(PROTOCOL_VERSION)
            .put(opcode)
            .putLong(counter)
            .put(clientNonce)
            .put(mac)
            .array()
            .also { mac.fill(0) }
    }

    fun verifyCommand(
        bleKey: ByteArray,
        payload: ByteArray,
        expectedChallenge: ByteArray,
        lastCounter: Long,
    ): ParsedCommand? {
        if (bleKey.size != KEY_LENGTH || payload.size != COMMAND_PAYLOAD_LENGTH || expectedChallenge.size != CHALLENGE_LENGTH) {
            return null
        }
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get()
        if (version != PROTOCOL_VERSION) return null
        val opcode = buf.get()
        val counter = buf.getLong()
        val clientNonce = ByteArray(NONCE_LENGTH)
        buf.get(clientNonce)
        val receivedMac = ByteArray(32)
        buf.get(receivedMac)

        if (counter <= lastCounter || counter < 0L) {
            return null
        }

        val macInput = ByteBuffer.allocate(DOMAIN_CMD.size + 1 + 1 + 8 + CHALLENGE_LENGTH + NONCE_LENGTH)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DOMAIN_CMD)
            .put(version)
            .put(opcode)
            .putLong(counter)
            .put(expectedChallenge)
            .put(clientNonce)
            .array()
        val expectedMac = hmacSha256(bleKey, macInput)
        macInput.fill(0)
        val ok = MessageDigest.isEqual(receivedMac, expectedMac)
        expectedMac.fill(0)
        receivedMac.fill(0)
        if (!ok) {
            return null
        }
        return ParsedCommand(opcode = opcode, counter = counter, clientNonce = clientNonce)
    }

    fun signResponse(
        bleKey: ByteArray,
        status: Byte,
        ipv4Be: Int,
        tlsPort: Int,
        band: Byte,
        challenge: ByteArray,
        clientNonce: ByteArray,
        errorCode: Byte = ERROR_NONE,
    ): ByteArray {
        require(bleKey.size == KEY_LENGTH)
        require(challenge.size == CHALLENGE_LENGTH)
        require(clientNonce.size == NONCE_LENGTH)

        val header = ByteBuffer.allocate(RESPONSE_HEADER_LENGTH)
            .order(ByteOrder.BIG_ENDIAN)
            .put(PROTOCOL_VERSION)
            .put(status)
            .putInt(ipv4Be)
            .putShort((tlsPort and 0xFFFF).toShort())
            .put(band)
            .put(errorCode)
            .put(ByteArray(6))
            .array()

        val macInput = ByteBuffer.allocate(DOMAIN_RSP.size + RESPONSE_HEADER_LENGTH + CHALLENGE_LENGTH + NONCE_LENGTH)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DOMAIN_RSP)
            .put(header)
            .put(challenge)
            .put(clientNonce)
            .array()
        val mac = hmacSha256(bleKey, macInput)
        macInput.fill(0)

        return ByteBuffer.allocate(RESPONSE_PAYLOAD_LENGTH)
            .put(header)
            .put(mac)
            .array()
            .also { mac.fill(0) }
    }

    fun verifyResponse(
        bleKey: ByteArray,
        payload: ByteArray,
        challenge: ByteArray,
        clientNonce: ByteArray,
    ): ParsedResponse? {
        if (bleKey.size != KEY_LENGTH || payload.size != RESPONSE_PAYLOAD_LENGTH ||
            challenge.size != CHALLENGE_LENGTH || clientNonce.size != NONCE_LENGTH
        ) {
            return null
        }
        val header = payload.copyOfRange(0, RESPONSE_HEADER_LENGTH)
        val receivedMac = payload.copyOfRange(RESPONSE_HEADER_LENGTH, RESPONSE_PAYLOAD_LENGTH)

        val macInput = ByteBuffer.allocate(DOMAIN_RSP.size + RESPONSE_HEADER_LENGTH + CHALLENGE_LENGTH + NONCE_LENGTH)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DOMAIN_RSP)
            .put(header)
            .put(challenge)
            .put(clientNonce)
            .array()
        val expectedMac = hmacSha256(bleKey, macInput)
        macInput.fill(0)
        val ok = MessageDigest.isEqual(receivedMac, expectedMac)
        expectedMac.fill(0)
        receivedMac.fill(0)
        if (!ok) {
            return null
        }

        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        if (buf.get() != PROTOCOL_VERSION) return null
        val status = buf.get()
        val ipv4Be = buf.getInt()
        val port = buf.getShort().toInt() and 0xFFFF
        val band = buf.get()
        val errorCode = buf.get()
        return ParsedResponse(
            status = status,
            ipv4Be = ipv4Be,
            tlsPort = port,
            band = band,
            errorCode = errorCode,
        )
    }

    /**
     * Derive ephemeral per-session Wi-Fi Direct SSID + WPA2 passphrase locally via HKDF-SHA256.
     * Neither value is ever transmitted over BLE.
     */
    fun deriveCredentials(
        bleKey: ByteArray,
        challenge: ByteArray,
        clientNonce: ByteArray,
        counter: Long,
    ): P2pCredentials {
        require(bleKey.size == KEY_LENGTH)
        require(challenge.size == CHALLENGE_LENGTH)
        require(clientNonce.size == NONCE_LENGTH)
        require(counter > 0L) { "counter must be positive" }

        // HKDF-Extract(salt = challenge || clientNonce, IKM = bleKey)
        val salt = ByteArray(CHALLENGE_LENGTH + NONCE_LENGTH)
        System.arraycopy(challenge, 0, salt, 0, CHALLENGE_LENGTH)
        System.arraycopy(clientNonce, 0, salt, CHALLENGE_LENGTH, NONCE_LENGTH)
        val prk = hmacSha256(salt, bleKey)
        salt.fill(0)

        // HKDF-Expand(PRK, info = "scrcpy-p2p-cred-v1" || counter_be64, L = 32)
        val expandInput = ByteBuffer.allocate(DOMAIN_CRED.size + 8 + 1)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DOMAIN_CRED)
            .putLong(counter)
            .put(0x01.toByte())
            .array()
        val okm = hmacSha256(prk, expandInput)
        prk.fill(0)
        expandInput.fill(0)

        val ssidSuffix = toLowerHex(okm, 0, 6)
        val ssid = "DIRECT-SM-$ssidSuffix"
        val passBytes = okm.copyOfRange(6, 24) // 18 bytes -> 24 base64url chars
        val passphrase = Base64.getUrlEncoder().withoutPadding().encodeToString(passBytes)
        passBytes.fill(0)
        okm.fill(0)

        return P2pCredentials(ssid = ssid, passphrase = passphrase)
    }

    fun ipv4ToBigEndianInt(ip: String): Int {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return 0
        var acc = 0
        for (p in parts) {
            val v = p.toIntOrNull() ?: return 0
            if (v !in 0..255) return 0
            acc = (acc shl 8) or v
        }
        return acc
    }

    fun bigEndianIntToIpv4(ip: Int): String =
        "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun toLowerHex(bytes: ByteArray, offset: Int, len: Int): String {
        val digits = "0123456789abcdef"
        val sb = StringBuilder(len * 2)
        for (i in offset until offset + len) {
            val v = bytes[i].toInt() and 0xFF
            sb.append(digits[v ushr 4])
            sb.append(digits[v and 0x0F])
        }
        return sb.toString()
    }
}

/**
 * Stateful, replay-protected BLE command processor (pure JVM for unit testing).
 *
 * Enforces:
 *  - Per-peer single-use 16-byte challenge with 15s TTL (immediately burned on write).
 *  - Persisted strictly-increasing 64-bit monotonic counter.
 *  - Per-peer exponential backoff after 5 consecutive auth failures.
 *  - Daemon armed-state enforcement before allowing START_P2P.
 */
class BleCommandProcessor(
    private val keyProvider: () -> ByteArray?,
    private val counterLoad: () -> Long,
    private val counterSave: (Long) -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val random: SecureRandom = SecureRandom(),
) {

    data class ActiveChallenge(
        val bytes: ByteArray,
        val issuedAtMs: Long,
    )

    private class PeerThrottle {
        var failures: Int = 0
        var blockedUntilMs: Long = 0L
    }

    sealed interface ActionResult {
        data class StartP2p(
            val credentials: BleP2pCrypto.P2pCredentials,
            val challenge: ByteArray,
            val clientNonce: ByteArray,
            val counter: Long,
        ) : ActionResult

        data class StopP2p(
            val challenge: ByteArray,
            val clientNonce: ByteArray,
        ) : ActionResult

        data class StatusQuery(
            val challenge: ByteArray,
            val clientNonce: ByteArray,
        ) : ActionResult

        data class Rejected(
            val status: Byte,
            val reason: String,
            val responseBytes: ByteArray?,
            val authFailure: Boolean,
        ) : ActionResult
    }

    private val challenges = ConcurrentHashMap<String, ActiveChallenge>()
    private val throttles = ConcurrentHashMap<String, PeerThrottle>()

    @Volatile
    private var lastCounter: Long = counterLoad()

    fun issueChallenge(peerId: String): ByteArray? {
        if (isBlocked(peerId)) return null
        val key = keyProvider() ?: return null
        if (key.size != BleP2pCrypto.KEY_LENGTH) return null

        if (challenges.size > MAX_PEERS) {
            challenges.clear()
        }
        val challenge = ByteArray(BleP2pCrypto.CHALLENGE_LENGTH)
        random.nextBytes(challenge)
        challenges[peerId] = ActiveChallenge(challenge, nowMs())
        return BleP2pCrypto.encodeChallengePayload(challenge, lastCounter)
    }

    fun clearPeer(peerId: String) {
        challenges.remove(peerId)
    }

    @Synchronized
    fun reloadCounter() {
        lastCounter = counterLoad()
        challenges.clear()
    }

    @Synchronized
    fun processCommand(
        peerId: String,
        payload: ByteArray,
        isDaemonArmed: () -> Boolean,
    ): ActionResult {
        if (isBlocked(peerId)) {
            return ActionResult.Rejected(
                status = BleP2pCrypto.STATUS_ERR_AUTH,
                reason = "BLE peer rate-limited",
                responseBytes = null,
                authFailure = true,
            )
        }

        // Single-use challenge: burn immediately regardless of verification result
        val active = challenges.remove(peerId)
        val key = keyProvider()
        if (active == null || key == null || key.size != BleP2pCrypto.KEY_LENGTH) {
            recordFailure(peerId)
            return ActionResult.Rejected(
                status = BleP2pCrypto.STATUS_ERR_AUTH,
                reason = "Missing active challenge or BLE key",
                responseBytes = null,
                authFailure = true,
            )
        }

        if (nowMs() - active.issuedAtMs > CHALLENGE_TTL_MS) {
            recordFailure(peerId)
            return ActionResult.Rejected(
                status = BleP2pCrypto.STATUS_ERR_AUTH,
                reason = "Challenge expired",
                responseBytes = null,
                authFailure = true,
            )
        }

        val parsed = BleP2pCrypto.verifyCommand(key, payload, active.bytes, lastCounter)
        if (parsed == null) {
            recordFailure(peerId)
            return ActionResult.Rejected(
                status = BleP2pCrypto.STATUS_ERR_AUTH,
                reason = "Invalid BLE MAC or replayed counter",
                responseBytes = null,
                authFailure = true,
            )
        }

        // Authentic command -> reset peer throttle & persist counter before executing
        throttles.remove(peerId)
        lastCounter = parsed.counter
        counterSave(parsed.counter)

        return when (parsed.opcode) {
            BleP2pCrypto.OPCODE_START_P2P -> {
                if (!isDaemonArmed()) {
                    val rsp = BleP2pCrypto.signResponse(
                        bleKey = key,
                        status = BleP2pCrypto.STATUS_ERR_DISARMED,
                        ipv4Be = 0,
                        tlsPort = 0,
                        band = BleP2pCrypto.BAND_UNKNOWN,
                        challenge = active.bytes,
                        clientNonce = parsed.clientNonce,
                    )
                    ActionResult.Rejected(
                        status = BleP2pCrypto.STATUS_ERR_DISARMED,
                        reason = "Daemon is disarmed",
                        responseBytes = rsp,
                        authFailure = false,
                    )
                } else {
                    val creds = BleP2pCrypto.deriveCredentials(
                        bleKey = key,
                        challenge = active.bytes,
                        clientNonce = parsed.clientNonce,
                        counter = parsed.counter,
                    )
                    ActionResult.StartP2p(
                        credentials = creds,
                        challenge = active.bytes,
                        clientNonce = parsed.clientNonce,
                        counter = parsed.counter,
                    )
                }
            }

            BleP2pCrypto.OPCODE_STOP_P2P -> ActionResult.StopP2p(
                challenge = active.bytes,
                clientNonce = parsed.clientNonce,
            )

            BleP2pCrypto.OPCODE_STATUS -> ActionResult.StatusQuery(
                challenge = active.bytes,
                clientNonce = parsed.clientNonce,
            )

            else -> {
                val rsp = BleP2pCrypto.signResponse(
                    bleKey = key,
                    status = BleP2pCrypto.STATUS_ERR_AUTH,
                    ipv4Be = 0,
                    tlsPort = 0,
                    band = BleP2pCrypto.BAND_UNKNOWN,
                    challenge = active.bytes,
                    clientNonce = parsed.clientNonce,
                )
                ActionResult.Rejected(
                    status = BleP2pCrypto.STATUS_ERR_AUTH,
                    reason = "Unknown opcode ${parsed.opcode}",
                    responseBytes = rsp,
                    authFailure = true,
                )
            }
        }
    }

    private fun isBlocked(peerId: String): Boolean {
        val st = throttles[peerId] ?: return false
        synchronized(st) {
            return nowMs() < st.blockedUntilMs
        }
    }

    private fun recordFailure(peerId: String) {
        if (throttles.size > MAX_PEERS) {
            throttles.clear()
        }
        val st = throttles.computeIfAbsent(peerId) { PeerThrottle() }
        synchronized(st) {
            st.failures++
            if (st.failures >= RATE_LIMIT_THRESHOLD) {
                val exp = (st.failures - RATE_LIMIT_THRESHOLD).coerceAtMost(5)
                val backoff = (RATE_LIMIT_BASE_MS shl exp).coerceAtMost(RATE_LIMIT_MAX_MS)
                st.blockedUntilMs = nowMs() + backoff
            }
        }
    }

    companion object {
        const val CHALLENGE_TTL_MS = 15_000L
        private const val RATE_LIMIT_THRESHOLD = 5
        private const val RATE_LIMIT_BASE_MS = 2_000L
        private const val RATE_LIMIT_MAX_MS = 60_000L
        private const val MAX_PEERS = 64
    }
}
