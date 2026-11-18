package com.genymobile.scrcpy.net;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Java RFC 6762 / RFC 6763 anonymous mDNS responder for zero-IP discovery.
 *
 * <p>Advertises only an opaque anonymous instance name (e.g. {@code s-a1b2c3d4e5f60708})
 * under {@code _scrcpy-tls._tcp.local.} with an empty TXT record and an anonymous
 * {@code <instance>.local.} target hostname, never leaking device model, serial, or user info.</p>
 *
 * <p>No Android dependency so it can be unit-tested on a plain JVM.</p>
 */
public final class MdnsAdvertiser implements Closeable {

    public static final String MDNS_GROUP = "224.0.0.251";
    public static final int MDNS_PORT = 5353;
    public static final String SERVICE_TYPE = "_scrcpy-tls._tcp.local";
    public static final String META_QUERY_NAME = "_services._dns-sd._udp.local";

    static final int TYPE_A = 1;
    static final int TYPE_PTR = 12;
    static final int TYPE_TXT = 16;
    static final int TYPE_SRV = 33;
    static final int TYPE_ANY = 255;

    private static final int CLASS_IN = 1;
    private static final int CLASS_FLUSH = 0x8000;
    private static final int QU_BIT = 0x8000;
    private static final int MASK_META = 1;
    private static final int MASK_PTR = 1 << 1;
    private static final int MASK_SRV = 1 << 2;
    private static final int MASK_TXT = 1 << 3;
    private static final int MASK_A = 1 << 4;
    private static final int MASK_ANNOUNCE_ALL = MASK_PTR | MASK_SRV | MASK_TXT | MASK_A;
    private static final int TTL_SECONDS = 120;
    private static final int MAX_PACKET_SIZE = 1500;
    private static final int MAX_QUESTIONS = 32;
    private static final int MAX_POINTER_HOPS = 16;
    private static final int SOCKET_TIMEOUT_MS = 2_000;
    private static final long INTERFACE_REFRESH_MS = 10_000;
    private static final long PERIODIC_ANNOUNCE_MS = 60_000;

    static final class AddrEntry {
        private final NetworkInterface iface;
        private final Inet4Address address;
        private final short prefixLength;

        AddrEntry(NetworkInterface iface, Inet4Address address, short prefixLength) {
            this.iface = iface;
            this.address = address;
            this.prefixLength = prefixLength;
        }

        boolean matchesSubnet(InetAddress peer) {
            if (!(peer instanceof Inet4Address)) {
                return false;
            }
            int prefix = Math.max(0, Math.min(32, prefixLength));
            if (prefix == 0) {
                return false;
            }
            int mask = prefix == 32 ? -1 : ~((1 << (32 - prefix)) - 1);
            int localIp = ipv4ToInt(address.getAddress());
            int peerIp = ipv4ToInt(peer.getAddress());
            return (localIp & mask) == (peerIp & mask);
        }

        private static int ipv4ToInt(byte[] b) {
            return ((b[0] & 0xFF) << 24)
                    | ((b[1] & 0xFF) << 16)
                    | ((b[2] & 0xFF) << 8)
                    | (b[3] & 0xFF);
        }
    }

    static final class Question {
        private final String qname;
        private final int qtype;
        private final int qclass;
        private final boolean unicastResponse;

        Question(String qname, int qtype, int qclass, boolean unicastResponse) {
            this.qname = qname;
            this.qtype = qtype;
            this.qclass = qclass;
            this.unicastResponse = unicastResponse;
        }

        String getQname() {
            return qname;
        }

        int getQtype() {
            return qtype;
        }

        int getQclass() {
            return qclass;
        }

        boolean isUnicastResponse() {
            return unicastResponse;
        }
    }

    private final String instanceName;
    private final String serviceFullName;
    private final String hostTargetName;
    private final int servicePort;
    private final InetAddress groupAddr;
    private final int mdnsPort;
    private final TlsGate.Log log;
    private final MulticastSocket socket;
    private final Object sendLock = new Object();
    private final Thread workerThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Map<String, Set<String>> joinedInterfaceIps = new HashMap<>();

