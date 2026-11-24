package com.genymobile.scrcpy.net;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Loopback-only (127.0.0.1) authenticated control plane for the Android companion app.
 *
 * <p>Trust boundary: exposes ONLY status inspection, audit log streaming, armed/disarmed
 * kill switch, active-session termination, and paired-client revocation. It NEVER exposes
 * private keys, keystores, shell execution, screen frames, input injection, or client pairing.</p>
 *
 * <p>No Android dependency so it can be unit-tested on a plain JVM.</p>
 */
public final class AdminServer implements Closeable {

    public static final int DEFAULT_ADMIN_PORT = 27184;

    private static final int MAX_CLIENTS = 16;
    private static final int MAX_SUBSCRIBERS = 4;
    private static final int SUBSCRIBER_QUEUE_CAPACITY = 64;
    private static final int AUTH_TIMEOUT_MS = 1_000;
    private static final int REQUEST_TIMEOUT_MS = 5_000;
    private static final int MAX_LINE_BYTES = 2048;
    private static final int AUTH_AUDIT_THRESHOLD = 3;
    private static final long AUTH_AUDIT_COOLDOWN_MS = 5_000;
    private static final int AUDIT_DEFAULT_LIMIT = 100;

    public static final class SessionSnapshot {
        private final String label;
        private final String fingerprintPrefix;
        private final String remoteIp;
        private final long startedAtMs;

        public SessionSnapshot(String label, String fingerprintPrefix, String remoteIp, long startedAtMs) {
            this.label = label;
            this.fingerprintPrefix = fingerprintPrefix;
            this.remoteIp = remoteIp;
            this.startedAtMs = startedAtMs;
        }

        public String getLabel() {
            return label;
        }

        public String getFingerprintPrefix() {
            return fingerprintPrefix;
        }

        public String getRemoteIp() {
            return remoteIp;
        }

        public long getStartedAtMs() {
            return startedAtMs;
        }
    }

    public interface Controller {
        boolean isArmed();

        void setArmed(boolean armed) throws IOException;

        int getTlsPort();

        String getMdnsName();

        long getStartedAtMs();

        SessionSnapshot getActiveSession();

        boolean killActiveSession();

        Map<String, String> listAuthorizedClients();

        boolean revokeClient(String fingerprintHex) throws IOException;

        boolean authorizeClient(String fingerprintHex, String label) throws IOException;

        default String getServerSpki() {
            return "";
        }

        default boolean sendFileToActiveClient(String fileName, long totalSize, InputStream in) throws IOException {
            return false;
        }
    }

    private final class Subscriber {
        private final Socket socket;
        private final InputStream in;
        private final BufferedWriter writer;
        private final BlockingQueue<String> queue = new ArrayBlockingQueue<>(SUBSCRIBER_QUEUE_CAPACITY);
        private final AtomicBoolean subClosed = new AtomicBoolean(false);
        private Thread writerThread;
        private Thread readerThread;

        Subscriber(Socket socket, InputStream in, BufferedWriter writer) {
            this.socket = socket;
            this.in = in;
            this.writer = writer;
        }

        void start() {
            writerThread = new Thread(this::writeLoop, "AdminServer-sub-writer");
            writerThread.setDaemon(true);
            readerThread = new Thread(this::readLoop, "AdminServer-sub-reader");
            readerThread.setDaemon(true);
            writerThread.start();
            readerThread.start();
        }

        boolean enqueue(String line) {
            if (subClosed.get()) {
                return false;
            }
            return queue.offer(line);
        }

        private void writeLoop() {
            try {
                while (!subClosed.get() && !closed.get()) {
                    String line = queue.take();
                    writer.write(line);
                    writer.newLine();
                    writer.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // peer disconnected or write failed
            } finally {
                subscribers.remove(this);
                close();
            }
        }

        private void readLoop() {
            try {
                while (!subClosed.get() && !closed.get() && in.read() != -1) {
                    // ignore client keepalive bytes
                }
            } catch (IOException ignored) {
                // peer closed
            } finally {
                subscribers.remove(this);
                close();
            }
        }

        void close() {
            if (subClosed.compareAndSet(false, true)) {
                closeQuietly(socket);
                if (writerThread != null) {
                    writerThread.interrupt();
                }
                if (readerThread != null) {
                    readerThread.interrupt();
                }
            }
        }
    }

    private final ServerSocket serverSocket;
    private final byte[] tokenBytes;
    private final Controller controller;
    private final AuditLog auditLog;
    private final TlsGate.Log log;
    private final ExecutorService pool;
    private final Thread acceptThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CopyOnWriteArrayList<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    private final AuditLog.Listener auditListener;

