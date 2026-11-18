package com.genymobile.scrcpy.companion

import com.genymobile.scrcpy.companion.p2p.BleCommandProcessor
import com.genymobile.scrcpy.companion.p2p.BleP2pCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleP2pCryptoTest {

    // Shared fixed test vector also verified in C (app/tests/test_p2p.c)
    private val testKeyHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    private val testChallenge = ByteArray(16) { (0x10 + it).toByte() }
    private val testClientNonce = ByteArray(16) { (0xA0 + it).toByte() }

    @Test
    fun rpiRotatesAcrossEpochsAndMatchesSkewWindow() {
        val key = BleP2pCrypto.parseHexKey(testKeyHex)!!
        val epoch = BleP2pCrypto.currentEpoch(1_700_000_000L)
        val rpiCurrent = BleP2pCrypto.computeRpi(key, epoch)
        val rpiNext = BleP2pCrypto.computeRpi(key, epoch + 1)
        val rpiOld = BleP2pCrypto.computeRpi(key, epoch - 2)

        assertEquals(8, rpiCurrent.size)
        // Golden cross-platform vector shared with C app/tests/test_p2p.c
        assertEquals("d0a009ff5858e8b9", rpiCurrent.joinToString("") { "%02x".format(it) })
        assertFalse(rpiCurrent.contentEquals(rpiNext))
        assertTrue(BleP2pCrypto.matchesRpi(key, rpiCurrent, 1_700_000_000L))
        assertTrue(BleP2pCrypto.matchesRpi(key, rpiNext, 1_700_000_000L))
        assertFalse(BleP2pCrypto.matchesRpi(key, rpiOld, 1_700_000_000L))
    }

    @Test
    fun hkdfDerivesValidAndroidWifiDirectCredentials() {
        val key = BleP2pCrypto.parseHexKey(testKeyHex)!!
        val creds1 = BleP2pCrypto.deriveCredentials(key, testChallenge, testClientNonce, 42L)
        val creds2 = BleP2pCrypto.deriveCredentials(key, testChallenge, testClientNonce, 43L)

        // Android WifiP2pConfig requires ^DIRECT-[a-zA-Z0-9]{2}-.{1,23}$
        assertEquals("DIRECT-SM-76048c4050d4", creds1.ssid)
        assertEquals("wObN_49tpDRj7OCHqvH7gP3p", creds1.passphrase)
        assertTrue(creds1.ssid.matches(Regex("^DIRECT-SM-[0-9a-f]{12}$")))
        assertEquals(24, creds1.passphrase.length)
        assertTrue(creds1.passphrase.matches(Regex("^[A-Za-z0-9_-]{24}$")))
        // Fresh counter produces completely fresh SSID & passphrase
        assertNotEquals(creds1.ssid, creds2.ssid)
        assertNotEquals(creds1.passphrase, creds2.passphrase)

        // Zero or negative counters must be rejected
        var threwZero = false
        try {
            BleP2pCrypto.deriveCredentials(key, testChallenge, testClientNonce, 0L)
        } catch (_: IllegalArgumentException) {
            threwZero = true
        }
        assertTrue(threwZero)
    }

    @Test
    fun signedCommandRejectsReplayAndTampering() {
        val key = BleP2pCrypto.parseHexKey(testKeyHex)!!
        var savedCounter = 10L
        var clockMs = 100_000L

        val proc = BleCommandProcessor(
            keyProvider = { key },
            counterLoad = { savedCounter },
            counterSave = { savedCounter = it },
            nowMs = { clockMs },
        )

        val chPayload = proc.issueChallenge("peer-1")!!
        val ch = chPayload.copyOfRange(0, 16)
        val cmd = BleP2pCrypto.signCommand(
            bleKey = key,
            opcode = BleP2pCrypto.OPCODE_START_P2P,
            counter = 11L,
            challenge = ch,
            clientNonce = testClientNonce,
        )

        // Valid signed command succeeds
        val res = proc.processCommand("peer-1", cmd) { true }
        assertTrue(res is BleCommandProcessor.ActionResult.StartP2p)
        assertEquals(11L, savedCounter)

        // Exact replay fails immediately (challenge burned + counter <= lastCounter)
        val replay = proc.processCommand("peer-1", cmd) { true }
        assertTrue(replay is BleCommandProcessor.ActionResult.Rejected)

        // New challenge with old counter=11 also fails
        val ch2 = proc.issueChallenge("peer-1")!!.copyOfRange(0, 16)
        val staleCounterCmd = BleP2pCrypto.signCommand(
            bleKey = key,
            opcode = BleP2pCrypto.OPCODE_START_P2P,
            counter = 11L,
            challenge = ch2,
            clientNonce = testClientNonce,
        )
        assertTrue(proc.processCommand("peer-1", staleCounterCmd) { true } is BleCommandProcessor.ActionResult.Rejected)

        // Tampered MAC fails
        val ch3 = proc.issueChallenge("peer-1")!!.copyOfRange(0, 16)
        val tampered = BleP2pCrypto.signCommand(
            bleKey = key,
            opcode = BleP2pCrypto.OPCODE_START_P2P,
            counter = 12L,
            challenge = ch3,
            clientNonce = testClientNonce,
        )
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        assertTrue(proc.processCommand("peer-1", tampered) { true } is BleCommandProcessor.ActionResult.Rejected)
        assertEquals(11L, savedCounter) // Counter was NOT advanced on failure
    }

    @Test
    fun disarmedDaemonRejectsStartP2pWithSignedStatus() {
        val key = BleP2pCrypto.parseHexKey(testKeyHex)!!
        var savedCounter = 0L
        val proc = BleCommandProcessor(
            keyProvider = { key },
            counterLoad = { savedCounter },
            counterSave = { savedCounter = it },
        )
        val ch = proc.issueChallenge("peer-1")!!.copyOfRange(0, 16)
        val cmd = BleP2pCrypto.signCommand(key, BleP2pCrypto.OPCODE_START_P2P, 1L, ch, testClientNonce)

        val res = proc.processCommand("peer-1", cmd) { false }
        assertTrue(res is BleCommandProcessor.ActionResult.Rejected)
        val rej = res as BleCommandProcessor.ActionResult.Rejected
        assertEquals(BleP2pCrypto.STATUS_ERR_DISARMED, rej.status)
        assertFalse(rej.authFailure)
        assertNotNull(rej.responseBytes)

        val parsedRsp = BleP2pCrypto.verifyResponse(key, rej.responseBytes!!, ch, testClientNonce)
        assertNotNull(parsedRsp)
        assertEquals(BleP2pCrypto.STATUS_ERR_DISARMED, parsedRsp!!.status)
    }

    @Test
    fun challengeExpiresAfterTtlAndRateLimitsRepeatedFailures() {
        val key = BleP2pCrypto.parseHexKey(testKeyHex)!!
        var clockMs = 1_000_000L
        val proc = BleCommandProcessor(
            keyProvider = { key },
            counterLoad = { 0L },
            counterSave = { },
            nowMs = { clockMs },
        )

        val ch = proc.issueChallenge("attacker")!!.copyOfRange(0, 16)
        clockMs += BleCommandProcessor.CHALLENGE_TTL_MS + 1L
        val expiredCmd = BleP2pCrypto.signCommand(key, BleP2pCrypto.OPCODE_START_P2P, 1L, ch, testClientNonce)
        assertTrue(proc.processCommand("attacker", expiredCmd) { true } is BleCommandProcessor.ActionResult.Rejected)

        // 4 more bad attempts -> 5th triggers rate limit
        for (i in 0 until 4) {
            proc.processCommand("attacker", ByteArray(BleP2pCrypto.COMMAND_PAYLOAD_LENGTH)) { true }
        }
        assertNull(proc.issueChallenge("attacker"))
        // After backoff window elapses, challenge succeeds again
        clockMs += 3_000L
        assertNotNull(proc.issueChallenge("attacker"))
    }

    @Test
    fun responseSignAndVerifyRoundTrip() {
        val key = BleP2pCrypto.parseHexKey(testKeyHex)!!
        val ipBe = BleP2pCrypto.ipv4ToBigEndianInt("192.168.49.1")
        val rsp = BleP2pCrypto.signResponse(
            bleKey = key,
            status = BleP2pCrypto.STATUS_OK,
            ipv4Be = ipBe,
            tlsPort = 27183,
            band = BleP2pCrypto.BAND_5GHZ,
            challenge = testChallenge,
            clientNonce = testClientNonce,
        )
        val parsed = BleP2pCrypto.verifyResponse(key, rsp, testChallenge, testClientNonce)
        assertNotNull(parsed)
        assertEquals(BleP2pCrypto.STATUS_OK, parsed!!.status)
        assertEquals("192.168.49.1", BleP2pCrypto.bigEndianIntToIpv4(parsed.ipv4Be))
        assertEquals(27183, parsed.tlsPort)
        assertEquals(BleP2pCrypto.BAND_5GHZ, parsed.band)
        assertEquals(BleP2pCrypto.ERROR_NONE, parsed.errorCode)

        // Error subcode round-trip + tamper detection
        val errRsp = BleP2pCrypto.signResponse(
            bleKey = key,
            status = BleP2pCrypto.STATUS_ERR_P2P_FAILED,
            ipv4Be = 0,
            tlsPort = 0,
            band = BleP2pCrypto.BAND_UNKNOWN,
            challenge = testChallenge,
            clientNonce = testClientNonce,
            errorCode = BleP2pCrypto.ERROR_WIFI_DISABLED,
        )
        val parsedErr = BleP2pCrypto.verifyResponse(key, errRsp, testChallenge, testClientNonce)
        assertNotNull(parsedErr)
        assertEquals(BleP2pCrypto.STATUS_ERR_P2P_FAILED, parsedErr!!.status)
        assertEquals(BleP2pCrypto.ERROR_WIFI_DISABLED, parsedErr.errorCode)

        errRsp[9] = BleP2pCrypto.ERROR_TIMEOUT
        assertNull(BleP2pCrypto.verifyResponse(key, errRsp, testChallenge, testClientNonce))

        // Hotspot active error subcode round-trip
        val hotspotRsp = BleP2pCrypto.signResponse(
            bleKey = key,
            status = BleP2pCrypto.STATUS_ERR_P2P_FAILED,
            ipv4Be = 0,
            tlsPort = 0,
            band = BleP2pCrypto.BAND_UNKNOWN,
            challenge = testChallenge,
            clientNonce = testClientNonce,
            errorCode = BleP2pCrypto.ERROR_HOTSPOT_ACTIVE,
        )
        val parsedHotspot = BleP2pCrypto.verifyResponse(key, hotspotRsp, testChallenge, testClientNonce)
        assertNotNull(parsedHotspot)
        assertEquals(BleP2pCrypto.ERROR_HOTSPOT_ACTIVE, parsedHotspot!!.errorCode)
    }

    @Test
    fun reloadCounterResetsInMemoryFloorAfterRepairing() {
        val key = BleP2pCrypto.parseHexKey(testKeyHex)!!
        var savedCounter = 50L
        val proc = BleCommandProcessor(
            keyProvider = { key },
            counterLoad = { savedCounter },
            counterSave = { savedCounter = it },
        )

        // Simulate re-pair resetting persisted counter back to 0
        savedCounter = 0L
        proc.reloadCounter()

        val chPayload = proc.issueChallenge("peer-repair")!!
        val ch = chPayload.copyOfRange(0, 16)
        val cmd = BleP2pCrypto.signCommand(key, BleP2pCrypto.OPCODE_STATUS, 1L, ch, testClientNonce)
        val res = proc.processCommand("peer-repair", cmd) { true }
        assertTrue(res is BleCommandProcessor.ActionResult.StatusQuery)
        assertEquals(1L, savedCounter)
    }
}
