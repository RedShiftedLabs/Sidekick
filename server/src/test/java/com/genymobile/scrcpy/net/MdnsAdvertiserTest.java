package com.genymobile.scrcpy.net;

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class MdnsAdvertiserTest {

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

    @Test
    public void testValidAndInvalidAnonymousNames() {
        Assert.assertTrue(MdnsAdvertiser.isValidAnonymousName("s-a1b2c3d4e5f60708"));
        Assert.assertTrue(MdnsAdvertiser.isValidAnonymousName("node-123"));
        Assert.assertFalse(MdnsAdvertiser.isValidAnonymousName(null));
        Assert.assertFalse(MdnsAdvertiser.isValidAnonymousName("ab"));
        Assert.assertFalse(MdnsAdvertiser.isValidAnonymousName("-bad"));
        Assert.assertFalse(MdnsAdvertiser.isValidAnonymousName("bad-"));
        Assert.assertFalse(MdnsAdvertiser.isValidAnonymousName("Pixel 6a"));
        Assert.assertFalse(MdnsAdvertiser.isValidAnonymousName("bad.dot"));
        Assert.assertFalse(MdnsAdvertiser.isValidAnonymousName("UPPERCASE"));

        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 64; ++i) {
            tooLong.append('a');
        }
        try {
            MdnsAdvertiser.encodeDomainName(tooLong.toString() + ".local");
            Assert.fail("Expected IllegalArgumentException for >63-byte DNS label");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void testDecodeRejectsCompressionPointerLoopAndTruncation() {
        // Infinite self-referencing compression pointer at offset 12 -> 0xC0 0x0C
        byte[] loopPkt = new byte[] {
            0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            (byte) 0xC0, 0x0C, 0x00, 0x0C, 0x00, 0x01
        };
        Assert.assertTrue(MdnsAdvertiser.parseQuestions(loopPkt, 0, loopPkt.length).isEmpty());

        // Truncated label length exceeding buffer
        byte[] truncPkt = new byte[] {
            0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x20, 'a', 'b', 'c'
        };
        Assert.assertTrue(MdnsAdvertiser.parseQuestions(truncPkt, 0, truncPkt.length).isEmpty());
    }

    @Test
    public void testSubnetAwareAddressSelection() throws Exception {
        Inet4Address wlan0 = (Inet4Address) InetAddress.getByName("172.29.154.179");
        Inet4Address wlan2 = (Inet4Address) InetAddress.getByName("10.116.97.228");
        List<MdnsAdvertiser.AddrEntry> entries = Arrays.asList(
                new MdnsAdvertiser.AddrEntry(null, wlan0, (short) 21),
                new MdnsAdvertiser.AddrEntry(null, wlan2, (short) 24)
        );

        List<Inet4Address> forMac = MdnsAdvertiser.selectAddressesForPeer(entries, InetAddress.getByName("10.116.97.185"));
        Assert.assertEquals(1, forMac.size());
        Assert.assertEquals("10.116.97.228", forMac.get(0).getHostAddress());

        List<Inet4Address> forCampus = MdnsAdvertiser.selectAddressesForPeer(entries, InetAddress.getByName("172.29.155.10"));
        Assert.assertEquals(1, forCampus.size());
        Assert.assertEquals("172.29.154.179", forCampus.get(0).getHostAddress());

        List<Inet4Address> forOther = MdnsAdvertiser.selectAddressesForPeer(entries, InetAddress.getByName("192.168.50.2"));
        Assert.assertEquals(2, forOther.size());
    }

    @Test
    public void testUnicastQueryRespondsWithAnonymousRecordsAndRespectsDisable() throws Exception {
        Inet4Address fakeIp = (Inet4Address) InetAddress.getByName("10.116.97.228");
        InetAddress group = InetAddress.getByName(MdnsAdvertiser.MDNS_GROUP);
        String anonName = "s-deadbeef01234567";

        try (MdnsAdvertiser adv = new MdnsAdvertiser(anonName, 27183, group, 0, QUIET_LOG, Collections.singletonList(fakeIp));
             DatagramSocket client = new DatagramSocket()) {
            client.setSoTimeout(2000);
            int advPort = adv.getLocalPort();

            // Send PTR query for _scrcpy-tls._tcp.local
            byte[] query = buildQuery(0x1234, MdnsAdvertiser.SERVICE_TYPE, MdnsAdvertiser.TYPE_PTR);
            client.send(new DatagramPacket(query, query.length, InetAddress.getLoopbackAddress(), advPort));

            byte[] rx = new byte[1500];
            DatagramPacket resp = new DatagramPacket(rx, rx.length);
            client.receive(resp);

            Assert.assertTrue(resp.getLength() > 12);
            // Legacy unicast preserves transaction ID
            Assert.assertEquals(0x12, rx[0] & 0xFF);
            Assert.assertEquals(0x34, rx[1] & 0xFF);
            // QR=1, AA=1
            Assert.assertEquals(0x84, rx[2] & 0xFF);

            String payloadAscii = new String(rx, 0, resp.getLength(), StandardCharsets.ISO_8859_1);
            Assert.assertTrue(payloadAscii.contains(anonName));
            Assert.assertTrue(payloadAscii.contains("_scrcpy-tls"));
            Assert.assertFalse(payloadAscii.toLowerCase().contains("pixel"));

            // Verify A record bytes 10.116.97.228 appear in response
            boolean foundIp = false;
            for (int i = 0; i <= resp.getLength() - 4; ++i) {
                if ((rx[i] & 0xFF) == 10 && (rx[i + 1] & 0xFF) == 116
                        && (rx[i + 2] & 0xFF) == 97 && (rx[i + 3] & 0xFF) == 228) {
                    foundIp = true;
                    break;
                }
            }
            Assert.assertTrue("Expected advertised IPv4 bytes in mDNS response", foundIp);

            // Disable (kill switch) -> no reply to subsequent queries
            adv.setEnabled(false);
            client.setSoTimeout(300);
            client.send(new DatagramPacket(query, query.length, InetAddress.getLoopbackAddress(), advPort));
            try {
                client.receive(resp);
                Assert.fail("Disabled mDNS advertiser must not respond to queries");
            } catch (java.net.SocketTimeoutException expected) {
                // expected
            }
        }
    }

    private static byte[] buildQuery(int txId, String qname, int qtype) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((txId >>> 8) & 0xFF);
        out.write(txId & 0xFF);
        out.write(0);
        out.write(0); // flags: standard query
        out.write(0);
        out.write(1); // QDCOUNT=1
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(0);
        byte[] enc = MdnsAdvertiser.encodeDomainName(qname);
        out.write(enc, 0, enc.length);
        out.write((qtype >>> 8) & 0xFF);
        out.write(qtype & 0xFF);
        out.write(0);
        out.write(1); // CLASS_IN
        return out.toByteArray();
    }
}