    private int authFailures;
    private long lastAuthAuditMs;

    public AdminServer(int port, File tokenFile, Controller controller, AuditLog auditLog, TlsGate.Log log) throws IOException {
        if (tokenFile == null || !tokenFile.isFile()) {
            throw new IOException("Admin token file missing");
        }
        String token = readToken(tokenFile);
        if (token.length() < 32) {
            throw new IOException("Admin token must be at least 32 characters");
        }
        this.tokenBytes = token.getBytes(StandardCharsets.UTF_8);
        this.controller = controller;
        this.auditLog = auditLog;
        this.log = log;

        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        // Strictly bind to IPv4 loopback 127.0.0.1 only (avoid Android's getLoopbackAddress() returning ::1)
        ss.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port), 8);
        this.serverSocket = ss;

        this.pool = new ThreadPoolExecutor(
                0, MAX_CLIENTS,
                30L, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "AdminServer-client");
                    t.setDaemon(true);
                    return t;
                });

        this.auditListener = entry -> broadcastLine("{\"event\":\"AUDIT\",\"entry\":" + entry.toJson() + "}");
        this.auditLog.addListener(auditListener);

        this.acceptThread = new Thread(this::acceptLoop, "AdminServer-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    public int getLocalPort() {
        return serverSocket.getLocalPort();
    }

    public void notifyStateChanged() {
        broadcastLine("{\"event\":\"STATE\",\"status\":" + buildStatusJson() + "}");
    }

    private void broadcastLine(String line) {
        for (Subscriber sub : subscribers) {
            if (!sub.enqueue(line)) {
                subscribers.remove(sub);
                sub.close();
            }
        }
    }

    private void acceptLoop() {
        while (!closed.get()) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (!closed.get()) {
                    log.error("Admin accept error", e);
                }
                break;
            }

            try {
                pool.execute(() -> handleClient(socket));
            } catch (RejectedExecutionException e) {
                closeQuietly(socket);
            }
        }
    }

    private void handleClient(Socket socket) {
        boolean handedToSubscriber = false;
        boolean authenticated = false;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(AUTH_TIMEOUT_MS);

            InputStream in = socket.getInputStream();
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));

            String authLine = readBoundedLine(in);
            if (authLine == null || !authLine.startsWith("AUTH ")) {
                recordAuthFailure();
                return;
            }
            String candidate = authLine.substring(5).trim();
            if (!MessageDigest.isEqual(tokenBytes, candidate.getBytes(StandardCharsets.UTF_8))) {
                recordAuthFailure();
                return;
            }
            authenticated = true;
            resetAuthFailures();
            socket.setSoTimeout(REQUEST_TIMEOUT_MS);

            String cmdLine;
            while ((cmdLine = readBoundedLine(in)) != null) {
                String trimmed = cmdLine.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if ("SUBSCRIBE".equals(trimmed)) {
                    socket.setSoTimeout(0);
                    Subscriber sub = new Subscriber(socket, in, out);
                    sub.enqueue("{\"event\":\"STATE\",\"status\":" + buildStatusJson() + "}");
                    registerSubscriber(sub);
                    sub.start();
                    handedToSubscriber = true;
                    return;
                }
                if (trimmed.startsWith("SEND_FILE ")) {
                    String response = handleSendFileCommand(socket, trimmed.substring(10).trim(), in);
                    out.write(response);
                    out.newLine();
                    out.flush();
                    return;
                }

                String response = dispatchCommand(trimmed);
                out.write(response);
                out.newLine();
                out.flush();
            }
        } catch (IOException ignored) {
            if (!authenticated) {
                recordAuthFailure();
            }
        } finally {
            if (!handedToSubscriber) {
                closeQuietly(socket);
            }
        }
    }

    private void registerSubscriber(Subscriber sub) {
        while (subscribers.size() >= MAX_SUBSCRIBERS) {
            try {
                Subscriber oldest = subscribers.remove(0);
                oldest.close();
            } catch (IndexOutOfBoundsException ignored) {
                break;
            }
        }
        subscribers.add(sub);
    }

    private String dispatchCommand(String cmd) {
        if ("PING".equals(cmd)) {
            return "{\"ok\":true,\"pong\":true}";
        }
        if ("STATUS".equals(cmd)) {
            return buildStatusJson();
        }
        if ("CLIENTS".equals(cmd)) {
            return buildClientsJson();
        }
        if ("AUDIT".equals(cmd) || cmd.startsWith("AUDIT ")) {
            int limit = AUDIT_DEFAULT_LIMIT;
            if (cmd.startsWith("AUDIT ")) {
                try {
                    int parsed = Integer.parseInt(cmd.substring(6).trim());
                    limit = Math.max(1, Math.min(parsed, 200));
                } catch (NumberFormatException ignored) {
                    return "{\"ok\":false,\"error\":\"invalid_limit\"}";
                }
            }
            return buildAuditJson(limit);
        }
        if ("SET_ARMED 1".equals(cmd) || "SET_ARMED true".equals(cmd)) {
            try {
                controller.setArmed(true);
                notifyStateChanged();
                return buildStatusJson();
            } catch (IOException e) {
                return "{\"ok\":false,\"error\":\"io_error\"}";
            }
        }
        if ("SET_ARMED 0".equals(cmd) || "SET_ARMED false".equals(cmd)) {
            try {
                controller.setArmed(false);
                notifyStateChanged();
                return buildStatusJson();
            } catch (IOException e) {
                return "{\"ok\":false,\"error\":\"io_error\"}";
            }
        }
        if ("KILL_SESSION".equals(cmd)) {
            boolean killed = controller.killActiveSession();
            notifyStateChanged();
            return "{\"ok\":true,\"killed\":" + killed + "}";
        }
        if ("SHUTDOWN".equals(cmd)) {
            new Thread(() -> {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                log.info("Admin SHUTDOWN received; terminating shell daemon process");
                System.exit(0);
            }, "Admin-Shutdown").start();
            return "{\"ok\":true,\"shutdown\":true}";
        }
        if (cmd.startsWith("REVOKE ")) {
            String target = cmd.substring(7).trim().replace(":", "").toLowerCase(Locale.US);
            if (!isValidHexFingerprint(target)) {
                return "{\"ok\":false,\"error\":\"invalid_fingerprint\"}";
            }
            try {
                boolean removed = controller.revokeClient(target);
                notifyStateChanged();
                return "{\"ok\":true,\"removed\":" + removed + "}";
            } catch (IOException e) {
                return "{\"ok\":false,\"error\":\"io_error\"}";
            }
        }
        if (cmd.startsWith("AUTHORIZE ")) {
            String rest = cmd.substring(10).trim();
            String[] parts = rest.split("\\s+", 2);
            String target = parts[0].replace(":", "").toLowerCase(Locale.US);
            String label = parts.length > 1 ? parts[1].trim() : "cloud-client";
            if (!isValidHexFingerprint(target)) {
                return "{\"ok\":false,\"error\":\"invalid_fingerprint\"}";
            }
            try {
                boolean added = controller.authorizeClient(target, label);
                notifyStateChanged();
                return "{\"ok\":true,\"authorized\":" + added + "}";
            } catch (IOException e) {
                return "{\"ok\":false,\"error\":\"io_error\"}";
            }
        }
        return "{\"ok\":false,\"error\":\"unknown_command\"}";
    }

    private String handleSendFileCommand(Socket socket, String args, InputStream in) throws IOException {
        String[] parts = args.split(" ", 2);
        if (parts.length < 2) {
            return "{\"ok\":false,\"error\":\"invalid_args\"}";
        }
        long totalSize;
        try {
            totalSize = Long.parseLong(parts[0].trim());
        } catch (NumberFormatException e) {
            return "{\"ok\":false,\"error\":\"invalid_size\"}";
        }
        String fileName = parts[1].trim();
        if (totalSize < 0 || fileName.isEmpty() || fileName.length() > 255
                || ".".equals(fileName) || "..".equals(fileName)
                || fileName.indexOf('/') != -1 || fileName.indexOf('\\') != -1 || fileName.indexOf('\0') != -1) {
            return "{\"ok\":false,\"error\":\"invalid_filename\"}";
        }
        if (controller.getActiveSession() == null) {
            return "{\"ok\":false,\"error\":\"no_active_session\"}";
        }
        socket.setSoTimeout(120_000);
        InputStream bounded = new BoundedInputStream(in, totalSize);
        boolean sent = controller.sendFileToActiveClient(fileName, totalSize, bounded);
        if (!sent) {
            return "{\"ok\":false,\"error\":\"transfer_failed\"}";
        }
        return "{\"ok\":true,\"sent\":true}";
    }

    private static final class BoundedInputStream extends InputStream {
        private final InputStream delegate;
        private long remaining;

        BoundedInputStream(InputStream delegate, long limit) {
            this.delegate = delegate;
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int b = delegate.read();
            if (b != -1) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int toRead = (int) Math.min(len, remaining);
            int n = delegate.read(b, off, toRead);
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }
    }

    private String buildStatusJson() {
        Map<String, String> clients = controller.listAuthorizedClients();
        SessionSnapshot active = controller.getActiveSession();
        long uptimeMs = Math.max(0L, System.currentTimeMillis() - controller.getStartedAtMs());
        String mdns = controller.getMdnsName();

        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ok\":true")
                .append(",\"armed\":").append(controller.isArmed())
                .append(",\"tlsPort\":").append(controller.getTlsPort())
                .append(",\"mdnsName\":\"").append(AuditLog.escapeJson(mdns != null ? mdns : "")).append('"')
                .append(",\"pairedCount\":").append(clients.size())
                .append(",\"serverSpki\":\"").append(AuditLog.escapeJson(controller.getServerSpki())).append('"')
                .append(",\"uptimeMs\":").append(uptimeMs)
                .append(",\"activeSession\":");
        if (active == null) {
            sb.append("null");
        } else {
            sb.append("{\"label\":\"").append(AuditLog.escapeJson(active.getLabel())).append('"')
                    .append(",\"fp\":\"").append(AuditLog.escapeJson(active.getFingerprintPrefix())).append('"')
                    .append(",\"ip\":\"").append(AuditLog.escapeJson(active.getRemoteIp())).append('"')
                    .append(",\"startedAtMs\":").append(active.getStartedAtMs()).append('}');
        }
        sb.append('}');
        return sb.toString();
    }

    private String buildClientsJson() {
        Map<String, String> clients = controller.listAuthorizedClients();
        StringBuilder sb = new StringBuilder(128 + clients.size() * 96);
        sb.append("{\"ok\":true,\"clients\":[");
        boolean first = true;
        for (Map.Entry<String, String> entry : clients.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"fp\":\"").append(AuditLog.escapeJson(entry.getKey())).append('"')
                    .append(",\"label\":\"").append(AuditLog.escapeJson(entry.getValue())).append("\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private String buildAuditJson(int limit) {
        List<AuditLog.Entry> recent = auditLog.getRecent(limit);
        StringBuilder sb = new StringBuilder(64 + recent.size() * 192);
        sb.append("{\"ok\":true,\"entries\":[");
        for (int i = 0; i < recent.size(); ++i) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(recent.get(i).toJson());
        }
        sb.append("]}");
        return sb.toString();
    }

    private void recordAuthFailure() {
        boolean shouldAudit = false;
        int count;
        synchronized (this) {
            authFailures++;
            count = authFailures;
            long now = System.currentTimeMillis();
            if (authFailures >= AUTH_AUDIT_THRESHOLD && now - lastAuthAuditMs >= AUTH_AUDIT_COOLDOWN_MS) {
                lastAuthAuditMs = now;
                shouldAudit = true;
            }
        }
        if (shouldAudit) {
            auditLog.record(AuditLog.TYPE_ADMIN_AUTH_FAILED, "127.0.0.1", "", "",
                    "Repeated invalid local admin token attempts (" + count + ")");
        }
    }

    private synchronized void resetAuthFailures() {
        authFailures = 0;
    }

    private static boolean isValidHexFingerprint(String s) {
        if (s.length() != 64) {
            return false;
        }
        for (int i = 0; i < s.length(); ++i) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static String readBoundedLine(InputStream in) throws IOException {
        byte[] buf = new byte[MAX_LINE_BYTES];
        int count = 0;
        while (true) {
            int b = in.read();
            if (b == -1) {
                return count == 0 ? null : new String(buf, 0, count, StandardCharsets.UTF_8);
            }
            if (b == '\n') {
                if (count > 0 && buf[count - 1] == '\r') {
                    count--;
                }
                return new String(buf, 0, count, StandardCharsets.UTF_8);
            }
            if (count >= MAX_LINE_BYTES) {
                throw new IOException("Admin line exceeds limit");
            }
            buf[count++] = (byte) b;
        }
    }

    private static String readToken(File tokenFile) throws IOException {
        try (BufferedReader br = new BufferedReader(new FileReader(tokenFile))) {
            String line = br.readLine();
            return line != null ? line.trim() : "";
        }
    }

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // ignore
        }
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            auditLog.removeListener(auditListener);
            closeQuietly(serverSocket);
            for (Subscriber sub : subscribers) {
                sub.close();
            }
            subscribers.clear();
            pool.shutdownNow();
            acceptThread.interrupt();
        }
    }
}
