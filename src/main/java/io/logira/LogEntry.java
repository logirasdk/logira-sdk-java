package io.logira;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public final class LogEntry {
    private final String             levelString;
    private final String             message;
    private final Map<String, Object> metadata;   // defensive copy, unmodifiable; null when absent
    private final String             environment;
    private final String             service;
    private final String             hostname;
    private final String             traceId;

    public LogEntry(String level, String message, Map<String, Object> metadata,
                    String environment, String service, String hostname, String traceId) {
        if (level == null || level.isBlank()) throw new IllegalArgumentException("level must not be null or blank");
        if (message == null) throw new NullPointerException("message must not be null");
        this.levelString = level;
        this.message     = message;
        // Defensive copy: caller mutations after construction must not affect stored metadata.
        this.metadata    = metadata == null
                ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        this.environment = environment;
        this.service     = service;
        this.hostname    = hostname;
        this.traceId     = traceId;
    }

    public String              getLevelString() { return levelString; }
    public String              getMessage()     { return message; }
    public Map<String, Object> getMetadata()    { return metadata; }
    public String              getEnvironment() { return environment; }
    public String              getService()     { return service; }
    public String              getHostname()    { return hostname; }
    public String              getTraceId()     { return traceId; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof LogEntry)) return false;
        LogEntry that = (LogEntry) o;
        return Objects.equals(levelString, that.levelString)
                && Objects.equals(message,     that.message)
                && Objects.equals(metadata,    that.metadata)
                && Objects.equals(environment, that.environment)
                && Objects.equals(service,     that.service)
                && Objects.equals(hostname,    that.hostname)
                && Objects.equals(traceId,     that.traceId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(levelString, message, metadata, environment, service, hostname, traceId);
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder("{");
        appendString(sb, "level",   levelString); sb.append(',');
        appendString(sb, "message", message);
        if (metadata    != null && !metadata.isEmpty())       { sb.append(','); appendMap(sb, "metadata",    metadata); }
        if (environment != null && !environment.isEmpty())    { sb.append(','); appendString(sb, "environment", environment); }
        if (service     != null && !service.isEmpty())        { sb.append(','); appendString(sb, "service",     service); }
        if (hostname    != null && !hostname.isEmpty())       { sb.append(','); appendString(sb, "hostname",    hostname); }
        if (traceId     != null && !traceId.isEmpty())        { sb.append(','); appendString(sb, "trace_id",    traceId); }
        sb.append('}');
        return sb.toString();
    }

    private static void appendString(StringBuilder sb, String key, String value) {
        sb.append('"').append(escapeJson(key)).append("\":\"").append(escapeJson(value)).append('"');
    }

    private static final int MAX_DEPTH        = 10;
    // Matches the largest plan's max_metadata_bytes (65 536 bytes, UTF-8). Truncating here
    // avoids building a multi-MB StringBuilder only to receive a permanent 4xx.
    static final int MAX_STRING_BYTES   = 65_536;
    // Cap the number of entries serialised from any single map object. Without this, a metadata
    // map with tens of thousands of keys can produce a multi-MB request body that the server
    // will reject with a permanent 4xx (and log a confusing "batch discarded" warning).
    static final int MAX_METADATA_ENTRIES = 300;

    private static void appendMap(StringBuilder sb, String key, Map<String, Object> map) {
        sb.append('"').append(escapeJson(key)).append("\":");
        appendMapObject(sb, map, 0);
    }

    private static void appendMapObject(StringBuilder sb, Map<?, ?> map, int depth) {
        if (depth > MAX_DEPTH) {
            sb.append("\"[max depth exceeded]\"");
            return;
        }
        sb.append('{');
        boolean first = true;
        int count = 0;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (e.getKey() == null) continue;   // skip null keys — they cannot be valid JSON keys
            String keyStr = e.getKey().toString();
            if (keyStr.isBlank()) continue;     // skip blank keys — they produce unintended JSON
            if (count >= MAX_METADATA_ENTRIES) break;  // prevent multi-MB payloads
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(escapeJson(keyStr)).append("\":");
            appendValue(sb, e.getValue(), depth + 1);
            count++;
        }
        sb.append('}');
    }

    private static void appendValue(StringBuilder sb, Object value, int depth) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Double && !Double.isFinite((Double) value)) {
            sb.append("null");  // NaN / Infinity are not valid JSON — coerce to null
        } else if (value instanceof Float && !Float.isFinite((Float) value)) {
            sb.append("null");  // NaN / Infinity are not valid JSON — coerce to null
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append(value);
        } else if (value instanceof Map) {
            appendMapObject(sb, (Map<?, ?>) value, depth);
        } else if (value instanceof Iterable) {
            appendIterable(sb, (Iterable<?>) value, depth);
        } else {
            sb.append('"').append(escapeJson(value.toString())).append('"');
        }
    }

    // Accepts any Iterable — List, Set, Queue, Deque, etc. — and serializes it as a JSON array.
    // Using enhanced for-loop avoids the O(n²) behaviour of index-based access on linked lists.
    private static void appendIterable(StringBuilder sb, Iterable<?> iterable, int depth) {
        if (depth > MAX_DEPTH) {
            sb.append("\"[max depth exceeded]\"");
            return;
        }
        sb.append('[');
        boolean first = true;
        for (Object item : iterable) {
            if (!first) sb.append(',');
            first = false;
            appendValue(sb, item, depth + 1);
        }
        sb.append(']');
    }

    private static String escapeJson(String s) {
        if (s == null) throw new IllegalArgumentException("escapeJson: input must not be null");
        // Truncate oversized strings before escaping. The limit is in UTF-8 bytes to match the
        // server's max_metadata_bytes plan limit. We must NOT cut on a char-count basis because:
        //   • a char-count cut can split a surrogate pair (supplementary codepoints use two chars),
        //     leaving an orphaned high surrogate that produces invalid UTF-8 on the wire.
        //   • 1 Java char can encode to 1–3 UTF-8 bytes, so char count ≠ byte count.
        // Strategy: encode to bytes, walk back from the cut point past any UTF-8 continuation
        // bytes (10xxxxxx), then decode the safe prefix back to a String.
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_STRING_BYTES) {
            // Walk back while the last *kept* byte (bytes[cut-1]) is a UTF-8 continuation byte
            // (10xxxxxx = 0x80–0xBF). We must inspect the last kept byte, not the first dropped
            // byte (bytes[cut]), to guarantee the kept prefix ends on a sequence boundary.
            int cut = MAX_STRING_BYTES;
            while (cut > 0 && (bytes[cut - 1] & 0xC0) == 0x80) cut--;
            // After backing past continuation bytes, bytes[cut-1] could still be a lead byte
            // (11xxxxxx — 0xC0..0xFF) whose continuation bytes are all past the cut point.
            // Decoding such an orphaned lead byte produces U+FFFD. Discard it too.
            if (cut > 0 && (bytes[cut - 1] & 0xC0) == 0xC0) cut--;
            s = new String(bytes, 0, cut, StandardCharsets.UTF_8) + "\u2026";
        }
        int len = s.length();
        StringBuilder out = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n");  break;
                case '\r': out.append("\\r");  break;
                case '\t': out.append("\\t");  break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }
}
