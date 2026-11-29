package com.genymobile.scrcpy.net;

import com.genymobile.scrcpy.control.ControlPolicy;
import com.genymobile.scrcpy.device.DesktopConnection;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public class TlsGateTest {

  private static final char[] PASS = "testpass".toCharArray();

  private static final TlsGate.Log NOOP_LOG = new TlsGate.Log() {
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

  private File generatePkcs12(String name) throws Exception {
    File p12 = new File(tmp.getRoot(), name + ".p12");
    String keytool = System.getProperty("java.home") + File.separator + "bin" + File.separator + "keytool";
    ProcessBuilder pb = new ProcessBuilder(
      keytool, "-genkeypair",
      "-alias", name,
      "-keyalg", "EC",
      "-groupname", "secp256r1",
      "-dname", "CN=" + name,
      "-validity", "1",
      "-storetype", "PKCS12",
      "-keystore", p12.getAbsolutePath(),
      "-storepass", new String(PASS),
      "-keypass", new String(PASS)
    );
    pb.redirectErrorStream(true);
    Process proc = pb.start();
    try (InputStream in = proc.getInputStream()) {
      byte[] buf = new byte[1024];
      while (in.read(buf) != -1) {
        // drain
      }
    }
    int exit = proc.waitFor();
    Assert.assertEquals("keytool failed", 0, exit);
    return p12;
  }

  private String getSpkiHex(File p12, String alias) throws Exception {
    KeyStore ks = KeyStore.getInstance("PKCS12");
    try (InputStream in = new FileInputStream(p12)) {
      ks.load(in, PASS);
    }
    X509Certificate cert = (X509Certificate) ks.getCertificate(alias);
    return TlsGate.toHex(TlsGate.spkiSha256(cert));
  }

  private SSLSocket connectClient(int port, File clientP12) throws Exception {
    KeyStore ks = KeyStore.getInstance("PKCS12");
    try (InputStream in = new FileInputStream(clientP12)) {
      ks.load(in, PASS);
    }
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(ks, PASS);

    TrustManager[] trustAll = new TrustManager[] {
      new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
          return new X509Certificate[0];
        }
      }
    };

    SSLContext ctx = SSLContext.getInstance("TLSv1.3");
    ctx.init(kmf.getKeyManagers(), trustAll, null);
    SSLSocket sock = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port);
    sock.setEnabledProtocols(new String[] {"TLSv1.3"});
    sock.setSoTimeout(3000);
    return sock;
  }

  private void writeFile(File f, String content) throws IOException {
    try (OutputStream out = new FileOutputStream(f)) {
      out.write(content.getBytes(StandardCharsets.UTF_8));
    }
  }

  @Test
  public void testPinnedClientAcceptedAndUnpairedAndPlaintextRejected() throws Exception {
    File serverP12 = generatePkcs12("server");
    File goodClientP12 = generatePkcs12("good");
    File badClientP12 = generatePkcs12("bad");

    String goodFp = getSpkiHex(goodClientP12, "good");
    File clientsFile = new File(tmp.getRoot(), "clients.txt");
    writeFile(clientsFile, goodFp + " my-mac\n");

    File armedFile = new File(tmp.getRoot(), "armed");
    writeFile(armedFile, "1\n");

    try (TlsGate gate = new TlsGate("127.0.0.1", 0, serverP12, PASS, clientsFile, armedFile, NOOP_LOG)) {
      gate.rateLimitLoopback = true;
      int port = gate.getLocalPort();

      // 1. Plaintext TCP client must be rejected quickly and never reach readyQueue
      try (Socket plain = new Socket("127.0.0.1", port)) {
        plain.setSoTimeout(3000);
        plain.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        plain.getOutputStream().flush();
        try {
          int b = plain.getInputStream().read();
          // Server either closes immediately (-1) or sends a TLS alert then closes
          if (b != -1) {
            byte[] drain = new byte[64];
            plain.getInputStream().read(drain);
          }
        } catch (IOException expected) {
          // Connection reset is also expected
        }
      }
      Assert.assertNull(gate.poll(200));

      // 2. Unpaired TLS client cert must be rejected
      try (SSLSocket bad = connectClient(port, badClientP12)) {
        try {
          bad.startHandshake();
          bad.getOutputStream().write(TlsGate.ROLE_VIDEO);
          bad.getOutputStream().flush();
          int r = bad.getInputStream().read();
          Assert.assertEquals(-1, r);
        } catch (IOException expected) {
          // Handshake alert expected
        }
      }
      Assert.assertNull(gate.poll(200));

      // 3. Pinned client cert must be accepted and deliver role
      try (SSLSocket good = connectClient(port, goodClientP12)) {
        good.startHandshake();
        good.getOutputStream().write(TlsGate.ROLE_CONTROL);
        good.getOutputStream().flush();

        TlsGate.Peer peer = gate.poll(3000);
        Assert.assertNotNull("Expected paired peer to be accepted", peer);
        Assert.assertEquals(TlsGate.ROLE_CONTROL, peer.role);
        Assert.assertEquals(goodFp, peer.fingerprint);
        Assert.assertEquals("my-mac", peer.label);
        peer.socket.close();
      }

      // 4. Disarming kill-switch file must reject even pinned client
      writeFile(armedFile, "0\n");
      try (SSLSocket disarmed = connectClient(port, goodClientP12)) {
        try {
          disarmed.startHandshake();
          Assert.fail("Expected connection to fail when disarmed");
        } catch (IOException expected) {
          // expected
        }
      }
      Assert.assertNull(gate.poll(200));

      // 5. Re-arm, then same-second equal-length replacement in clientsFile (revoking good, pairing bad)
      writeFile(armedFile, "1\n");
      String badFp = getSpkiHex(badClientP12, "bad");
      long prevMtime = clientsFile.lastModified();
      writeFile(clientsFile, badFp + " my-mac\n");
      // Explicitly force identical mtime to simulate 1-second filesystem granularity
      clientsFile.setLastModified(prevMtime);

      // Previously paired client ("good") must be rejected immediately even with identical mtime & length
      try (SSLSocket revoked = connectClient(port, goodClientP12)) {
        try {
          revoked.startHandshake();
          revoked.getOutputStream().write(TlsGate.ROLE_VIDEO);
          revoked.getOutputStream().flush();
          int r = revoked.getInputStream().read();
          Assert.assertEquals(-1, r);
        } catch (IOException expected) {
          // expected
        }
      }
      Assert.assertNull(gate.poll(200));

      // Newly paired client ("bad") must be accepted immediately
      try (SSLSocket swapped = connectClient(port, badClientP12)) {
        swapped.startHandshake();
        swapped.getOutputStream().write(TlsGate.ROLE_VIDEO);
        swapped.getOutputStream().flush();
        TlsGate.Peer peer = gate.poll(3000);
        Assert.assertNotNull("Expected replacement client to be accepted", peer);
        Assert.assertEquals(badFp, peer.fingerprint);
        peer.socket.close();
      }

      // 6. TLS 1.2 downgrade attempt must be rejected
      try (SSLSocket tls12 = connectClient(port, badClientP12)) {
        tls12.setEnabledProtocols(new String[] {"TLSv1.2"});
        try {
          tls12.startHandshake();
          Assert.fail("Expected TLS 1.2 client to be rejected");
        } catch (IOException expected) {
          // expected
        }
      }
      Assert.assertNull(gate.poll(200));

      // 7. resetAssembly() must drain any stale queued sockets and re-enable accepting
      try (SSLSocket stale = connectClient(port, badClientP12)) {
        stale.startHandshake();
        stale.getOutputStream().write(TlsGate.ROLE_AUDIO);
        stale.getOutputStream().flush();
        // Wait briefly for socket to enter readyQueue
        Thread.sleep(150);
        gate.resetAssembly();
        Assert.assertNull("Expected resetAssembly() to drain stale queued sockets", gate.poll(100));
      }

      // 8. Re-arm, then revoke all clients -> must reject immediately
      writeFile(armedFile, "1\n");
      writeFile(clientsFile, "# revoked\n");
      try (SSLSocket revoked = connectClient(port, badClientP12)) {
        try {
          revoked.startHandshake();
          revoked.getOutputStream().write(TlsGate.ROLE_VIDEO);
          revoked.getOutputStream().flush();
          int r = revoked.getInputStream().read();
          Assert.assertEquals(-1, r);
        } catch (IOException expected) {
          // expected
        }
      }
      Assert.assertNull(gate.poll(200));
    }
  }

  @Test
  public void testRateLimitingAfterRepeatedFailures() throws Exception {
    File serverP12 = generatePkcs12("server-rl");
    File goodClientP12 = generatePkcs12("good-rl");
    String goodFp = getSpkiHex(goodClientP12, "good-rl");

    File clientsFile = new File(tmp.getRoot(), "clients-rl.txt");
    writeFile(clientsFile, goodFp + " mac\n");
    File armedFile = new File(tmp.getRoot(), "armed-rl");
    writeFile(armedFile, "1\n");

    try (TlsGate gate = new TlsGate("127.0.0.1", 0, serverP12, PASS, clientsFile, armedFile, NOOP_LOG)) {
      gate.rateLimitLoopback = true;
      int port = gate.getLocalPort();

      // Trigger 5 consecutive plaintext failures from 127.0.0.1
      for (int i = 0; i < 5; ++i) {
        try (Socket plain = new Socket("127.0.0.1", port)) {
          plain.setSoTimeout(2000);
          plain.getOutputStream().write("BAD\r\n".getBytes(StandardCharsets.US_ASCII));
          plain.getOutputStream().flush();
          try {
            while (plain.getInputStream().read() != -1) {
              // drain until server closes
            }
          } catch (IOException ignored) {
            // expected
          }
        }
      }

      // Immediately after 5th failure, even a valid client from the same IP must be throttled
      long start = System.currentTimeMillis();
      boolean rejected = false;
      try (SSLSocket throttled = connectClient(port, goodClientP12)) {
        try {
          throttled.startHandshake();
          throttled.getOutputStream().write(TlsGate.ROLE_VIDEO);
          throttled.getOutputStream().flush();
          int r = throttled.getInputStream().read();
          rejected = (r == -1);
        } catch (IOException expected) {
          rejected = true;
        }
      }
      long elapsed = System.currentTimeMillis() - start;
      Assert.assertTrue("Expected IP to be rate-limited immediately after 5 failures", rejected);
      Assert.assertTrue("Expected fast drop when rate-limited (took " + elapsed + "ms)", elapsed < 1000);
      Assert.assertNull(gate.poll(100));
    }
  }

  private SSLSocket[] openClientTriplet(int port, File clientP12) throws Exception {
    SSLSocket v = connectClient(port, clientP12);
    v.startHandshake();
    v.getOutputStream().write(TlsGate.ROLE_VIDEO);
    v.getOutputStream().flush();

    SSLSocket a = connectClient(port, clientP12);
    a.startHandshake();
    a.getOutputStream().write(TlsGate.ROLE_AUDIO);
    a.getOutputStream().flush();

    SSLSocket c = connectClient(port, clientP12);
    c.startHandshake();
    c.getOutputStream().write(TlsGate.ROLE_CONTROL);
    c.getOutputStream().flush();

    return new SSLSocket[] {v, a, c};
  }

  private void closeSockets(SSLSocket[] sockets) {
    if (sockets == null) {
      return;
    }
    for (SSLSocket s : sockets) {
      try {
        s.close();
      } catch (IOException ignored) {
      }
    }
  }

  @Test
  public void testActiveSessionFingerprintAllowsSameClientHandoverAndRejectsOthers() throws Exception {
    File serverP12 = generatePkcs12("server-ho");
    File clientAP12 = generatePkcs12("client-a");
    File clientBP12 = generatePkcs12("client-b");

    String fpA = getSpkiHex(clientAP12, "client-a");
    String fpB = getSpkiHex(clientBP12, "client-b");
    File clientsFile = new File(tmp.getRoot(), "clients-ho.txt");
    writeFile(clientsFile, fpA + " mac-a\n" + fpB + " mac-b\n");
    File armedFile = new File(tmp.getRoot(), "armed-ho");
    writeFile(armedFile, "1\n");

    try (TlsGate gate = new TlsGate("127.0.0.1", 0, serverP12, PASS, clientsFile, armedFile, NOOP_LOG)) {
      int port = gate.getLocalPort();
      ControlPolicy policy = ControlPolicy.allowAll(false);

      // 1. Assemble initial session for Client A
      SSLSocket[] initialSockets = openClientTriplet(port, clientAP12);
      try (DesktopConnection initialConn = DesktopConnection.openTls(gate, true, true, true, true, policy, NOOP_LOG)) {
        Assert.assertNotNull(initialConn);
        Assert.assertEquals(fpA, initialConn.getPeerFingerprint());
        Assert.assertEquals(0, initialSockets[0].getInputStream().read());

        // 2. Enable handover for Client A only (mirrors Server.runTlsDaemonLoop)
        gate.setActiveSessionFingerprint(fpA);
        gate.setAccepting(true);

        // 3. Another paired client (Client B) must be rejected while Client A's session is active
        try (SSLSocket other = connectClient(port, clientBP12)) {
          try {
            other.startHandshake();
            other.getOutputStream().write(TlsGate.ROLE_VIDEO);
            other.getOutputStream().flush();
            Assert.assertEquals(-1, other.getInputStream().read());
          } catch (IOException expected) {
            // rejected by activeSessionFingerprint
          }
        }
        Assert.assertNull(gate.poll(150));

        // 4. Client A must be able to assemble a handover replacement connection
        SSLSocket[] handoverSockets = openClientTriplet(port, clientAP12);
        try (DesktopConnection handoverConn = DesktopConnection.openTls(
                gate, true, true, true, true, policy, NOOP_LOG, fpA)) {
          Assert.assertNotNull(handoverConn);
          Assert.assertEquals(fpA, handoverConn.getPeerFingerprint());
          Assert.assertEquals(0, handoverSockets[0].getInputStream().read());
        } finally {
          closeSockets(handoverSockets);
        }

        // 5. Disarming must still reject Client A even with activeSessionFingerprint set
        gate.setActiveSessionFingerprint(fpA);
        gate.setAccepting(true);
        writeFile(armedFile, "0\n");
        try (SSLSocket disarmed = connectClient(port, clientAP12)) {
          try {
            disarmed.startHandshake();
            Assert.fail("Expected disarmed daemon to reject handover");
          } catch (IOException expected) {
            // expected
          }
        }
      } finally {
        closeSockets(initialSockets);
      }
    }
  }

  @Test
  public void testBeginEndSessionDrainsStaleSocketsAndPreservesPausedStateOnInterrupt() throws Exception {
    File serverP12 = generatePkcs12("server-ho2");
    File clientAP12 = generatePkcs12("client-a2");
    File clientBP12 = generatePkcs12("client-b2");

    String fpA = getSpkiHex(clientAP12, "client-a2");
    String fpB = getSpkiHex(clientBP12, "client-b2");
    File clientsFile = new File(tmp.getRoot(), "clients-ho2.txt");
    writeFile(clientsFile, fpA + " mac-a\n" + fpB + " mac-b\n");
    File armedFile = new File(tmp.getRoot(), "armed-ho2");
    writeFile(armedFile, "1\n");

    try (TlsGate gate = new TlsGate("127.0.0.1", 0, serverP12, PASS, clientsFile, armedFile, NOOP_LOG)) {
      int port = gate.getLocalPort();
      ControlPolicy policy = ControlPolicy.allowAll(false);

      // 1. Extra stale socket queued right before beginSession(fpA) must be drained
      try (SSLSocket stale = connectClient(port, clientAP12);
           SSLSocket other = connectClient(port, clientBP12)) {
        stale.startHandshake();
        stale.getOutputStream().write(TlsGate.ROLE_VIDEO);
        stale.getOutputStream().flush();
        other.startHandshake();
        other.getOutputStream().write(TlsGate.ROLE_AUDIO);
        other.getOutputStream().flush();
        Thread.sleep(100);

        gate.beginSession(fpA);
        Assert.assertNull("beginSession() must drain stale queued sockets", gate.poll(100));
        Assert.assertTrue(gate.isAccepting());
      }

      // 2. Partial handover socket followed by interrupted openTls() must NOT re-enable accepting!
      try (SSLSocket partial = connectClient(port, clientAP12)) {
        partial.startHandshake();
        partial.getOutputStream().write(TlsGate.ROLE_VIDEO);
        partial.getOutputStream().flush();

        final Throwable[] threadErr = new Throwable[1];
        Thread listener = new Thread(() -> {
          try {
            DesktopConnection.openTls(gate, true, true, true, true, policy, NOOP_LOG, fpA);
          } catch (InterruptedException expected) {
            Thread.currentThread().interrupt();
          } catch (Throwable t) {
            threadErr[0] = t;
          }
        });
        listener.start();
        Thread.sleep(150);

        gate.setAccepting(false);
        listener.interrupt();
        listener.join(3000);
        Assert.assertFalse(listener.isAlive());
        Assert.assertNull(threadErr[0]);
        Assert.assertFalse("Interrupted openTls() must keep gate paused via clearAssembly()", gate.isAccepting());
      }

      // 3. endSession(true) re-arms gate for any authorized client (Client B)
      gate.endSession(true);
      Assert.assertTrue(gate.isAccepting());
      SSLSocket[] socketsB = openClientTriplet(port, clientBP12);
      try (DesktopConnection connB = DesktopConnection.openTls(gate, true, true, true, true, policy, NOOP_LOG)) {
        Assert.assertNotNull(connB);
        Assert.assertEquals(fpB, connB.getPeerFingerprint());
        Assert.assertEquals(0, socketsB[0].getInputStream().read());
      } finally {
        closeSockets(socketsB);
      }
    }
  }
}