    private volatile boolean enabled = true;
    private volatile List<AddrEntry> overrideAddresses;

    public MdnsAdvertiser(String instanceName, int servicePort, TlsGate.Log log) throws IOException {
        this(instanceName, servicePort, InetAddress.getByName(MDNS_GROUP), MDNS_PORT, log, null);
    }

    MdnsAdvertiser(String instanceName, int servicePort, InetAddress groupAddr, int mdnsPort,
                   TlsGate.Log log, List<Inet4Address> fixedAddresses) throws IOException {
        if (!isValidAnonymousName(instanceName)) {
            throw new IllegalArgumentException("Invalid anonymous mDNS instance name: " + instanceName);
        }
        if (servicePort < 1 || servicePort > 65535) {
            throw new IllegalArgumentException("Invalid service port: " + servicePort);
        }
        this.instanceName = instanceName.toLowerCase(Locale.US);
        this.serviceFullName = this.instanceName + "." + SERVICE_TYPE;
        this.hostTargetName = this.instanceName + ".local";
        this.servicePort = servicePort;
        this.groupAddr = groupAddr;
        this.mdnsPort = mdnsPort;
        this.log = log;
        if (fixedAddresses != null) {
            List<AddrEntry> list = new ArrayList<>();
            for (Inet4Address addr : fixedAddresses) {
                list.add(new AddrEntry(null, addr, (short) 24));
            }
            this.overrideAddresses = Collections.unmodifiableList(list);
        }

        MulticastSocket ms = new MulticastSocket(null);
        ms.setReuseAddress(true);
        ms.bind(new InetSocketAddress(mdnsPort));
        ms.setTimeToLive(255);
        ms.setSoTimeout(SOCKET_TIMEOUT_MS);
        this.socket = ms;

        refreshJoinedInterfaces();

        this.workerThread = new Thread(this::serveLoop, "MdnsAdvertiser");
        this.workerThread.setDaemon(true);
        this.workerThread.start();
    }

    public static boolean isValidAnonymousName(String name) {
        if (name == null || name.length() < 3 || name.length() > 32) {
            return false;
        }
        for (int i = 0; i < name.length(); ++i) {
            char c = name.charAt(i);
            boolean alnum = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            boolean hyphen = (c == '-' && i > 0 && i < name.length() - 1);
            if (!alnum && !hyphen) {
                return false;
            }
        }
        return true;
    }

    public String getInstanceName() {
        return instanceName;
    }

    public int getLocalPort() {
        return socket.getLocalPort();
    }

    public void setEnabled(boolean newEnabled) {
        boolean prev = this.enabled;
        this.enabled = newEnabled;
        if (prev && !newEnabled) {
            sendAnnouncement(0);
        } else if (!prev && newEnabled) {
            sendAnnouncement(TTL_SECONDS);
        }
    }

    private void serveLoop() {
        sendAnnouncement(TTL_SECONDS);
        long lastRefreshMs = System.currentTimeMillis();
        long lastAnnounceMs = lastRefreshMs;
        Map<String, Inet4Address> lastIps = currentIpMap();

        byte[] buf = new byte[MAX_PACKET_SIZE];
        DatagramPacket packet = new DatagramPacket(buf, buf.length);

        while (!closed.get()) {
            try {
                packet.setLength(buf.length);
                socket.receive(packet);
                if (enabled) {
                    handleIncomingPacket(packet);
                }
            } catch (SocketTimeoutException ignored) {
                // periodic maintenance below
            } catch (IOException e) {
                if (!closed.get()) {
                    log.warn("mDNS receive error: " + e.getMessage());
                }
            }

            long now = System.currentTimeMillis();
            if (now - lastRefreshMs >= INTERFACE_REFRESH_MS) {
                lastRefreshMs = now;
                refreshJoinedInterfaces();
                Map<String, Inet4Address> currentIps = currentIpMap();
                if (!currentIps.keySet().equals(lastIps.keySet())) {
                    if (enabled) {
                        sendStaleAddressGoodbyes(lastIps, currentIps);
                        sendAnnouncement(TTL_SECONDS);
                        lastAnnounceMs = now;
                    }
                    lastIps = currentIps;
                }
            }
            if (enabled && now - lastAnnounceMs >= PERIODIC_ANNOUNCE_MS) {
                lastAnnounceMs = now;
                sendAnnouncement(TTL_SECONDS);
            }
        }
    }

