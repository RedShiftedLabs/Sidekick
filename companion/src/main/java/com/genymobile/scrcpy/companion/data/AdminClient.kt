package com.genymobile.scrcpy.companion.data

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Strictly loopback-only (127.0.0.1) client for the scrcpy TLS daemon AdminServer.
 */
class AdminClient(private val config: AdminConfig) {

    private fun openSocket(readTimeoutMs: Int): Socket {
        if (!config.isConfigured) {
            throw IOException("Companion app is not linked to daemon")
        }
        val socket = Socket()
        socket.tcpNoDelay = true
        // Strictly connect to IPv4 loopback 127.0.0.1 — never a remote network host
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        socket.connect(InetSocketAddress(loopback, config.port), CONNECT_TIMEOUT_MS)
        socket.soTimeout = readTimeoutMs
        return socket
    }

    private fun sendCommand(command: String): String {
        openSocket(READ_TIMEOUT_MS).use { socket ->
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            writer.write("AUTH ${config.token}\n$command\n")
            writer.flush()
            return reader.readLine()
                ?: throw IOException("Daemon rejected authentication or closed connection")
        }
    }

    fun fetchStatus(): DaemonStatus {
        val line = sendCommand("STATUS")
        return AdminProtocol.parseStatus(line)
            ?: throw IOException("Invalid STATUS response")
    }

    fun fetchClients(): List<PairedClient> {
        val line = sendCommand("CLIENTS")
        return AdminProtocol.parseClients(line)
            ?: throw IOException("Invalid CLIENTS response")
    }

    fun fetchAudit(limit: Int = 100): List<AuditEntry> {
        val safeLimit = limit.coerceIn(1, 200)
        val line = sendCommand("AUDIT $safeLimit")
        return AdminProtocol.parseAuditList(line)
            ?: throw IOException("Invalid AUDIT response")
    }

    fun setArmed(armed: Boolean): DaemonStatus {
        val line = sendCommand(if (armed) "SET_ARMED 1" else "SET_ARMED 0")
        return AdminProtocol.parseStatus(line)
            ?: throw IOException("Invalid SET_ARMED response")
    }

    fun killSession(): Boolean {
        val line = sendCommand("KILL_SESSION")
        return AdminProtocol.parseBooleanField(line, "killed")
            ?: throw IOException("Invalid KILL_SESSION response")
    }

    fun revokeClient(fingerprintHex: String): Boolean {
        val clean = fingerprintHex.replace(":", "").lowercase()
        val line = sendCommand("REVOKE $clean")
        return AdminProtocol.parseBooleanField(line, "removed")
            ?: throw IOException("Invalid REVOKE response")
    }

    fun authorizeClient(fingerprintHex: String, label: String = "cloud-synced-client"): Boolean {
        val clean = fingerprintHex.replace(":", "").lowercase()
        val cleanLabel = label.trim().ifEmpty { "cloud-synced-client" }
        val line = sendCommand("AUTHORIZE $clean $cleanLabel")
        return AdminProtocol.parseBooleanField(line, "authorized")
            ?: throw IOException("Invalid AUTHORIZE response")
    }

    fun shutdownDaemon(): Boolean {
        return try {
            val line = sendCommand("SHUTDOWN")
            AdminProtocol.parseBooleanField(line, "shutdown") ?: true
        } catch (_: Exception) {
            true // connection close is expected on daemon exit
        }
    }

    /**
     * Streams a file from Android to the active Mac session via the loopback AdminServer.
     */
    fun sendFile(fileName: String, totalSize: Long, input: InputStream): Boolean {
        val safeName = fileName
            .replace("/", "_")
            .replace("\\", "_")
            .replace("\r", "")
            .replace("\n", "")
            .trim()
            .ifEmpty { "shared_file" }
        openSocket(readTimeoutMs = 30_000).use { socket ->
            val out = socket.getOutputStream()
            val header = "AUTH ${config.token}\nSEND_FILE $totalSize $safeName\n"
            out.write(header.toByteArray(Charsets.UTF_8))
            val buf = ByteArray(65536)
            var remaining = totalSize
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            out.flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val line = reader.readLine()
                ?: throw IOException("Daemon closed connection during file transfer")
            return AdminProtocol.parseBooleanField(line, "sent") ?: false
        }
    }

    /**
     * Opens a persistent loopback SUBSCRIBE stream and delivers live STATE and AUDIT events
     * until the socket closes, an I/O error occurs, or [onSocketOpened] is closed externally.
     */
    fun subscribe(
        onSocketOpened: (Socket) -> Unit = {},
        onEvent: (PushEvent) -> Unit,
    ) {
        openSocket(readTimeoutMs = 0).use { socket ->
            onSocketOpened(socket)
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            writer.write("AUTH ${config.token}\nSUBSCRIBE\n")
            writer.flush()

            while (true) {
                val line = reader.readLine() ?: break
                val event = AdminProtocol.parsePushEvent(line)
                if (event != null) {
                    onEvent(event)
                }
            }
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 1500
        private const val READ_TIMEOUT_MS = 3000
    }
}
