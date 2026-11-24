package com.genymobile.scrcpy.companion

import com.genymobile.scrcpy.companion.data.AdminClient
import com.genymobile.scrcpy.companion.data.AdminConfig
import com.genymobile.scrcpy.companion.data.AdminConfigStore
import com.genymobile.scrcpy.companion.data.PushEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AdminClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val validToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun configStoreRoundTripsAndRejectsWeakToken() {
        val store = AdminConfigStore(tmp.root)
        assertFalse(store.load().isConfigured)

        store.save(AdminConfig(port = 27184, token = validToken))
        val loaded = store.load()
        assertTrue(loaded.isConfigured)
        assertEquals(27184, loaded.port)
        assertEquals(validToken, loaded.token)

        try {
            store.save(AdminConfig(port = 27184, token = "too-short"))
            fail("Expected IllegalArgumentException for weak token")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun loopbackClientRoundTripsCommandsAndSubscribe() {
        val server = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val port = server.localPort
        val armed = AtomicBoolean(true)
        val fp = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        val serverThread = Thread {
            while (!server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                Thread {
                    sock.use { s ->
                        val r = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val w = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                        val auth = r.readLine()
                        if (auth != "AUTH $validToken") {
                            return@use
                        }
                        val cmd = r.readLine() ?: return@use
                        when {
                            cmd == "STATUS" -> {
                                w.write("""{"ok":true,"armed":${armed.get()},"tlsPort":27183,"mdnsName":"s-1122334455667788","pairedCount":1,"uptimeMs":42,"activeSession":null}""" + "\n")
                                w.flush()
                            }
                            cmd == "SET_ARMED 0" -> {
                                armed.set(false)
                                w.write("""{"ok":true,"armed":false,"tlsPort":27183,"mdnsName":"s-1122334455667788","pairedCount":1,"uptimeMs":43,"activeSession":null}""" + "\n")
                                w.flush()
                            }
                            cmd == "CLIENTS" -> {
                                w.write("""{"ok":true,"clients":[{"fp":"$fp","label":"my-mac"}]}""" + "\n")
                                w.flush()
                            }
                            cmd == "REVOKE $fp" -> {
                                w.write("""{"ok":true,"removed":true}""" + "\n")
                                w.flush()
                            }
                            cmd.startsWith("AUTHORIZE ") -> {
                                w.write("""{"ok":true,"authorized":true}""" + "\n")
                                w.flush()
                            }
                            cmd == "SUBSCRIBE" -> {
                                w.write("""{"event":"STATE","status":{"ok":true,"armed":${armed.get()},"tlsPort":27183,"mdnsName":"s-1122334455667788","pairedCount":1,"uptimeMs":44,"activeSession":null}}""" + "\n")
                                w.write("""{"event":"AUDIT","entry":{"id":1,"ts":1700000000000,"type":"REJECTED_UNPAIRED","ip":"10.0.0.7","label":"","fp":"deadbeef","detail":"blocked"}}""" + "\n")
                                w.flush()
                            }
                        }
                    }
                }.start()
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = AdminClient(AdminConfig(port = port, token = validToken))
            val status = client.fetchStatus()
            assertTrue(status.armed)
            assertEquals("s-1122334455667788", status.mdnsName)

            val clients = client.fetchClients()
            assertEquals(1, clients.size)
            assertEquals("my-mac", clients[0].label)

            val disarmed = client.setArmed(false)
            assertFalse(disarmed.armed)

            assertTrue(client.revokeClient(fp))
            assertTrue(client.authorizeClient("2222222222222222222222222222222222222222222222222222222222222222", "cloud-mac"))

            val events = CopyOnWriteArrayList<PushEvent>()
            val latch = CountDownLatch(2)
            client.subscribe(onEvent = {
                events.add(it)
                latch.countDown()
            })
            assertTrue(latch.await(2, TimeUnit.SECONDS))
            assertEquals(2, events.size)
            assertTrue(events[0] is PushEvent.StateUpdate)
            assertTrue(events[1] is PushEvent.AuditUpdate)

            // Wrong token must throw IOException
            val badClient = AdminClient(AdminConfig(port = port, token = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"))
            try {
                badClient.fetchStatus()
                fail("Expected IOException when token is rejected")
            } catch (_: IOException) {
                // expected
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun sendFileStreamsPayloadAndThrowsOnPrematureEof() {
        val server = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val port = server.localPort
        val receivedHeader = StringBuilder()
        val receivedBody = java.io.ByteArrayOutputStream()

        val serverThread = Thread {
            while (!server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                Thread {
                    sock.use { s ->
                        val ins = s.getInputStream()
                        val headerLines = ArrayList<String>()
                        val lineBuf = java.io.ByteArrayOutputStream()
                        while (headerLines.size < 2) {
                            val b = ins.read()
                            if (b == -1) return@use
                            if (b == '\n'.code) {
                                headerLines.add(lineBuf.toString(Charsets.UTF_8.name()))
                                lineBuf.reset()
                            } else {
                                lineBuf.write(b)
                            }
                        }
                        if (headerLines[0] != "AUTH $validToken") return@use
                        receivedHeader.append(headerLines[1])
                        val parts = headerLines[1].split(" ", limit = 3)
                        val expectedLen = parts[1].toInt()
                        val buf = ByteArray(expectedLen)
                        var off = 0
                        while (off < expectedLen) {
                            val n = ins.read(buf, off, expectedLen - off)
                            if (n <= 0) break
                            off += n
                        }
                        receivedBody.write(buf, 0, off)
                        val w = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                        w.write("""{"ok":true,"sent":true}""" + "\n")
                        w.flush()
                    }
                }.start()
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = AdminClient(AdminConfig(port = port, token = validToken))
            val longUnicodeName = "é".repeat(200) + ".txt"
            val payload = "hello-sidekick".toByteArray(Charsets.UTF_8)
            val ok = client.sendFile(longUnicodeName, payload.size.toLong(), java.io.ByteArrayInputStream(payload))
            assertTrue(ok)
            assertEquals("hello-sidekick", receivedBody.toString(Charsets.UTF_8.name()))
            val sentName = receivedHeader.toString().split(" ", limit = 3)[2]
            assertTrue(sentName.toByteArray(Charsets.UTF_8).size <= 255)

            try {
                client.sendFile("short.bin", 100L, java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3)))
                fail("Expected IOException on premature EOF")
            } catch (_: IOException) {
                // expected
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun sendFileReturnsFalseOnEarlyNoActiveSessionWithLargePayload() {
        val server = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val port = server.localPort

        val serverThread = Thread {
            while (!server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                Thread {
                    sock.use { s ->
                        val ins = s.getInputStream()
                        var newlineCount = 0
                        while (newlineCount < 2) {
                            val b = ins.read()
                            if (b == -1) return@use
                            if (b == '\n'.code) newlineCount++
                        }
                        val w = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                        w.write("""{"ok":false,"error":"no_active_session"}""" + "\n")
                        w.flush()
                    }
                }.start()
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = AdminClient(AdminConfig(port = port, token = validToken))
            val bigPayload = ByteArray(512 * 1024) { 0x5A }
            val sent = client.sendFile("large_test.bin", bigPayload.size.toLong(), java.io.ByteArrayInputStream(bigPayload))
            assertFalse(sent)
        } finally {
            server.close()
        }
    }
}