    private void handleIncomingPacket(DatagramPacket packet) {
        byte[] data = packet.getData();
        int offset = packet.getOffset();
        int len = packet.getLength();
        if (len < 12) {
            return;
        }
        int txId = readU16(data, offset);
        int flags = readU16(data, offset + 2);
        // Ignore responses (QR == 1) or non-zero opcodes
        if ((flags & 0xF800) != 0) {
            return;
        }

        List<Question> questions = parseQuestions(data, offset, len);
        if (questions.isEmpty()) {
            return;
        }

        int mask = 0;
        boolean wantUnicast = packet.getPort() != mdnsPort;

        for (Question q : questions) {
            if (q.qclass != CLASS_IN && q.qclass != TYPE_ANY) {
                continue;
            }
            String name = q.qname.toLowerCase(Locale.US);
            if (name.equals(META_QUERY_NAME) && (q.qtype == TYPE_PTR || q.qtype == TYPE_ANY)) {
                mask |= MASK_META;
            } else if (name.equals(SERVICE_TYPE) && (q.qtype == TYPE_PTR || q.qtype == TYPE_ANY)) {
                mask |= MASK_PTR;
            } else if (name.equals(serviceFullName)) {
                if (q.qtype == TYPE_SRV || q.qtype == TYPE_ANY) {
                    mask |= MASK_SRV;
                }
                if (q.qtype == TYPE_TXT || q.qtype == TYPE_ANY) {
                    mask |= MASK_TXT;
                }
            } else if (name.equals(hostTargetName) && (q.qtype == TYPE_A || q.qtype == TYPE_ANY)) {
                mask |= MASK_A;
            }
            if (q.unicastResponse) {
                wantUnicast = true;
            }
        }

        if (mask == 0) {
            return;
        }

        List<AddrEntry> active = collectActiveAddresses();
        if (active.isEmpty()) {
            return;
        }

        List<Inet4Address> chosenIps = selectAddressesForPeer(active, packet.getAddress());
        boolean legacyUnicast = packet.getPort() != mdnsPort;
        int respId = legacyUnicast ? txId : 0;
        boolean cacheFlush = !legacyUnicast && !wantUnicast;

        byte[] response = buildResponsePacket(respId, mask, chosenIps, TTL_SECONDS, cacheFlush);
        if (response == null) {
            return;
        }

        try {
            if (wantUnicast) {
                synchronized (sendLock) {
                    socket.send(new DatagramPacket(response, response.length, packet.getAddress(), packet.getPort()));
                }
            } else {
                sendMulticastOnMatchingInterface(response, active, packet.getAddress());
            }
        } catch (IOException e) {
            if (!closed.get()) {
                log.warn("mDNS reply failed: " + e.getMessage());
            }
        }
    }

    private void sendMulticastOnMatchingInterface(byte[] response, List<AddrEntry> active, InetAddress peer) throws IOException {
        NetworkInterface matched = null;
        for (AddrEntry e : active) {
            if (e.iface != null && e.matchesSubnet(peer)) {
                matched = e.iface;
                break;
            }
        }
        synchronized (sendLock) {
            if (matched != null) {
                try {
                    socket.setNetworkInterface(matched);
                } catch (SocketException ignored) {
                    // fall through to default interface
                }
            }
            socket.send(new DatagramPacket(response, response.length, groupAddr, mdnsPort));
        }
    }

