package com.genymobile.scrcpy.companion.engine.localadb

import android.annotation.SuppressLint
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * TLSv1.3 ADB Pairing (_adb-tls-pairing._tcp) & Shell/Sync Client (_adb-tls-connect._tcp)
 * with server SPKI certificate pinning (TOFU).
 */
object AdbTlsClient {

    private const val TAG = "AdbTlsClient"
    private const val CONNECT_TIMEOUT_MS = 5000
    private const val READ_TIMEOUT_MS = 10_000

    private const val CMD_CNXN = 0x4e584e43
    private const val CMD_OPEN = 0x4e45504f
    private const val CMD_OKAY = 0x59414b4f
    private const val CMD_CLSE = 0x45534c43
    private const val CMD_WRTE = 0x45545257
    private const val CMD_STLS = 0x534c5453

    private const val ADB_VERSION = 0x01000001
    private const val ADB_MAX_DATA = 1024 * 1024

    private const val PAIRING_VERSION = 1
    private const val PAIRING_TYPE_SPAKE2_MSG = 0
    private const val PAIRING_TYPE_PEER_INFO = 1
    private const val PEER_INFO_SIZE = 8192

    data class ShellResult(
        val exitCode: Int,
        val output: String,
    )

    /**
     * Pairs this device's ADB RSA key with Android's Wireless Debugging pairing endpoint
     * over TLSv1.3 + SPAKE2 using the 6-digit pairing code, and returns the server SPKI SHA-256 pin.
     */
    fun pair(
        host: String,
        port: Int,
        pairingCode: String,
        identity: AdbX509Generator.TlsIdentity,
        adbPubKeyBytes: ByteArray,
    ): String {
        val codeBytes = pairingCode.trim().toByteArray(Charsets.UTF_8)
        require(codeBytes.size == 6 && pairingCode.all { it.isDigit() }) {
            "Pairing code must be 6 digits"
        }

        val capturedPin = arrayOfNulls<String>(1)
        val sslContext = buildTlsContext(identity, expectedPin = null, capturedPin = capturedPin)

        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        plain.soTimeout = READ_TIMEOUT_MS
        val ssl = (sslContext.socketFactory.createSocket(plain, host, port, true) as SSLSocket).apply {
            enabledProtocols = arrayOf("TLSv1.3")
            startHandshake()
        }

        ssl.use { sock ->
            val ekm = exportAdbKeyingMaterial(sock)
            val password = ekm + codeBytes
            val spake = Spake2Ed25519(password = password)
            val clientSpakeMsg = spake.generateMessage()

            val out = DataOutputStream(sock.outputStream)
            val inp = DataInputStream(sock.inputStream)

            // 1. Exchange SPAKE2_MSG packets
            writePairingPacket(out, PAIRING_TYPE_SPAKE2_MSG, clientSpakeMsg)
            val (serverType, serverSpakeMsg) = readPairingPacket(inp)
            if (serverType != PAIRING_TYPE_SPAKE2_MSG) {
                throw IOException("Expected SPAKE2_MSG from pairing server, got $serverType")
            }

            val rawShared = spake.processMessage(serverSpakeMsg)
            val aesKey = hkdfSha256(
                ikm = rawShared,
                info = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.UTF_8),
                length = 16,
            )

            // 2. Exchange encrypted PeerInfo (8192 bytes: type=0 + null-terminated ADB pubkey)
            val plainPeerInfo = ByteArray(PEER_INFO_SIZE)
            plainPeerInfo[0] = 0 // ADB_RSA_PUB_KEY
            val copyLen = minOf(adbPubKeyBytes.size, PEER_INFO_SIZE - 1)
            System.arraycopy(adbPubKeyBytes, 0, plainPeerInfo, 1, copyLen)

            val encClientInfo = aesGcmEncrypt(aesKey, sequence = 0L, plainPeerInfo)
            writePairingPacket(out, PAIRING_TYPE_PEER_INFO, encClientInfo)

            val (infoType, encServerInfo) = readPairingPacket(inp)
            if (infoType != PAIRING_TYPE_PEER_INFO) {
                throw IOException("Expected PEER_INFO from pairing server, got $infoType")
            }
            aesGcmDecrypt(aesKey, sequence = 0L, encServerInfo)

            return capturedPin[0] ?: throw IOException("Server certificate pin missing")
        }
    }

    /**
     * Opens a TLSv1.3 ADB session to [_adb-tls-connect._tcp], verifies server certificate pin
     * (or captures on first use), and returns a reusable session for shell/sync commands.
     */
    fun connect(
        host: String,
        port: Int,
        identity: AdbX509Generator.TlsIdentity,
        expectedServerPin: String?,
        onPinCaptured: (String) -> Unit,
    ): AdbTlsSession {
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        plain.soTimeout = READ_TIMEOUT_MS

        val plainIn = DataInputStream(plain.inputStream)
        val plainOut = DataOutputStream(plain.outputStream)

        // Send initial CNXN over plain socket to trigger STLS upgrade from adbd
        writeAdbPacket(
            plainOut,
            CMD_CNXN,
            ADB_VERSION,
            ADB_MAX_DATA,
            "host::features=shell_v2,cmd,stat_v2,ls_v2\u0000".toByteArray(Charsets.UTF_8),
        )

        val resp = readAdbPacket(plainIn)
        if (resp.command != CMD_STLS) {
            plain.close()
            throw IOException("Expected STLS from adbd TLS endpoint, got 0x${resp.command.toString(16)}")
        }
        writeAdbPacket(plainOut, CMD_STLS, 0x01000000, 0, ByteArray(0))

        val capturedPin = arrayOfNulls<String>(1)
        val sslContext = buildTlsContext(identity, expectedPin = expectedServerPin, capturedPin = capturedPin)
        val ssl = (sslContext.socketFactory.createSocket(plain, host, port, true) as SSLSocket).apply {
            enabledProtocols = arrayOf("TLSv1.3")
            startHandshake()
        }

        val pin = capturedPin[0]
        if (pin != null && expectedServerPin.isNullOrEmpty()) {
            onPinCaptured(pin)
        }

        val tlsIn = DataInputStream(ssl.inputStream)
        val tlsOut = DataOutputStream(ssl.outputStream)

        // Read CNXN inside TLS
        val cnxn = readAdbPacket(tlsIn)
        if (cnxn.command != CMD_CNXN) {
            ssl.close()
            throw IOException("Expected CNXN after TLS handshake, got 0x${cnxn.command.toString(16)}")
        }

        return AdbTlsSession(ssl, tlsIn, tlsOut)
    }

    class AdbTlsSession(
        private val socket: SSLSocket,
        private val input: DataInputStream,
        private val output: DataOutputStream,
    ) : AutoCloseable {

        private var nextLocalId = 1

        fun shell(command: String): ShellResult {
            val localId = nextLocalId++
            writeAdbPacket(output, CMD_OPEN, localId, 0, "shell:$command\u0000".toByteArray(Charsets.UTF_8))

            val sb = StringBuilder()
            var remoteId = 0
            while (true) {
                val pkt = readAdbPacket(input)
                when (pkt.command) {
                    CMD_OKAY -> {
                        if (pkt.arg1 == localId && remoteId == 0) {
                            remoteId = pkt.arg0
                        }
                    }
                    CMD_WRTE -> {
                        if (pkt.arg1 == localId) {
                            sb.append(String(pkt.payload, Charsets.UTF_8))
                            writeAdbPacket(output, CMD_OKAY, localId, pkt.arg0, ByteArray(0))
                        }
                    }
                    CMD_CLSE -> {
                        if (pkt.arg1 == localId) {
                            writeAdbPacket(output, CMD_CLSE, localId, pkt.arg0, ByteArray(0))
                            break
                        }
                    }
                }
            }
            return ShellResult(exitCode = 0, output = sb.toString())
        }

        fun push(localFile: File, remotePath: String, mode: Int = 0b110_100_100) {
            val localId = nextLocalId++
            writeAdbPacket(output, CMD_OPEN, localId, 0, "sync:\u0000".toByteArray(Charsets.UTF_8))

            var remoteId = 0
            while (remoteId == 0) {
                val pkt = readAdbPacket(input)
                if (pkt.command == CMD_OKAY && pkt.arg1 == localId) {
                    remoteId = pkt.arg0
                } else if (pkt.command == CMD_CLSE && pkt.arg1 == localId) {
                    throw IOException("sync stream closed before OKAY")
                }
            }

            // SEND "<path>,<mode>"
            val sendSpec = "$remotePath,${0x8000 or mode}".toByteArray(Charsets.UTF_8)
            val syncPayload = ByteArrayOutputStream()
            syncPayload.write("SEND".toByteArray(Charsets.US_ASCII))
            syncPayload.write(leInt(sendSpec.size))
            syncPayload.write(sendSpec)

            val buf = ByteArray(65536)
            FileInputStream(localFile).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    syncPayload.write("DATA".toByteArray(Charsets.US_ASCII))
                    syncPayload.write(leInt(n))
                    syncPayload.write(buf, 0, n)
                    flushSyncBytes(localId, remoteId, syncPayload.toByteArray())
                    syncPayload.reset()
                }
            }

            val mtime = (localFile.lastModified() / 1000L).toInt()
            val doneBytes = ByteArrayOutputStream()
            doneBytes.write("DONE".toByteArray(Charsets.US_ASCII))
            doneBytes.write(leInt(mtime))
            flushSyncBytes(localId, remoteId, doneBytes.toByteArray())

            // Wait for sync OKAY / FAIL response inside WRTE
            var done = false
            while (!done) {
                val pkt = readAdbPacket(input)
                when (pkt.command) {
                    CMD_WRTE -> {
                        if (pkt.arg1 == localId) {
                            writeAdbPacket(output, CMD_OKAY, localId, pkt.arg0, ByteArray(0))
                            if (pkt.payload.size >= 4) {
                                val tag = String(pkt.payload, 0, 4, Charsets.US_ASCII)
                                if (tag == "FAIL") {
                                    throw IOException("ADB sync push failed: ${String(pkt.payload)}")
                                }
                                if (tag == "OKAY") {
                                    done = true
                                }
                            }
                        }
                    }
                    CMD_CLSE -> {
                        if (pkt.arg1 == localId) {
                            done = true
                        }
                    }
                }
            }

            writeAdbPacket(output, CMD_CLSE, localId, remoteId, ByteArray(0))
        }

        private fun flushSyncBytes(localId: Int, remoteId: Int, data: ByteArray) {
            writeAdbPacket(output, CMD_WRTE, localId, remoteId, data)
            while (true) {
                val pkt = readAdbPacket(input)
                if (pkt.command == CMD_OKAY && pkt.arg1 == localId) {
                    break
                } else if (pkt.command == CMD_CLSE && pkt.arg1 == localId) {
                    throw IOException("sync stream closed during transfer")
                }
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    private data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray,
    )

    internal fun buildAdbPacketBytes(command: Int, arg0: Int, arg1: Int, payload: ByteArray): ByteArray {
        var checksum = 0
        for (b in payload) {
            checksum += (b.toInt() and 0xff)
        }
        val buf = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(command)
        buf.putInt(arg0)
        buf.putInt(arg1)
        buf.putInt(payload.size)
        buf.putInt(checksum)
        buf.putInt(command xor -1)
        buf.put(payload)
        return buf.array()
    }

    private fun writeAdbPacket(out: DataOutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        out.write(buildAdbPacketBytes(command, arg0, arg1, payload))
        out.flush()
    }

    private fun readAdbPacket(inp: DataInputStream): AdbPacket {
        val hdr = ByteArray(24)
        inp.readFully(hdr)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int
        val arg0 = bb.int
        val arg1 = bb.int
        val len = bb.int
        bb.int // checksum
        val magic = bb.int
        if (magic != (cmd xor -1) || len < 0 || len > ADB_MAX_DATA) {
            throw IOException("Corrupt ADB packet header: cmd=0x${cmd.toString(16)}, len=$len")
        }
        val payload = ByteArray(len)
        if (len > 0) {
            inp.readFully(payload)
        }
        return AdbPacket(cmd, arg0, arg1, payload)
    }

    private fun writePairingPacket(out: DataOutputStream, type: Int, payload: ByteArray) {
        val hdr = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
            .put(PAIRING_VERSION.toByte())
            .put(type.toByte())
            .putInt(payload.size)
            .array()
        out.write(hdr)
        out.write(payload)
        out.flush()
    }

    private fun readPairingPacket(inp: DataInputStream): Pair<Int, ByteArray> {
        val hdr = ByteArray(6)
        inp.readFully(hdr)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        val version = bb.get().toInt() and 0xff
        val type = bb.get().toInt() and 0xff
        val size = bb.int
        if (version != PAIRING_VERSION || size < 0 || size > 16384) {
            throw IOException("Invalid pairing packet header: v=$version, size=$size")
        }
        val payload = ByteArray(size)
        inp.readFully(payload)
        return type to payload
    }

    @SuppressLint("PrivateApi")
    private fun exportAdbKeyingMaterial(socket: SSLSocket): ByteArray {
        val conscryptCls = Class.forName("com.android.org.conscrypt.Conscrypt")
        val method = conscryptCls.getMethod(
            "exportKeyingMaterial",
            SSLSocket::class.java,
            String::class.java,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
        )
        return method.invoke(null, socket, "adb-label", null, 64) as ByteArray
    }

    private fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val t1 = mac.doFinal(info + byteArrayOf(1))
        return t1.copyOf(length)
    }

    private fun aesGcmEncrypt(key: ByteArray, sequence: Long, plaintext: ByteArray): ByteArray {
        val iv = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(sequence).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(plaintext)
    }

    private fun aesGcmDecrypt(key: ByteArray, sequence: Long, ciphertext: ByteArray): ByteArray {
        val iv = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(sequence).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun buildTlsContext(
        identity: AdbX509Generator.TlsIdentity,
        expectedPin: String?,
        capturedPin: Array<String?>,
    ): SSLContext {
        val km = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf("adb")
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = "adb"
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = null
            override fun getCertificateChain(alias: String?) = arrayOf(identity.certificate)
            override fun getPrivateKey(alias: String?): PrivateKey = identity.privateKey
        }

        @SuppressLint("CustomX509TrustManager")
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("Missing adbd TLS certificate")
                val actualPin = AdbX509Generator.spkiSha256Hex(leaf)
                if (!expectedPin.isNullOrEmpty() && !actualPin.equals(expectedPin, ignoreCase = true)) {
                    throw CertificateException("adbd server certificate pin mismatch")
                }
                capturedPin[0] = actualPin
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        return SSLContext.getInstance("TLSv1.3").apply {
            init(arrayOf<KeyManager>(km), arrayOf<TrustManager>(tm), null)
        }
    }

    private fun leInt(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
}
