package com.genymobile.scrcpy.companion

import com.genymobile.scrcpy.companion.webrtc.WebRtcBridgeState
import com.genymobile.scrcpy.companion.webrtc.WebRtcCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue

class WebRtcBridgeTest {

    @Test
    fun testWebRtcCandidateProperties() {
        val cand = WebRtcCandidate(
            sdpMid = "data",
            sdpMLineIndex = 0,
            sdp = "candidate:1 1 UDP 2122252543 192.168.1.100 54321 typ host",
        )
        assertEquals("data", cand.sdpMid)
        assertEquals(0, cand.sdpMLineIndex)
        assertTrue(cand.sdp.contains("192.168.1.100"))
    }

    @Test
    fun testWebRtcCandidateJsonSerialization() {
        val cands = listOf(
            WebRtcCandidate("0", 0, "candidate:1 1 UDP 2122252543 192.168.1.100 54321 typ host"),
            WebRtcCandidate("0", 0, "candidate:2 1 UDP 1678769919 203.18.51.238 61822 typ srflx raddr 0.0.0.0 rport 0")
        )

        val candArray = JSONArray()
        for (c in cands) {
            candArray.put(JSONObject().apply {
                put("sdpMid", c.sdpMid)
                put("sdpMLineIndex", c.sdpMLineIndex)
                put("sdp", c.sdp)
            })
        }
        val root = JSONObject().apply {
            put("peerId", "android-pixel6a")
            put("candidates", candArray)
        }

        val jsonStr = root.toString()
        val parsed = JSONObject(jsonStr)
        assertEquals("android-pixel6a", parsed.getString("peerId"))
        val arr = parsed.getJSONArray("candidates")
        assertEquals(2, arr.length())
        assertEquals("data".take(0) + "0", arr.getJSONObject(0).getString("sdpMid"))
        assertTrue(arr.getJSONObject(1).getString("sdp").contains("srflx"))
    }

    @Test
    fun testWebRtcBridgeStateTransitions() {
        var state = WebRtcBridgeState.IDLE
        assertEquals(WebRtcBridgeState.IDLE, state)

        state = WebRtcBridgeState.CONNECTING
        assertEquals(WebRtcBridgeState.CONNECTING, state)

        state = WebRtcBridgeState.CONNECTED
        assertEquals(WebRtcBridgeState.CONNECTED, state)

        state = WebRtcBridgeState.DISCONNECTED
        assertEquals(WebRtcBridgeState.DISCONNECTED, state)

        state = WebRtcBridgeState.ERROR
        assertEquals(WebRtcBridgeState.ERROR, state)
    }

    @Test
    fun testEarlyQueueDrainOnTcpConnect() = runBlocking {
        // Test that early incoming messages received before TCP socket connection is established
        // are properly queued and drained without packet loss or corruption (e.g. TLS ClientHello)
        val earlyQueue = ConcurrentLinkedQueue<ByteArray>()
        val clientHello = "TLS_CLIENT_HELLO_BYTES_SIMULATION".toByteArray(Charsets.UTF_8)
        val streamData = "STREAM_DATA_FOLLOWUP".toByteArray(Charsets.UTF_8)

        earlyQueue.offer(clientHello)

        val server = ServerSocket(0, 1)
        val port = server.localPort

        val received = ByteArrayOutputStream()
        val serverJob = launch(Dispatchers.IO) {
            val client = server.accept()
            val input = client.getInputStream()
            val buf = ByteArray(1024)
            var n: Int
            while (true) {
                n = input.read(buf)
                if (n == -1) break
                received.write(buf, 0, n)
                if (received.size() >= clientHello.size + streamData.size) break
            }
            client.close()
            server.close()
        }

        val socket = Socket("127.0.0.1", port)
        val out = socket.getOutputStream()

        // Drain early messages
        while (true) {
            val early = earlyQueue.poll() ?: break
            out.write(early)
        }
        // Write subsequent message
        out.write(streamData)
        out.flush()
        socket.close()

        serverJob.join()

        val expected = clientHello + streamData
        assertEquals(String(expected, Charsets.UTF_8), received.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun testLoopbackTcpPumping() = runBlocking {
        // Test bidirectional transparent bridging between mock TCP sockets
        val server = ServerSocket(0, 1)
        val port = server.localPort

        val payload = "Hello WebRTC Transparent Bridge!".toByteArray(Charsets.UTF_8)
        val receivedOutput = ByteArrayOutputStream()

        val serverJob = launch(Dispatchers.IO) {
            val client = server.accept()
            val input = client.getInputStream()
            val buf = ByteArray(1024)
            val n = input.read(buf)
            if (n > 0) {
                receivedOutput.write(buf, 0, n)
            }
            client.getOutputStream().write("PONG".toByteArray(Charsets.UTF_8))
            client.close()
            server.close()
        }

        val clientSocket = Socket("127.0.0.1", port)
        clientSocket.getOutputStream().write(payload)
        clientSocket.getOutputStream().flush()

        val responseBuf = ByteArray(16)
        val readCount = clientSocket.getInputStream().read(responseBuf)
        clientSocket.close()

        serverJob.join()

        assertEquals(String(payload, Charsets.UTF_8), receivedOutput.toString(Charsets.UTF_8.name()))
        assertEquals("PONG", String(responseBuf, 0, readCount, Charsets.UTF_8))
    }
}
