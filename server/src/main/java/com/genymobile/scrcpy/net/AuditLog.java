package com.genymobile.scrcpy.net;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded, persistent security audit log for the TLS daemon.
 *
 * <p>No Android dependency so it can be unit-tested on a plain JVM.</p>
 */
public final class AuditLog {

    public static final String TYPE_SESSION_START = "SESSION_START";
    public static final String TYPE_SESSION_END = "SESSION_END";
    public static final String TYPE_SESSION_KILLED = "SESSION_KILLED";
    public static final String TYPE_REJECTED_UNPAIRED = "REJECTED_UNPAIRED";
    public static final String TYPE_REJECTED_DISARMED = "REJECTED_DISARMED";
    public static final String TYPE_REJECTED_RATE_LIMIT = "REJECTED_RATE_LIMIT";
    public static final String TYPE_REJECTED_HANDSHAKE = "REJECTED_HANDSHAKE";
    public static final String TYPE_REJECTED_ROLE = "REJECTED_ROLE";
    public static final String TYPE_ARMED = "ARMED";
    public static final String TYPE_DISARMED = "DISARMED";
    public static final String TYPE_CLIENT_REVOKED = "CLIENT_REVOKED";
    public static final String TYPE_CLIENT_PAIRED = "CLIENT_PAIRED";
    public static final String TYPE_ADMIN_AUTH_FAILED = "ADMIN_AUTH_FAILED";

    private static final int DEFAULT_MAX_ENTRIES = 200;
    private static final int MAX_DETAIL_LEN = 160;
    private static final int MAX_FIELD_LEN = 64;

    public interface Listener {
        void onAuditEntry(Entry entry);
    }

    public static final class Entry {
        private final long id;
        private final long timestampMs;
        private final String type;
        private final String ip;
        private final String label;
        private final String fingerprintPrefix;
        private final String detail;

        public Entry(long id, long timestampMs, String type, String ip, String label, String fingerprintPrefix, String detail) {
            this.id = id;
            this.timestampMs = timestampMs;
            this.type = type;
            this.ip = ip;
            this.label = label;
            this.fingerprintPrefix = fingerprintPrefix;
            this.detail = detail;
        }

        public long getId() {
            return id;
        }

        public long getTimestampMs() {
            return timestampMs;
        }

        public String getType() {
            return type;
        }

        public String getIp() {
            return ip;
        }

        public String getLabel() {
            return label;
        }

        public String getFingerprintPrefix() {
            return fingerprintPrefix;
        }

        public String getDetail() {
            return detail;
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(192);
            sb.append("{\"id\":").append(id)
                    .append(",\"ts\":").append(timestampMs)
                    .append(",\"type\":\"").append(escapeJson(type)).append('"')
                    .append(",\"ip\":\"").append(escapeJson(ip)).append('"')
                    .append(",\"label\":\"").append(escapeJson(label)).append('"')
                    .append(",\"fp\":\"").append(escapeJson(fingerprintPrefix)).append('"')
                    .append(",\"detail\":\"").append(escapeJson(detail)).append("\"}");
            return sb.toString();
        }
    }

    private final File file;
    private final int maxEntries;
    private final Deque<Entry> entries = new ArrayDeque<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong nextId = new AtomicLong(1);
    private int fileLineCount;

    public AuditLog(File file) {
        this(file, DEFAULT_MAX_ENTRIES);
    }

    public AuditLog(File file, int maxEntries) {
        this.file = file;
        this.maxEntries = Math.max(1, maxEntries);
        if (file != null && file.isFile()) {
            loadFromFile();
        }
    }

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public Entry record(String type, String ip, String label, String fingerprint, String detail) {
        String safeType = sanitize(type, MAX_FIELD_LEN);
        String safeIp = sanitize(ip, MAX_FIELD_LEN);
        String safeLabel = sanitize(label, MAX_FIELD_LEN);
        String fpPrefix = abbreviateFingerprint(fingerprint);
        String safeDetail = sanitize(detail, MAX_DETAIL_LEN);

        Entry entry = new Entry(nextId.getAndIncrement(), System.currentTimeMillis(), safeType, safeIp, safeLabel, fpPrefix, safeDetail);
        synchronized (this) {
            while (entries.size() >= maxEntries) {
                entries.removeFirst();
            }
            entries.addLast(entry);
            persistLocked(entry);
        }

        for (Listener listener : listeners) {
            try {
                listener.onAuditEntry(entry);
            } catch (RuntimeException ignored) {
                // listener errors must never break daemon logging
            }
        }
        return entry;
    }

