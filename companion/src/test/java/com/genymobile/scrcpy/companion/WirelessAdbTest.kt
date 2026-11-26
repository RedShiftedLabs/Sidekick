package com.genymobile.scrcpy.companion

import com.genymobile.scrcpy.companion.engine.localadb.AdbX509Generator
import com.genymobile.scrcpy.companion.engine.localadb.Spake2Ed25519
import com.genymobile.scrcpy.companion.engine.localadb.WirelessAdbDiscovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.util.Base64

class WirelessAdbTest {

    @Test
    fun isLocalDeviceAddress_acceptsLoopbackAndLocalIp_rejectsForeignIp() {
        val localIp = InetAddress.getByName("192.168.1.42")
        val remoteLanIp = InetAddress.getByName("192.168.1.99")
        val publicIp = InetAddress.getByName("8.8.8.8")
        val localSet = setOf(localIp.address)

        assertTrue(WirelessAdbDiscovery.isLocalDeviceAddress(InetAddress.getByName("127.0.0.1"), localSet))
        assertTrue(WirelessAdbDiscovery.isLocalDeviceAddress(InetAddress.getByName("::1"), localSet))
        assertTrue(WirelessAdbDiscovery.isLocalDeviceAddress(localIp, localSet))
        assertFalse(WirelessAdbDiscovery.isLocalDeviceAddress(remoteLanIp, localSet))
        assertFalse(WirelessAdbDiscovery.isLocalDeviceAddress(publicIp, localSet))
    }

    @Test
    fun spake2Ed25519_generatesValid32BytePoint_andRejectsBadPeerLength() {
        val spake = Spake2Ed25519(password = "123456".toByteArray())
        val msg = spake.generateMessage()
        assertEquals(32, msg.size)

        var threw = false
        try {
            spake.processMessage(ByteArray(16))
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)

        val peerMsg = Spake2Ed25519(password = "654321".toByteArray()).generateMessage()
        val key1 = spake.processMessage(peerMsg)
        val key2 = Spake2Ed25519(password = "000000".toByteArray()).processMessage(peerMsg)
        assertEquals(64, key1.size)
        assertEquals(64, key2.size)
        assertFalse(key1.contentEquals(key2))
    }

    @Test
    fun adbX509Generator_buildsSelfSignedCertAndSpkiPin() {
        val tempDir = kotlin.io.path.createTempDirectory("adb_x509_test").toFile()
        try {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048)
            val kp = kpg.generateKeyPair()
            val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded)
            val privFile = File(tempDir, "adbkey")
            privFile.writeText("-----BEGIN PRIVATE KEY-----\n$b64\n-----END PRIVATE KEY-----\n")

            val identity = AdbX509Generator.loadOrBuildIdentity(privFile)
            val pin = AdbX509Generator.spkiSha256Hex(identity.certificate)

            assertEquals(64, pin.length)
            assertTrue(pin.all { it in '0'..'9' || it in 'a'..'f' })
            assertNotEquals("", identity.certificate.subjectX500Principal.name)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
