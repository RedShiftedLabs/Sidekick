package com.genymobile.scrcpy.net;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

public class AdminServerTest {

    private static final String TEST_TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String FP_ONE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String FP_TWO = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    private static final TlsGate.Log QUIET_LOG = new TlsGate.Log() {
        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
        }

        @Override
        public void error(String message, Throwable t) {
        }
    };

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final class FakeController implements AdminServer.Controller {
        private boolean armed = true;
        private AdminServer.SessionSnapshot active = new AdminServer.SessionSnapshot("mac-air", "aaaaaaaaaaaaaaaa", "10.0.0.2", 1000L);
        private final Map<String, String> clients = new LinkedHashMap<>();

        FakeController() {
            clients.put(FP_ONE, "mac-air");
        }

        @Override
        public boolean isArmed() {
            return armed;
        }

        @Override
        public void setArmed(boolean armed) {
            this.armed = armed;
            if (!armed) {
                active = null;
            }
        }

        @Override
        public int getTlsPort() {
            return 27183;
        }

        @Override
        public String getMdnsName() {
            return "s-0123456789abcdef";
        }

        @Override
        public long getStartedAtMs() {
            return 500L;
        }

        @Override
        public AdminServer.SessionSnapshot getActiveSession() {
            return active;
        }

        @Override
        public boolean killActiveSession() {
            boolean had = active != null;
            active = null;
            return had;
        }

        @Override
        public Map<String, String> listAuthorizedClients() {
            return clients;
        }

        @Override
        public boolean revokeClient(String fingerprintHex) {
            return clients.remove(fingerprintHex) != null;
        }

        @Override
        public boolean authorizeClient(String fingerprintHex, String label) {
            clients.put(fingerprintHex, label != null ? label : "paired-client");
            return true;
        }
    }

    private File writeTokenFile(String token) throws Exception {
        File f = new File(tmp.getRoot(), "companion.token");
        try (FileWriter fw = new FileWriter(f)) {
            fw.write(token + "\n");
        }
        return f;
    }

    @Test
    public void testRejectsUnauthenticatedAndBadToken() throws Exception {
        File tokenFile = writeTokenFile(TEST_TOKEN);
        AuditLog audit = new AuditLog(null);
        FakeController ctrl = new FakeController();

        try (AdminServer server = new AdminServer(0, tokenFile, ctrl, audit, QUIET_LOG)) {
            InetAddress ipv4Loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            try (Socket s = new Socket(ipv4Loopback, server.getLocalPort())) {
                s.setSoTimeout(2000);
                BufferedWriter w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                w.write("AUTH wrong-token\nSTATUS\n");
                w.flush();
                try {
                    Assert.assertNull("Wrong token must close socket immediately", r.readLine());
                } catch (java.io.IOException expectedReset) {
                    // Server closed socket immediately on bad token (TCP RST or EOF)
                }
            }
            // Also reject command without AUTH
            try (Socket s = new Socket(ipv4Loopback, server.getLocalPort())) {
                s.setSoTimeout(2000);
                BufferedWriter w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                w.write("STATUS\n");
                w.flush();
                try {
                    Assert.assertNull("Missing AUTH must close socket immediately", r.readLine());
                } catch (java.io.IOException expectedReset) {
                    // Server closed socket immediately on missing AUTH
                }
            }
        }
    }

    @Test
    public void testAuthenticatedCommandsAndLiveSubscribe() throws Exception {
        File tokenFile = writeTokenFile(TEST_TOKEN);
        AuditLog audit = new AuditLog(null);
        FakeController ctrl = new FakeController();

        try (AdminServer server = new AdminServer(0, tokenFile, ctrl, audit, QUIET_LOG)) {
            InetAddress ipv4Loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            // Open a SUBSCRIBE listener first
            try (Socket subSock = new Socket(ipv4Loopback, server.getLocalPort());
                 Socket cmdSock = new Socket(ipv4Loopback, server.getLocalPort())) {
                subSock.setSoTimeout(3000);
                cmdSock.setSoTimeout(3000);

                BufferedWriter subW = new BufferedWriter(new OutputStreamWriter(subSock.getOutputStream(), StandardCharsets.UTF_8));
                BufferedReader subR = new BufferedReader(new InputStreamReader(subSock.getInputStream(), StandardCharsets.UTF_8));
                subW.write("AUTH " + TEST_TOKEN + "\nSUBSCRIBE\n");
                subW.flush();

                String initialState = subR.readLine();
                Assert.assertNotNull(initialState);
                Assert.assertTrue(initialState.contains("\"event\":\"STATE\""));
                Assert.assertTrue(initialState.contains("\"armed\":true"));
                Assert.assertTrue(initialState.contains("\"mac-air\""));

                BufferedWriter cmdW = new BufferedWriter(new OutputStreamWriter(cmdSock.getOutputStream(), StandardCharsets.UTF_8));
                BufferedReader cmdR = new BufferedReader(new InputStreamReader(cmdSock.getInputStream(), StandardCharsets.UTF_8));
                cmdW.write("AUTH " + TEST_TOKEN + "\n");

                cmdW.write("CLIENTS\n");
                cmdW.flush();
                String clientsResp = cmdR.readLine();
                Assert.assertTrue(clientsResp.contains(FP_ONE));

                // Disarm kills active session and broadcasts STATE event
                cmdW.write("SET_ARMED 0\n");
                cmdW.flush();
                String disarmResp = cmdR.readLine();
                Assert.assertTrue(disarmResp.contains("\"armed\":false"));
                Assert.assertTrue(disarmResp.contains("\"activeSession\":null"));

                String pushedState = subR.readLine();
                Assert.assertNotNull(pushedState);
                Assert.assertTrue(pushedState.contains("\"armed\":false"));

                // Record audit event and verify subscriber receives live push
                audit.record(AuditLog.TYPE_REJECTED_UNPAIRED, "10.0.0.88", "", "deadbeef00001111", "Rogue peer");
                String pushedAudit = subR.readLine();
                Assert.assertNotNull(pushedAudit);
                Assert.assertTrue(pushedAudit.contains("\"event\":\"AUDIT\""));
                Assert.assertTrue(pushedAudit.contains("REJECTED_UNPAIRED"));

                // Unknown / privileged command is rejected
                cmdW.write("EXEC sh\n");
                cmdW.flush();
                String badCmd = cmdR.readLine();
                Assert.assertTrue(badCmd.contains("unknown_command"));

                // Revoke client works and rejects invalid fingerprint
                cmdW.write("REVOKE not-hex\n");
                cmdW.flush();
                Assert.assertTrue(cmdR.readLine().contains("invalid_fingerprint"));

                cmdW.write("REVOKE " + FP_ONE + "\n");
                cmdW.flush();
                Assert.assertTrue(cmdR.readLine().contains("\"removed\":true"));

                // Authorize client works
                cmdW.write("AUTHORIZE " + FP_TWO + " cloud-mac\n");
                cmdW.flush();
                Assert.assertTrue(cmdR.readLine().contains("\"authorized\":true"));
            }
        }
    }

    @Test
    public void testBadAuthFloodDoesNotLockOutValidKillSwitch() throws Exception {
        File tokenFile = writeTokenFile(TEST_TOKEN);
        AuditLog audit = new AuditLog(null);
        FakeController ctrl = new FakeController();

        try (AdminServer server = new AdminServer(0, tokenFile, ctrl, audit, QUIET_LOG)) {
            InetAddress ipv4Loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            // Simulate untrusted local app flooding invalid tokens
            for (int i = 0; i < 12; ++i) {
                try (Socket s = new Socket(ipv4Loopback, server.getLocalPort())) {
                    s.setSoTimeout(1000);
                    BufferedWriter w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
                    w.write("AUTH wrong-token-" + i + "\nSTATUS\n");
                    w.flush();
                    try {
                        s.getInputStream().read();
                    } catch (java.io.IOException ignored) {
                        // expected close/reset
                    }
                }
            }

            // Legitimate companion app with valid 256-bit token MUST NOT be locked out
            try (Socket s = new Socket(ipv4Loopback, server.getLocalPort())) {
                s.setSoTimeout(2000);
                BufferedWriter w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                w.write("AUTH " + TEST_TOKEN + "\nSET_ARMED 0\n");
                w.flush();
                String resp = r.readLine();
                Assert.assertNotNull("Valid kill switch must never be locked out by bad auth flood", resp);
                Assert.assertTrue(resp.contains("\"armed\":false"));
            }

            // Verify the flood was audited
            boolean foundAuthAudit = false;
            for (AuditLog.Entry e : audit.getRecent(10)) {
                if (AuditLog.TYPE_ADMIN_AUTH_FAILED.equals(e.getType())) {
                    foundAuthAudit = true;
                    break;
                }
            }
            Assert.assertTrue("Expected ADMIN_AUTH_FAILED audit entry", foundAuthAudit);
        }
    }

    @Test
    public void testSubscribersDoNotStarveCommandPoolOrBlockBroadcast() throws Exception {
        File tokenFile = writeTokenFile(TEST_TOKEN);
        AuditLog audit = new AuditLog(null);
        FakeController ctrl = new FakeController();

        try (AdminServer server = new AdminServer(0, tokenFile, ctrl, audit, QUIET_LOG)) {
            InetAddress ipv4Loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            // Open 6 subscribers (exceeding MAX_SUBSCRIBERS=4) and never drain them
            Socket[] subs = new Socket[6];
            try {
                for (int i = 0; i < subs.length; ++i) {
                    subs[i] = new Socket(ipv4Loopback, server.getLocalPort());
                    BufferedWriter w = new BufferedWriter(new OutputStreamWriter(subs[i].getOutputStream(), StandardCharsets.UTF_8));
                    w.write("AUTH " + TEST_TOKEN + "\nSUBSCRIBE\n");
                    w.flush();
                }

                // Rapidly emit 100 audit events — must not block caller thread
                long startNs = System.nanoTime();
                for (int i = 0; i < 100; ++i) {
                    audit.record(AuditLog.TYPE_REJECTED_UNPAIRED, "10.0.0.1", "", "deadbeef", "flood " + i);
                }
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                Assert.assertTrue("Non-blocking broadcast took too long: " + elapsedMs + " ms", elapsedMs < 2000);

                // Command requests still succeed promptly
                try (Socket cmd = new Socket(ipv4Loopback, server.getLocalPort())) {
                    cmd.setSoTimeout(2000);
                    BufferedWriter w = new BufferedWriter(new OutputStreamWriter(cmd.getOutputStream(), StandardCharsets.UTF_8));
                    BufferedReader r = new BufferedReader(new InputStreamReader(cmd.getInputStream(), StandardCharsets.UTF_8));
                    w.write("AUTH " + TEST_TOKEN + "\nPING\n");
                    w.flush();
                    String resp = r.readLine();
                    Assert.assertNotNull(resp);
                    Assert.assertTrue(resp.contains("\"pong\":true"));
                }
            } finally {
                for (Socket s : subs) {
                    if (s != null) {
                        s.close();
                    }
                }
            }
        }
    }
}
