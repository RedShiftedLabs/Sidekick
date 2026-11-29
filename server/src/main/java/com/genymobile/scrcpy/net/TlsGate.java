package com.genymobile.scrcpy.net;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Authenticated TLS 1.3 gate for persistent daemon mode.
 *
 * <p>Security properties:
 * <ul>
 *   <li>TLS 1.3 only, mandatory client authentication ({@code setNeedClientAuth(true)}).</li>
 *   <li>Pinned client public keys (SPKI SHA-256), ignoring CA chains completely.</li>
 *   <li>Zero application bytes parsed before {@link SSLSocket#startHandshake()} succeeds.</li>
 *   <li>Bounded handshake concurrency (max 4), 3-second handshake timeout, per-IP exponential backoff.</li>
 *   <li>Reloadable authorized-client file (for revocation) and optional armed/kill-switch file.</li>
 * </ul>
 * </p>
 *
 * <p>No Android dependency so it can be unit-tested on a plain JVM.</p>
 */
public final class TlsGate implements Closeable {

    public static final int ROLE_VIDEO = 0;
    public static final int ROLE_AUDIO = 1;
    public static final int ROLE_CONTROL = 2;

    private static final int HANDSHAKE_TIMEOUT_MS = 3_000;
    private static final int MAX_CONCURRENT_HANDSHAKES = 4;
    private static final int RATE_LIMIT_THRESHOLD = 5;
    private static final long RATE_LIMIT_BASE_BACKOFF_MS = 2_000;
    private static final long RATE_LIMIT_MAX_BACKOFF_MS = 60_000;
    private static final int MAX_TRACKED_IPS = 256;

    public interface Log {
        void info(String message);

        void warn(String message);

        void error(String message, Throwable t);
    }

    public static final class Peer {
        @SuppressWarnings("checkstyle:VisibilityModifier")
        public final Socket socket;
        @SuppressWarnings("checkstyle:VisibilityModifier")
        public final int role;
        @SuppressWarnings("checkstyle:VisibilityModifier")
        public final String fingerprint;
        @SuppressWarnings("checkstyle:VisibilityModifier")
        public final String label;
        @SuppressWarnings("checkstyle:VisibilityModifier")
        public final String address;

        Peer(Socket socket, int role, String fingerprint, String label, String address) {
            this.socket = socket;
            this.role = role;
            this.fingerprint = fingerprint;
            this.label = label;
            this.address = address;
        }
    }

    private static final class IpThrottle {
        private int failures;
        private long blockedUntilMs;
    }

    private final SSLServerSocket serverSocket;
    private final File clientsFile;
    private final File armedFile;
    private final Log log;
    private final BlockingQueue<Peer> readyQueue = new LinkedBlockingQueue<>(8);
    private final ExecutorService handshakePool;
    private final Thread acceptThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, IpThrottle> throttles = new ConcurrentHashMap<>();
    private final Object stateLock = new Object();

    private volatile boolean accepting = true;
    private String activeSessionFingerprint;
    private String assemblyFingerprint;
    private volatile String serverSpkiSha256 = "";
    private volatile Map<String, byte[]> pinnedFingerprints = Collections.emptyMap();
    private volatile Map<String, String> pinnedLabels = Collections.emptyMap();
    private volatile AuditLog auditLog;
    // Visible for testing
    @SuppressWarnings("checkstyle:VisibilityModifier")
    volatile boolean rateLimitLoopback;

    private static final class UnpairedClientException extends CertificateException {
        private final String fingerprintHex;

        UnpairedClientException(String fingerprintHex) {
            super("Unpaired client key: " + fingerprintHex);
            this.fingerprintHex = fingerprintHex;
        }

        String getFingerprintHex() {
            return fingerprintHex;
        }
    }

    public TlsGate(String bindAddress, int port, File keystoreFile, char[] keystorePassword,
                   File clientsFile, File armedFile, Log log) throws IOException, GeneralSecurityException {
        this.clientsFile = clientsFile;
        this.armedFile = armedFile;
        this.log = log;

        reloadAuthorizedClients();

        SSLContext sslContext = buildSslContext(keystoreFile, keystorePassword);
        SSLServerSocketFactory factory = sslContext.getServerSocketFactory();

        SSLServerSocket ss = (SSLServerSocket) factory.createServerSocket();
        ss.setReuseAddress(true);
        ss.setNeedClientAuth(true);
        ss.setEnabledProtocols(new String[] {"TLSv1.3"});

        InetAddress bind = (bindAddress != null && !bindAddress.isEmpty())
                ? InetAddress.getByName(bindAddress)
                : null;
        ss.bind(new InetSocketAddress(bind, port), 16);
        this.serverSocket = ss;

        this.handshakePool = new ThreadPoolExecutor(
                0, MAX_CONCURRENT_HANDSHAKES,
                30L, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "TlsGate-handshake");
                    t.setDaemon(true);
                    return t;
                });

        this.acceptThread = new Thread(this::acceptLoop, "TlsGate-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    public int getLocalPort() {
        return serverSocket.getLocalPort();
    }

    public String getServerSpkiSha256() {
        return serverSpkiSha256 != null ? serverSpkiSha256 : "";
    }

    public void setAuditLog(AuditLog auditLog) {
        this.auditLog = auditLog;
    }

    public void setAccepting(boolean accepting) {
        synchronized (stateLock) {
            this.accepting = accepting;
            if (!accepting) {
                drainReadyQueue();
            }
        }
    }

    public boolean isAccepting() {
        synchronized (stateLock) {
            return accepting;
        }
    }

    public boolean isClosed() {
        return closed.get();
    }

    public void setActiveSessionFingerprint(String fingerprint) {
        synchronized (stateLock) {
            this.activeSessionFingerprint = fingerprint;
        }
    }

    public void setAssemblyFingerprint(String fingerprint) {
        synchronized (stateLock) {
            this.assemblyFingerprint = fingerprint;
        }
    }

    /**
     * Atomically lock session acceptance to {@code fingerprint}, discard any stale queued sockets,
     * and enable accepting handover connections from that same client.
     */
    public void beginSession(String fingerprint) {
        synchronized (stateLock) {
            this.activeSessionFingerprint = fingerprint;
            this.assemblyFingerprint = null;
            drainReadyQueue();
            this.accepting = true;
        }
    }

    /**
     * Atomically clear session state and drain any queued sockets; optionally re-enable accepting
     * when returning to idle.
     */
    public void endSession(boolean rearmAccepting) {
        synchronized (stateLock) {
            this.accepting = rearmAccepting;
            this.activeSessionFingerprint = null;
            this.assemblyFingerprint = null;
            drainReadyQueue();
        }
    }

    /**
     * Clear assembly lock and stale queued sockets without re-enabling accepting.
     */
    public void clearAssembly() {
        synchronized (stateLock) {
            this.assemblyFingerprint = null;
            drainReadyQueue();
        }
    }

    /**
     * Reset session assembly state after an incomplete/failed session attempt:
     * clears the assembly fingerprint lock, discards any stale queued sockets,
     * and re-enables accepting new connections.
     */
    public void resetAssembly() {
        synchronized (stateLock) {
            this.assemblyFingerprint = null;
            drainReadyQueue();
            this.accepting = true;
        }
    }

    public Peer poll(long timeoutMs) throws InterruptedException {
        return readyQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
    }

    private void drainReadyQueue() {
        Peer stale;
        while ((stale = readyQueue.poll()) != null) {
            closeQuietly(stale.socket);
        }
    }

    private SSLContext buildSslContext(File keystoreFile, char[] password) throws IOException, GeneralSecurityException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(keystoreFile)) {
            ks.load(in, password);
        }

        Enumeration<String> aliases = ks.aliases();
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            Certificate cert = ks.getCertificate(alias);
            if (cert instanceof X509Certificate) {
                this.serverSpkiSha256 = toHex(spkiSha256((X509Certificate) cert));
                break;
            }
        }

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, password);

        X509TrustManager pinningTrustManager = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length != 1) {
                    throw new CertificateException("Expected single pinned client certificate");
                }
                byte[] actualFp = spkiSha256(chain[0]);
                try {
                    reloadAuthorizedClients();
                } catch (IOException e) {
                    throw new CertificateException("Failed to read authorized clients", e);
                }
                Map<String, byte[]> allowed = pinnedFingerprints;
                if (allowed.isEmpty()) {
                    throw new CertificateException("No authorized clients configured");
                }
                boolean matched = false;
                for (byte[] expected : allowed.values()) {
                    if (MessageDigest.isEqual(actualFp, expected)) {
                        matched = true;
                        break;
                    }
                }
                if (!matched) {
                    throw new UnpairedClientException(toHex(actualFp));
                }
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Server-side TrustManager does not validate servers");
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };

        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(kmf.getKeyManagers(), new TrustManager[] {pinningTrustManager}, null);
        return ctx;
    }

    private synchronized void reloadAuthorizedClients() throws IOException {
        if (!clientsFile.isFile()) {
            pinnedFingerprints = Collections.emptyMap();
            pinnedLabels = Collections.emptyMap();
            throw new IOException("Authorized clients file missing: " + clientsFile.getPath());
        }
        Map<String, byte[]> fps = new LinkedHashMap<>();
        Map<String, String> labels = new LinkedHashMap<>();
        try (BufferedReader br = new BufferedReader(new FileReader(clientsFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+", 2);
                String hex = parts[0].replace(":", "").toLowerCase(Locale.US);
                if (hex.length() != 64) {
                    log.warn("Ignoring malformed fingerprint line in " + clientsFile.getName());
                    continue;
                }
                byte[] bytes = fromHex(hex);
                if (bytes == null) {
                    log.warn("Ignoring non-hex fingerprint in " + clientsFile.getName());
                    continue;
                }
                String label = parts.length > 1 ? parts[1].trim() : "paired-client";
                fps.put(hex, bytes);
                labels.put(hex, label);
            }
        }
        pinnedFingerprints = Collections.unmodifiableMap(fps);
        pinnedLabels = Collections.unmodifiableMap(labels);
    }

    public synchronized Map<String, String> getAuthorizedClients() {
        try {
            reloadAuthorizedClients();
        } catch (IOException ignored) {
            // return last known or empty map
        }
        return pinnedLabels;
    }

    public synchronized boolean revokeClient(String fingerprintHex) throws IOException {
        if (fingerprintHex == null || clientsFile == null || !clientsFile.isFile()) {
            return false;
        }
        String target = fingerprintHex.replace(":", "").toLowerCase(Locale.US);
        if (target.length() != 64) {
            return false;
        }

        List<String> keptLines = new ArrayList<>();
        boolean removed = false;
        String removedLabel = "";
        try (BufferedReader br = new BufferedReader(new FileReader(clientsFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    keptLines.add(line);
                    continue;
                }
                String[] parts = trimmed.split("\\s+", 2);
                String hex = parts[0].replace(":", "").toLowerCase(Locale.US);
                if (hex.equals(target)) {
                    removed = true;
                    removedLabel = parts.length > 1 ? parts[1].trim() : "paired-client";
                    continue;
                }
                keptLines.add(line);
            }
        }

        if (!removed) {
            return false;
        }

        writeFileAtomically(clientsFile, keptLines);
        reloadAuthorizedClients();
        recordAudit(AuditLog.TYPE_CLIENT_REVOKED, "local", removedLabel, target, "Paired client revoked");
        return true;
    }

    public synchronized boolean authorizeClient(String fingerprintHex, String label) throws IOException {
        if (fingerprintHex == null || clientsFile == null) {
            return false;
        }
        String target = fingerprintHex.replace(":", "").toLowerCase(Locale.US);
        if (target.length() != 64) {
            return false;
        }
        String cleanLabel = (label == null || label.trim().isEmpty()) ? "cloud-synced-client" : label.trim();

        List<String> lines = new ArrayList<>();
        if (clientsFile.isFile()) {
            try (BufferedReader br = new BufferedReader(new FileReader(clientsFile))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                        String[] parts = trimmed.split("\\s+", 2);
                        String hex = parts[0].replace(":", "").toLowerCase(Locale.US);
                        if (hex.equals(target)) {
                            lines.add(target + " " + cleanLabel);
                            continue;
                        }
                    }
                    lines.add(line);
                }
            }
        }
        boolean found = false;
        for (String l : lines) {
            if (l.trim().startsWith(target)) {
                found = true;
                break;
            }
        }
        if (!found) {
            lines.add(target + " " + cleanLabel);
        }

        writeFileAtomically(clientsFile, lines);
        reloadAuthorizedClients();
        recordAudit(AuditLog.TYPE_CLIENT_PAIRED, "cloud", cleanLabel, target, "Client authorized via cloud sync");
        return true;
    }

    public boolean isArmed() {
        if (armedFile == null) {
            return true;
        }
        if (!armedFile.isFile()) {
            return false;
        }
        try (BufferedReader br = new BufferedReader(new FileReader(armedFile))) {
            String first = br.readLine();
            return first != null && !"0".equals(first.trim()) && !"false".equalsIgnoreCase(first.trim());
        } catch (IOException e) {
            return false;
        }
    }

    public synchronized void setArmed(boolean armed) throws IOException {
        if (armedFile == null) {
            return;
        }
        writeFileAtomically(armedFile, Collections.singletonList(armed ? "1" : "0"));
        if (!armed) {
            synchronized (stateLock) {
                drainReadyQueue();
            }
        }
        recordAudit(armed ? AuditLog.TYPE_ARMED : AuditLog.TYPE_DISARMED, "local", "", "",
                armed ? "Daemon armed" : "Kill switch engaged");
    }

    private static void writeFileAtomically(File target, List<String> lines) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp, false), StandardCharsets.UTF_8))) {
            for (String line : lines) {
                bw.write(line);
                bw.newLine();
            }
        }
        tmp.setReadable(false, false);
        tmp.setReadable(true, true);
        tmp.setWritable(false, false);
        tmp.setWritable(true, true);
        if (!tmp.renameTo(target)) {
            try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(target, false), StandardCharsets.UTF_8))) {
                for (String line : lines) {
                    bw.write(line);
                    bw.newLine();
                }
            }
            tmp.delete();
        }
    }

    private void recordAudit(String type, String ip, String label, String fp, String detail) {
        AuditLog al = this.auditLog;
        if (al != null) {
            al.record(type, ip, label, fp, detail);
        }
    }

    private static String extractUnpairedFingerprint(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (cur instanceof UnpairedClientException) {
                return ((UnpairedClientException) cur).getFingerprintHex();
            }
            cur = cur.getCause();
        }
        return null;
    }

    private void acceptLoop() {
        while (!closed.get()) {
            Socket raw;
            try {
                raw = serverSocket.accept();
            } catch (IOException e) {
                if (!closed.get()) {
                    log.error("TLS accept error", e);
                }
                break;
            }

            String ip = raw.getInetAddress() != null ? raw.getInetAddress().getHostAddress() : "unknown";
            if (!isArmed()) {
                recordAudit(AuditLog.TYPE_REJECTED_DISARMED, ip, "", "", "Connection rejected while disarmed");
                closeQuietly(raw);
                continue;
            }
            if (!accepting) {
                closeQuietly(raw);
                continue;
            }

            if (isRateLimited(ip)) {
                recordAudit(AuditLog.TYPE_REJECTED_RATE_LIMIT, ip, "", "", "Connection dropped by IP backoff");
                closeQuietly(raw);
                continue;
            }

            try {
                handshakePool.execute(() -> handleHandshake((SSLSocket) raw, ip));
            } catch (RejectedExecutionException e) {
                log.warn("Too many concurrent TLS handshakes, dropping connection from " + ip);
                closeQuietly(raw);
            }
        }
    }

    private boolean isAcceptingForFingerprint(String fpHex) {
        synchronized (stateLock) {
            return !closed.get()
                    && accepting
                    && isArmed()
                    && (activeSessionFingerprint == null || activeSessionFingerprint.equals(fpHex))
                    && (assemblyFingerprint == null || assemblyFingerprint.equals(fpHex));
        }
    }

    private void handleHandshake(SSLSocket socket, String ip) {
        try {
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(512 * 1024);
            socket.setReceiveBufferSize(512 * 1024);
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);

            // Parse NOTHING before the TLS 1.3 mTLS handshake succeeds
            socket.startHandshake();

            Certificate[] peerCerts = socket.getSession().getPeerCertificates();
            if (peerCerts == null || peerCerts.length != 1 || !(peerCerts[0] instanceof X509Certificate)) {
                recordFailure(ip);
                recordAudit(AuditLog.TYPE_REJECTED_HANDSHAKE, ip, "", "", "Missing client certificate");
                closeQuietly(socket);
                return;
            }

            String fpHex = toHex(spkiSha256((X509Certificate) peerCerts[0]));
            if (!isAcceptingForFingerprint(fpHex)) {
                closeQuietly(socket);
                return;
            }

            // Authenticated peer now sends 1-byte role (0=video, 1=audio, 2=control)
            int role = socket.getInputStream().read();
            if (role < ROLE_VIDEO || role > ROLE_CONTROL) {
                log.warn("Invalid stream role " + role + " from " + ip);
                recordFailure(ip);
                recordAudit(AuditLog.TYPE_REJECTED_ROLE, ip, "", fpHex, "Invalid stream role " + role);
                closeQuietly(socket);
                return;
            }

            socket.setSoTimeout(0);
            socket.setKeepAlive(true);
            resetFailures(ip);

            String label = pinnedLabels.get(fpHex);
            if (label == null) {
                label = "paired-client";
            }
            Peer peer = new Peer(socket, role, fpHex, label, ip);
            boolean offered;
            synchronized (stateLock) {
                offered = !closed.get()
                        && accepting
                        && isArmed()
                        && (activeSessionFingerprint == null || activeSessionFingerprint.equals(fpHex))
                        && (assemblyFingerprint == null || assemblyFingerprint.equals(fpHex))
                        && readyQueue.offer(peer);
            }
            if (!offered) {
                closeQuietly(socket);
                return;
            }
        } catch (IOException | GeneralSecurityException e) {
            recordFailure(ip);
            String unpairedFp = extractUnpairedFingerprint(e);
            if (unpairedFp != null) {
                recordAudit(AuditLog.TYPE_REJECTED_UNPAIRED, ip, "", unpairedFp, "Unpaired client key rejected");
            } else {
                recordAudit(AuditLog.TYPE_REJECTED_HANDSHAKE, ip, "", "", e.getMessage());
            }
            log.warn("Rejected TLS connection from " + ip + ": " + e.getMessage());
            closeQuietly(socket);
        }
    }

    private static boolean isLoopback(String ip) {
        return "127.0.0.1".equals(ip) || "::1".equals(ip) || "localhost".equalsIgnoreCase(ip);
    }

    private boolean isRateLimited(String ip) {
        if (!rateLimitLoopback && isLoopback(ip)) {
            return false;
        }
        IpThrottle state = throttles.get(ip);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            return System.currentTimeMillis() < state.blockedUntilMs;
        }
    }

    private void recordFailure(String ip) {
        if (!rateLimitLoopback && isLoopback(ip)) {
            return;
        }
        if (throttles.size() > MAX_TRACKED_IPS) {
            throttles.clear();
        }
        IpThrottle state = throttles.get(ip);
        if (state == null) {
            state = new IpThrottle();
            IpThrottle prev = throttles.putIfAbsent(ip, state);
            if (prev != null) {
                state = prev;
            }
        }
        synchronized (state) {
            state.failures++;
            if (state.failures >= RATE_LIMIT_THRESHOLD) {
                int exp = Math.min(state.failures - RATE_LIMIT_THRESHOLD, 5);
                long backoff = Math.min(RATE_LIMIT_BASE_BACKOFF_MS << exp, RATE_LIMIT_MAX_BACKOFF_MS);
                state.blockedUntilMs = System.currentTimeMillis() + backoff;
            }
        }
    }

    private void resetFailures(String ip) {
        throttles.remove(ip);
    }

    public static byte[] spkiSha256(X509Certificate cert) throws CertificateException {
        try {
            return MessageDigest.getInstance("SHA-256").digest(cert.getPublicKey().getEncoded());
        } catch (GeneralSecurityException e) {
            throw new CertificateException("SHA-256 unavailable", e);
        }
    }

    public static String toHex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; ++i) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }

    private static byte[] fromHex(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < out.length; ++i) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi == -1 || lo == -1) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (IOException e) {
            // ignore
        }
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            synchronized (stateLock) {
                accepting = false;
                drainReadyQueue();
            }
            closeQuietly(serverSocket);
            handshakePool.shutdownNow();
            synchronized (stateLock) {
                drainReadyQueue();
            }
            acceptThread.interrupt();
        }
    }
}
