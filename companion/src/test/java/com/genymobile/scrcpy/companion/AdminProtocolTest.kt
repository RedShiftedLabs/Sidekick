package com.genymobile.scrcpy.companion

import com.genymobile.scrcpy.companion.data.AdminProtocol
import com.genymobile.scrcpy.companion.data.PushEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdminProtocolTest {

    @Test
    fun validatesHexTokensAndFormatsFingerprints() {
        assertTrue(AdminProtocol.isValidToken("0123456789abcdef0123456789abcdef"))
        assertTrue(AdminProtocol.isValidToken("ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef0123456789"))
        assertFalse(AdminProtocol.isValidToken("short"))
        assertFalse(AdminProtocol.isValidToken("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"))
        assertFalse(AdminProtocol.isValidToken("0123456789abcdef0123456789abcde "))

        assertEquals(
            "0123:4567:89ab:cdef",
            AdminProtocol.formatShortFingerprint("0123456789abcdef9999888877776666"),
        )
    }

    @Test
    fun parsesStatusWithActiveSessionAndNullSession() {
        val activeJson = """{"ok":true,"armed":true,"tlsPort":27183,"mdnsName":"s-0123456789abcdef","pairedCount":2,"uptimeMs":9900,"activeSession":{"label":"MacBook \"Air\"","fp":"aabbccdd11223344","ip":"10.116.97.185","startedAtMs":1700000000000}}"""
        val status = AdminProtocol.parseStatus(activeJson)
        assertNotNull(status)
        assertTrue(status!!.armed)
        assertEquals(27183, status.tlsPort)
        assertEquals("s-0123456789abcdef", status.mdnsName)
        assertEquals(2, status.pairedCount)
        assertNotNull(status.activeSession)
        assertEquals("MacBook \"Air\"", status.activeSession!!.label)
        assertEquals("10.116.97.185", status.activeSession!!.remoteIp)

        val idleJson = """{"ok":true,"armed":false,"tlsPort":27183,"mdnsName":"","pairedCount":0,"uptimeMs":10,"activeSession":null}"""
        val idle = AdminProtocol.parseStatus(idleJson)
        assertNotNull(idle)
        assertFalse(idle!!.armed)
        assertNull(idle.activeSession)
    }

    @Test
    fun parsesClientsAuditAndPushEvents() {
        val clientsJson = """{"ok":true,"clients":[{"fp":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","label":"work-mac"}]}"""
        val clients = AdminProtocol.parseClients(clientsJson)
        assertNotNull(clients)
        assertEquals(1, clients!!.size)
        assertEquals("work-mac", clients[0].label)

        val auditJson = """{"ok":true,"entries":[{"id":7,"ts":1700000001000,"type":"REJECTED_UNPAIRED","ip":"10.0.0.99","label":"","fp":"deadbeef00112233","detail":"Unpaired key"}]}"""
        val entries = AdminProtocol.parseAuditList(auditJson)
        assertNotNull(entries)
        assertEquals(1, entries!!.size)
        assertTrue(entries[0].isSecurityAlert)
        assertTrue(entries[0].isBlocked)

        val pushState = AdminProtocol.parsePushEvent("""{"event":"STATE","status":{"ok":true,"armed":true,"tlsPort":27183,"mdnsName":"s-1122","pairedCount":1,"uptimeMs":50,"activeSession":null}}""")
        assertTrue(pushState is PushEvent.StateUpdate)

        val pushAudit = AdminProtocol.parsePushEvent("""{"event":"AUDIT","entry":{"id":8,"ts":1700000002000,"type":"SESSION_START","ip":"10.0.0.5","label":"mac","fp":"1122","detail":"ok"}}""")
        assertTrue(pushAudit is PushEvent.AuditUpdate)

        val adminFailAudit = AdminProtocol.parsePushEvent("""{"event":"AUDIT","entry":{"id":9,"ts":1700000003000,"type":"ADMIN_AUTH_FAILED","ip":"127.0.0.1","label":"","fp":"","detail":"Repeated invalid local admin token attempts"}}""")
        assertTrue(adminFailAudit is PushEvent.AuditUpdate)
        assertTrue((adminFailAudit as PushEvent.AuditUpdate).entry.isSecurityAlert)
        assertTrue(adminFailAudit.entry.isBlocked)
    }

    @Test
    fun rejectsMalformedJsonCleanly() {
        assertNull(AdminProtocol.parseStatus(""))
        assertNull(AdminProtocol.parseStatus("{broken"))
        assertNull(AdminProtocol.parseClients("""{"ok":false,"error":"bad"}"""))
        assertNull(AdminProtocol.parsePushEvent("""{"event":"UNKNOWN"}"""))
    }
}