    private void sendStaleAddressGoodbyes(Map<String, Inet4Address> previousIps, Map<String, Inet4Address> currentIps) {
        List<Inet4Address> departed = new ArrayList<>();
        for (Map.Entry<String, Inet4Address> e : previousIps.entrySet()) {
            if (!currentIps.containsKey(e.getKey())) {
                departed.add(e.getValue());
            }
        }
        if (departed.isEmpty()) {
            return;
        }
        byte[] pkt = buildResponsePacket(0, MASK_A, departed, 0, true);
        if (pkt == null) {
            return;
        }
        List<AddrEntry> active = collectActiveAddresses();
        synchronized (sendLock) {
            for (AddrEntry entry : active) {
                try {
                    if (entry.iface != null) {
                        socket.setNetworkInterface(entry.iface);
                    }
                    socket.send(new DatagramPacket(pkt, pkt.length, groupAddr, mdnsPort));
                } catch (IOException ignored) {
                    // interface may have gone down
                }
            }
        }
    }

    private void sendAnnouncement(int ttlSeconds) {
        List<AddrEntry> active = collectActiveAddresses();
        if (active.isEmpty()) {
            return;
        }
        synchronized (sendLock) {
            for (AddrEntry entry : active) {
                byte[] pkt = buildResponsePacket(0, MASK_ANNOUNCE_ALL,
                        Collections.singletonList(entry.address), ttlSeconds, true);
                if (pkt == null) {
                    continue;
                }
                try {
                    if (entry.iface != null) {
                        socket.setNetworkInterface(entry.iface);
                    }
                    socket.send(new DatagramPacket(pkt, pkt.length, groupAddr, mdnsPort));
                } catch (IOException ignored) {
                    // interface may have gone down
                }
            }
        }
    }