    public synchronized List<Entry> getRecent(int limit) {
        int count = limit <= 0 ? entries.size() : Math.min(limit, entries.size());
        List<Entry> all = new ArrayList<>(entries);
        List<Entry> result = new ArrayList<>(count);
        for (int i = all.size() - 1; i >= all.size() - count; --i) {
            result.add(all.get(i));
        }
        return result;
    }

    private void persistLocked(Entry entry) {
        if (file == null) {
            return;
        }
        try {
            if (fileLineCount >= maxEntries * 2) {
                rewriteFileLocked();
                return;
            }
            try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8))) {
                bw.write(entry.toJson());
                bw.newLine();
                fileLineCount++;
            }
            restrictPermissions(file);
        } catch (IOException ignored) {
            // best-effort persistence
        }
    }

    private void rewriteFileLocked() throws IOException {
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp, false), StandardCharsets.UTF_8))) {
            for (Entry e : entries) {
                bw.write(e.toJson());
                bw.newLine();
            }
        }
        restrictPermissions(tmp);
        if (!tmp.renameTo(file)) {
            // fallback overwrite in place
            try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file, false), StandardCharsets.UTF_8))) {
                for (Entry e : entries) {
                    bw.write(e.toJson());
                    bw.newLine();
                }
            }
            restrictPermissions(file);
            tmp.delete();
        }
        fileLineCount = entries.size();
    }

    private static void restrictPermissions(File target) {
        target.setReadable(false, false);
        target.setReadable(true, true);
        target.setWritable(false, false);
        target.setWritable(true, true);
    }

    private void loadFromFile() {
        long maxSeenId = 0;
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = br.readLine()) != null) {
                Entry parsed = parseLine(line.trim());
                if (parsed != null) {
                    while (entries.size() >= maxEntries) {
                        entries.removeFirst();
                    }
                    entries.addLast(parsed);
                    if (parsed.id > maxSeenId) {
                        maxSeenId = parsed.id;
                    }
                    fileLineCount++;
                }
            }
        } catch (IOException ignored) {
            // start fresh if unreadable
        }
        nextId.set(maxSeenId + 1);
    }

    static Entry parseLine(String json) {
        if (json == null || !json.startsWith("{") || !json.endsWith("}")) {
            return null;
        }
        Long id = extractLong(json, "id");
        Long ts = extractLong(json, "ts");
        String type = extractString(json, "type");
        if (id == null || ts == null || type == null || type.isEmpty()) {
            return null;
        }
        String ip = extractString(json, "ip");
        String label = extractString(json, "label");
        String fp = extractString(json, "fp");
        String detail = extractString(json, "detail");
        return new Entry(id, ts, type, ip != null ? ip : "", label != null ? label : "", fp != null ? fp : "", detail != null ? detail : "");
    }

    private static Long extractLong(String json, String key) {
        String needle = "\"" + key + "\":";
        int idx = json.indexOf(needle);
        if (idx < 0) {
            return null;
        }
        int start = idx + needle.length();
        int end = start;
        while (end < json.length() && (Character.isDigit(json.charAt(end)) || (end == start && json.charAt(end) == '-'))) {
            end++;
        }
        if (end == start) {
            return null;
        }
        try {
            return Long.parseLong(json.substring(start, end));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String extractString(String json, String key) {
        String needle = "\"" + key + "\":\"";
        int idx = json.indexOf(needle);
        if (idx < 0) {
            return null;
        }
        int i = idx + needle.length();
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\' && i < json.length()) {
                char esc = json.charAt(i++);
                switch (esc) {
                    case '"':
                    case '\\':
                    case '/':
                        sb.append(esc);
                        break;
                    case 'n':
                        sb.append('\n');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    default:
                        sb.append(esc);
                        break;
                }
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    public static String abbreviateFingerprint(String fp) {
        if (fp == null || fp.isEmpty()) {
            return "";
        }
        String clean = fp.replace(":", "").trim();
        return clean.length() > 16 ? clean.substring(0, 16) : clean;
    }

    public static String sanitize(String s, int maxLen) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(s.length(), maxLen));
        for (int i = 0; i < s.length() && sb.length() < maxLen; ++i) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            } else if (c == '\n' || c == '\r' || c == '\t') {
                sb.append(' ');
            }
        }
        return sb.toString().trim();
    }

    public static String escapeJson(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); ++i) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }
}