    private void refreshJoinedInterfaces() {
        if (overrideAddresses != null) {
            try {
                socket.joinGroup(groupAddr);
            } catch (IOException ignored) {
                // best effort in test mode
            }
            return;
        }
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) {
                return;
            }
            Set<String> activeNames = new HashSet<>();
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!isUsableInterface(nif)) {
                    continue;
                }
                Set<String> ips = extractIpv4Strings(nif);
                if (ips.isEmpty()) {
                    continue;
                }
                String name = nif.getName();
                activeNames.add(name);
                Set<String> prevIps = joinedInterfaceIps.get(name);
                if (ips.equals(prevIps)) {
                    continue;
                }
                InetSocketAddress groupSockAddr = new InetSocketAddress(groupAddr, mdnsPort);
                if (prevIps != null) {
                    try {
                        socket.leaveGroup(groupSockAddr, nif);
                    } catch (IOException ignored) {
                        // membership may already be dropped by kernel
                    }
                }
                try {
                    socket.joinGroup(groupSockAddr, nif);
                    joinedInterfaceIps.put(name, ips);
                } catch (IOException ignored) {
                    joinedInterfaceIps.remove(name);
                }
            }
            // Prune interfaces that went down so we re-join when they come back up
            joinedInterfaceIps.keySet().retainAll(activeNames);
        } catch (SocketException ignored) {
            // ignore transient interface enumeration failure
        }
    }

    private static Set<String> extractIpv4Strings(NetworkInterface nif) {
        Set<String> ips = new HashSet<>();
        for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
            InetAddress addr = ia.getAddress();
            if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                ips.add(addr.getHostAddress());
            }
        }
        return ips;
    }

    private Map<String, Inet4Address> currentIpMap() {
        Map<String, Inet4Address> ips = new LinkedHashMap<>();
        for (AddrEntry e : collectActiveAddresses()) {
            ips.put(e.address.getHostAddress(), e.address);
        }
        return ips;
    }

    private List<AddrEntry> collectActiveAddresses() {
        List<AddrEntry> fixed = overrideAddresses;
        if (fixed != null) {
            return fixed;
        }
        List<AddrEntry> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) {
                return result;
            }
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!isUsableInterface(nif)) {
                    continue;
                }
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        result.add(new AddrEntry(nif, (Inet4Address) addr, ia.getNetworkPrefixLength()));
                    }
                }
            }
        } catch (SocketException ignored) {
            // return whatever we gathered
        }
        return result;
    }

    static boolean isUsableInterface(NetworkInterface nif) throws SocketException {
        if (nif == null || !nif.isUp() || nif.isLoopback() || nif.isPointToPoint() || !nif.supportsMulticast()) {
            return false;
        }
        String name = nif.getName().toLowerCase(Locale.US);
        // Exclude cellular/modem/dummy interfaces
        return !name.startsWith("rmnet") && !name.startsWith("ccmni") && !name.startsWith("dummy") && !name.startsWith("tun");
    }

    static List<Inet4Address> selectAddressesForPeer(List<AddrEntry> active, InetAddress peer) {
        List<Inet4Address> matched = new ArrayList<>();
        for (AddrEntry e : active) {
            if (e.matchesSubnet(peer)) {
                matched.add(e.address);
            }
        }
        if (!matched.isEmpty()) {
            return matched;
        }
        List<Inet4Address> all = new ArrayList<>(active.size());
        for (AddrEntry e : active) {
            all.add(e.address);
        }
        return all;
    }

    byte[] buildResponsePacket(int txId, int mask, List<Inet4Address> ips, int ttl, boolean cacheFlush) {
        boolean includeMeta = (mask & MASK_META) != 0;
        boolean includePtr = (mask & MASK_PTR) != 0;
        boolean includeSrv = (mask & MASK_SRV) != 0;
        boolean includeTxt = (mask & MASK_TXT) != 0;
        boolean includeA = (mask & MASK_A) != 0;
        ByteArrayOutputStream answers = new ByteArrayOutputStream(256);
        ByteArrayOutputStream additionals = new ByteArrayOutputStream(256);
        int anCount = 0;
        int arCount = 0;

        int uniqueClass = cacheFlush ? (CLASS_IN | CLASS_FLUSH) : CLASS_IN;

        if (includeMeta) {
            writeRecord(answers, META_QUERY_NAME, TYPE_PTR, CLASS_IN, ttl, encodeDomainName(SERVICE_TYPE));
            anCount++;
        }
        if (includePtr) {
            writeRecord(answers, SERVICE_TYPE, TYPE_PTR, CLASS_IN, ttl, encodeDomainName(serviceFullName));
            anCount++;
        }
        if (includeSrv) {
            writeRecord(answers, serviceFullName, TYPE_SRV, uniqueClass, ttl, encodeSrvRdata(servicePort, hostTargetName));
            anCount++;
        } else if (includePtr) {
            writeRecord(additionals, serviceFullName, TYPE_SRV, uniqueClass, ttl, encodeSrvRdata(servicePort, hostTargetName));
            arCount++;
        }
        if (includeTxt) {
            writeRecord(answers, serviceFullName, TYPE_TXT, uniqueClass, ttl, new byte[] {0});
            anCount++;
        } else if (includePtr || includeSrv) {
            writeRecord(additionals, serviceFullName, TYPE_TXT, uniqueClass, ttl, new byte[] {0});
            arCount++;
        }

        if (includeA) {
            for (Inet4Address ip : ips) {
                writeRecord(answers, hostTargetName, TYPE_A, uniqueClass, ttl, ip.getAddress());
                anCount++;
            }
        } else if (includePtr || includeSrv) {
            for (Inet4Address ip : ips) {
                writeRecord(additionals, hostTargetName, TYPE_A, uniqueClass, ttl, ip.getAddress());
                arCount++;
            }
        }

        if (anCount == 0 && arCount == 0) {
            return null;
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(12 + answers.size() + additionals.size());
        writeU16(out, txId);
        writeU16(out, 0x8400); // QR=1, AA=1
        writeU16(out, 0); // QDCOUNT
        writeU16(out, anCount);
        writeU16(out, 0); // NSCOUNT
        writeU16(out, arCount);
        out.write(answers.toByteArray(), 0, answers.size());
        out.write(additionals.toByteArray(), 0, additionals.size());
        return out.toByteArray();
    }

    static List<Question> parseQuestions(byte[] data, int baseOffset, int length) {
        if (length < 12) {
            return Collections.emptyList();
        }
        int qdCount = readU16(data, baseOffset + 4);
        if (qdCount <= 0 || qdCount > MAX_QUESTIONS) {
            return Collections.emptyList();
        }

        List<Question> questions = new ArrayList<>(qdCount);
        int end = baseOffset + length;
        int pos = baseOffset + 12;

        for (int i = 0; i < qdCount; ++i) {
            StringBuilder nameOut = new StringBuilder();
            int nextPos = decodeDomainName(data, baseOffset, end, pos, nameOut);
            if (nextPos < 0 || nextPos + 4 > end) {
                return Collections.emptyList();
            }
            int qtype = readU16(data, nextPos);
            int rawClass = readU16(data, nextPos + 2);
            boolean unicast = (rawClass & QU_BIT) != 0;
            int qclass = rawClass & 0x7FFF;
            questions.add(new Question(nameOut.toString(), qtype, qclass, unicast));
            pos = nextPos + 4;
        }
        return questions;
    }

    static int decodeDomainName(byte[] data, int baseOffset, int end, int startPos, StringBuilder out) {
        int pos = startPos;
        int returnPos = -1;
        int hops = 0;

        while (pos < end) {
            int labelLen = data[pos] & 0xFF;
            if (labelLen == 0) {
                return returnPos >= 0 ? returnPos : pos + 1;
            }
            if ((labelLen & 0xC0) == 0xC0) {
                if (pos + 1 >= end) {
                    return -1;
                }
                int ptr = ((labelLen & 0x3F) << 8) | (data[pos + 1] & 0xFF);
                int target = baseOffset + ptr;
                if (target < baseOffset || target >= end) {
                    return -1;
                }
                if (returnPos < 0) {
                    returnPos = pos + 2;
                }
                pos = target;
                if (++hops > MAX_POINTER_HOPS) {
                    return -1;
                }
                continue;
            }
            if ((labelLen & 0xC0) != 0) {
                return -1;
            }
            pos++;
            if (pos + labelLen > end) {
                return -1;
            }
            if (out.length() > 0) {
                out.append('.');
            }
            out.append(new String(data, pos, labelLen, StandardCharsets.UTF_8));
            pos += labelLen;
            if (out.length() > 255) {
                return -1;
            }
        }
        return -1;
    }

    static byte[] encodeDomainName(String name) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(name.length() + 2);
        String[] labels = name.split("\\.");
        for (String label : labels) {
            if (label.isEmpty()) {
                continue;
            }
            byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 63) {
                throw new IllegalArgumentException("DNS label exceeds 63 bytes: " + label);
            }
            out.write(bytes.length);
            out.write(bytes, 0, bytes.length);
        }
        out.write(0);
        return out.toByteArray();
    }

    private static byte[] encodeSrvRdata(int port, String target) {
        byte[] targetBytes = encodeDomainName(target);
        ByteArrayOutputStream out = new ByteArrayOutputStream(6 + targetBytes.length);
        writeU16(out, 0); // priority
        writeU16(out, 0); // weight
        writeU16(out, port);
        out.write(targetBytes, 0, targetBytes.length);
        return out.toByteArray();
    }

    private static void writeRecord(ByteArrayOutputStream out, String name, int type, int clazz, int ttl, byte[] rdata) {
        byte[] encodedName = encodeDomainName(name);
        out.write(encodedName, 0, encodedName.length);
        writeU16(out, type);
        writeU16(out, clazz);
        writeU32(out, ttl);
        writeU16(out, rdata.length);
        out.write(rdata, 0, rdata.length);
    }

    private static int readU16(byte[] data, int off) {
        return ((data[off] & 0xFF) << 8) | (data[off + 1] & 0xFF);
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            if (enabled) {
                sendAnnouncement(0);
            }
            socket.close();
            workerThread.interrupt();
        }
    }
}
