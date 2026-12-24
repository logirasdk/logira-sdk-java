package io.logira;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class LoggerTest {

    /** Subclass that captures batches instead of making real HTTP calls. */
    static class CapturingLogger extends LogiraLogger {
        final List<List<LogEntry>> sent = new CopyOnWriteArrayList<>();
        volatile boolean failNext      = false;
        volatile boolean failPermanent = false;

        CapturingLogger(LoggerConfig config) { super(config); }

        @Override
        void sendBatch(List<LogEntry> batch) throws PermanentApiException {
            if (failPermanent) {
                failPermanent = false;
                throw new PermanentApiException("HTTP 400: bad request");
            }
            if (failNext) {
                failNext = false;
                throw new RuntimeException("simulated network error");
            }
            sent.add(new ArrayList<>(batch));
        }
    }

    private static LoggerConfig testConfig() {
        return LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .endpoint("http://localhost:0")   // port 0 = nothing listening; fails fast if real HTTP is attempted
                .batchSize(5)
                .flushIntervalMs(60_000L)
                .service("test-service")
                .environment("test")
                .build();
    }

    @Test
    void batchFlushesWhenSizeReached() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        for (int i = 0; i < 5; i++) logger.info("msg " + i);
        assertEquals(1, logger.sent.size());
        assertEquals(5, logger.sent.get(0).size());
        assertEquals(0, logger.queueSize(), "queue must be empty after auto-flush");
        logger.close();
    }

    @Test
    void manualFlushSendsPendingLogs() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.info("hello");
        logger.warn("world");
        logger.flush();
        assertEquals(1, logger.sent.size());
        assertEquals(2, logger.sent.get(0).size());
        logger.close();
    }

    @Test
    void failedBatchIsRequeued() {
        // Requires batchSize > 1 so the single enqueue does not auto-flush before the
        // manual flush() call below. testConfig() uses batchSize = 5.
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.failNext = true;
        logger.info("important");
        logger.flush();
        assertEquals(0, logger.sent.size(), "failed batch must not be counted as sent");
        // second flush must succeed and deliver the requeued entry
        logger.flush();
        assertEquals(1, logger.sent.size());
        assertEquals(1, logger.sent.get(0).size());
        logger.close();
    }

    @Test
    void concurrentFlushDoesNotDuplicateEntries() throws InterruptedException {
        CapturingLogger logger = new CapturingLogger(testConfig());
        for (int i = 0; i < 4; i++) logger.info("msg " + i);

        Thread t1 = new Thread(logger::flush);
        Thread t2 = new Thread(logger::flush);
        t1.start(); t2.start();
        t1.join(); t2.join();

        int totalSent = logger.sent.stream().mapToInt(List::size).sum();
        assertEquals(4, totalSent, "entries must not be duplicated across concurrent flushes");
        logger.close();
    }

    @Test
    void flushOnEmptyQueueIsNoOp() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.flush();
        logger.flush();
        assertEquals(0, logger.sent.size());
        logger.close();
    }

    @Test
    void logLevelMethodsSetCorrectLevel() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.info("i");
        logger.warn("w");
        logger.error("e");
        logger.debug("d");
        logger.custom("trace", "t");
        logger.flush();
        List<LogEntry> batch = logger.sent.get(0);
        assertEquals("info",  batch.get(0).getLevelString());
        assertEquals("warn",  batch.get(1).getLevelString());
        assertEquals("error", batch.get(2).getLevelString());
        assertEquals("debug", batch.get(3).getLevelString());
        assertEquals("trace", batch.get(4).getLevelString());
        logger.close();
    }

    @Test
    void metadataAndTraceIdArePropagated() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        Map<String, Object> meta = Map.of("key", "value", "count", 42);
        logger.info("msg", meta, "trace-abc");
        logger.flush();
        LogEntry entry = logger.sent.get(0).get(0);
        assertEquals(meta, entry.getMetadata());
        assertEquals("trace-abc", entry.getTraceId());
        logger.close();
    }

    @Test
    void serviceAndEnvironmentAreSetFromConfig() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.info("msg");
        logger.flush();
        LogEntry entry = logger.sent.get(0).get(0);
        assertEquals("test-service", entry.getService());
        assertEquals("test",         entry.getEnvironment());
        assertNotNull(entry.getHostname());
        assertFalse(entry.getHostname().isEmpty(), "hostname must be non-empty");
        logger.close();
    }

    // --- LogEntry.toJson() ---

    @Test
    void toJsonProducesValidStructure() {
        LogEntry entry = new LogEntry("info", "hello", Map.of("x", 1),
                "production", "svc", "host1", "t1");
        String json = entry.toJson();
        assertTrue(json.contains("\"level\":\"info\""));
        assertTrue(json.contains("\"message\":\"hello\""));
        assertTrue(json.contains("\"environment\":\"production\""));
        assertTrue(json.contains("\"service\":\"svc\""));
        assertTrue(json.contains("\"hostname\":\"host1\""));
        assertTrue(json.contains("\"trace_id\":\"t1\""));
        assertTrue(json.contains("\"metadata\":{"));
        assertTrue(json.contains("\"x\":1"));
    }

    @Test
    void toJsonHandlesNestedMap() {
        Map<String, Object> meta = Map.of("db", Map.of("host", "pg", "port", 5432));
        LogEntry entry = new LogEntry("info", "nested", meta, null, null, null, null);
        String json = entry.toJson();
        assertFalse(json.contains("\"\":"), "nested map must not produce an empty key prefix");
        assertTrue(json.contains("\"db\":{"));
        assertTrue(json.contains("\"host\":\"pg\""));
        assertTrue(json.contains("\"port\":5432"));
    }

    @Test
    void toJsonHandlesList() {
        Map<String, Object> meta = Map.of("tags", List.of("a", "b", "c"));
        LogEntry entry = new LogEntry("info", "list-meta", meta, null, null, null, null);
        String json = entry.toJson();
        assertTrue(json.contains("[\"a\",\"b\",\"c\"]"),
                "List metadata value must serialize as a JSON array, got: " + json);
    }

    @Test
    void toJsonEscapesControlChars() {
        LogEntry entry = new LogEntry("info", "line\u0001feed\u001Bend", null, null, null, null, null);
        String json = entry.toJson();
        assertFalse(json.contains("\u0001"), "U+0001 must be escaped");
        assertFalse(json.contains("\u001B"), "ESC must be escaped");
        assertTrue(json.contains("\\u0001"));
        assertTrue(json.contains("\\u001b"));
    }

    @Test
    void toJsonEscapesQuotesAndBackslashes() {
        LogEntry entry = new LogEntry("info", "say \"hello\\world\"", null, null, null, null, null);
        String json = entry.toJson();
        assertTrue(json.contains("\\\"hello\\\\world\\\""));
    }

    @Test
    void toJsonOmitsNullOptionalFields() {
        LogEntry entry = new LogEntry("info", "bare", null, null, null, null, null);
        String json = entry.toJson();
        assertFalse(json.contains("metadata"));
        assertFalse(json.contains("environment"));
        assertFalse(json.contains("service"));
        assertFalse(json.contains("hostname"));
        assertFalse(json.contains("trace_id"));
    }

    // --- LoggerConfig validation ---

    @Test
    void configRejectsNullApiKey() {
        assertThrows(IllegalArgumentException.class, () -> LoggerConfig.builder(null));
    }

    @Test
    void configRejectsBlankApiKey() {
        assertThrows(IllegalArgumentException.class, () -> LoggerConfig.builder("   "));
    }

    @Test
    void configRejectsZeroBatchSize() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64)).batchSize(0).build());
    }

    @Test
    void configRejectsNegativeBatchSize() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64)).batchSize(-1).build());
    }

    @Test
    void configRejectsTooShortFlushInterval() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64)).flushIntervalMs(50).build());
    }

    @Test
    void configDefaultEndpointIsHttps() {
        LoggerConfig cfg = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64)).build();
        assertTrue(cfg.getEndpoint().startsWith("https://"),
                "default endpoint must use HTTPS, was: " + cfg.getEndpoint());
    }

    @Test
    void configEnvironmentFromBuilder() {
        LoggerConfig cfg = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .environment("staging")
                .build();
        assertEquals("staging", cfg.getEnvironment());
    }

    // --- Input validation ---

    @Test
    void customRejectsNullLevel() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        assertThrows(IllegalArgumentException.class, () -> logger.custom(null, "msg"));
        logger.close();
    }

    @Test
    void customRejectsBlankLevel() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        assertThrows(IllegalArgumentException.class, () -> logger.custom("  ", "msg"));
        logger.close();
    }

    @Test
    void infoRejectsNullMessage() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        assertThrows(NullPointerException.class, () -> logger.info(null));
        logger.close();
    }

    @Test
    void logEntryRejectsNullMessage() {
        assertThrows(NullPointerException.class,
                () -> new LogEntry("info", null, null, null, null, null, null));
    }

    // --- Permanent error handling ---

    @Test
    void permanentApiErrorDiscardsAndDoesNotRequeue() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.failPermanent = true;
        logger.info("bad entry");
        logger.flush();
        // batch was discarded, not requeued
        assertEquals(0, logger.sent.size());
        // queue must be empty — no infinite retry
        logger.info("good entry");
        logger.flush();
        assertEquals(1, logger.sent.size());
        assertEquals(1, logger.sent.get(0).size());
        logger.close();
    }

    @Test
    void transientErrorRequeuesForRetry() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.failNext = true;
        logger.info("retry me");
        logger.flush();
        assertEquals(0, logger.sent.size());
        logger.flush();
        assertEquals(1, logger.sent.size());
        logger.close();
    }

    // --- close() contract ---

    @Test
    void doubleCloseDoesNotThrow() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.info("x");
        logger.close();
        int sentAfterFirstClose = logger.sent.size();
        logger.close();  // second close must not send anything extra
        assertEquals(sentAfterFirstClose, logger.sent.size(), "second close must not trigger additional sends");
    }

    // --- endpoint validation ---

    @Test
    void configRejectsEndpointWithV1Suffix() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("https://api.logirasdk.com/v1")
                        .build());
    }

    @Test
    void configRejectsEndpointWithV1SuffixAndTrailingSlash() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("https://api.logirasdk.com/v1/")
                        .build());
    }

    // --- LogEntry level validation ---

    @Test
    void logEntryRejectsNullLevel() {
        assertThrows(IllegalArgumentException.class,
                () -> new LogEntry(null, "msg", null, null, null, null, null));
    }

    @Test
    void logEntryRejectsBlankLevel() {
        assertThrows(IllegalArgumentException.class,
                () -> new LogEntry("  ", "msg", null, null, null, null, null));
    }

    // --- batchSize-sized failed-batch retry ---

    @Test
    void fullBatchFailureRequeuesAndRetries() {
        CapturingLogger logger = new CapturingLogger(testConfig());  // batchSize = 5
        logger.failNext = true;
        // fill exactly one batch — the 5th enqueue auto-flushes, hits the transient error, requeues
        for (int i = 0; i < 5; i++) logger.info("msg " + i);
        assertEquals(0, logger.sent.size(), "auto-flush must have failed and requeued all 5 entries");
        // next flush must succeed and deliver all 5 requeued entries
        logger.flush();
        assertEquals(1, logger.sent.size());
        assertEquals(5, logger.sent.get(0).size());
        logger.close();
    }

    // --- custom() two-argument overload with metadata ---

    @Test
    void customTwoArgWithMetadataIsPropagated() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        Map<String, Object> meta = Map.of("region", "eu-west");
        logger.custom("audit", "user.login", meta);
        logger.flush();
        LogEntry entry = logger.sent.get(0).get(0);
        assertEquals("audit", entry.getLevelString());
        assertEquals("user.login", entry.getMessage());
        assertEquals(meta, entry.getMetadata());
        assertNull(entry.getTraceId());
        logger.close();
    }

    // --- closed guard ---

    @Test
    void enqueueAfterCloseDoesNotSend() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.close();
        // calls after close must not throw, but entries must never be delivered
        logger.info("ghost");
        logger.flush();
        assertEquals(0, logger.sent.size(), "no sends must occur after close()");
    }

    // --- negative maxQueueSize ---

    @Test
    void configRejectsNegativeMaxQueueSize() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .maxQueueSize(-1)
                        .build());
    }

    // --- custom() null message ---

    @Test
    void customRejectsNullMessage() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        assertThrows(NullPointerException.class, () -> logger.custom("trace", null));
        logger.close();
    }

    // --- null / blank endpoint ---

    @Test
    void configRejectsNullEndpoint() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint(null)
                        .build());
    }

    @Test
    void configRejectsBlankEndpoint() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("   ")
                        .build());
    }

    @Test
    void configRejectsEndpointWithPathComponent() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("http://localhost:3000/api")
                        .build());
    }

    @Test
    void configAcceptsEndpointWithTrailingSlashOnly() {
        // A trailing slash is stripped before the path check — must not be rejected
        assertDoesNotThrow(() ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("https://api.logirasdk.com/")
                        .build());
    }

    // --- NaN / Infinity in metadata ---

    @Test
    void toJsonCoercesNaNToNull() {
        Map<String, Object> meta = Map.of("score", Double.NaN);
        LogEntry entry = new LogEntry("info", "nan-test", meta, null, null, null, null);
        String json = entry.toJson();
        assertFalse(json.contains("NaN"), "NaN is not valid JSON — must be coerced to null");
        assertTrue(json.contains("\"score\":null"));
    }

    @Test
    void toJsonCoercesInfinityToNull() {
        Map<String, Object> meta = Map.of("ratio", Double.POSITIVE_INFINITY);
        LogEntry entry = new LogEntry("info", "inf-test", meta, null, null, null, null);
        String json = entry.toJson();
        assertFalse(json.contains("Infinity"), "Infinity is not valid JSON — must be coerced to null");
        assertTrue(json.contains("\"ratio\":null"));
    }

    @Test
    void toJsonCoercesFloatNaNToNull() {
        Map<String, Object> meta = Map.of("val", Float.NaN);
        LogEntry entry = new LogEntry("info", "float-nan", meta, null, null, null, null);
        String json = entry.toJson();
        assertFalse(json.contains("NaN"));
        assertTrue(json.contains("\"val\":null"));
    }

    // --- endpoint URI validation ---

    @Test
    void configRejectsInvalidUri() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("http://my server:3000")
                        .build());
    }

    // --- scheme validation ---

    @Test
    void configRejectsEndpointWithNoScheme() {
        // scheme-relative URI — HttpClient would throw IllegalArgumentException at send time;
        // must be caught at build() instead.
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("//api.logirasdk.com")
                        .build());
    }

    @Test
    void configRejectsEndpointWithNonHttpScheme() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("ftp://api.logirasdk.com")
                        .build());
    }

    // --- metadata depth guard ---

    @Test
    void toJsonTruncatesExcessivelyDeepMetadata() {
        // Build a map nested 15 levels deep — beyond the MAX_DEPTH of 10
        Map<String, Object> deepMap = Map.of("k", "leaf");
        for (int i = 0; i < 15; i++) {
            deepMap = Map.of("nested", deepMap);
        }
        LogEntry entry = new LogEntry("info", "deep", deepMap, null, null, null, null);
        // Must not throw StackOverflowError and must produce valid-ish JSON
        String json = assertDoesNotThrow(entry::toJson);
        assertTrue(json.contains("[max depth exceeded]"),
                "deeply nested metadata must be truncated, got: " + json);
    }

    @Test
    void toJsonTruncatesExcessivelyDeepList() {
        // Build a list nested 15 levels deep
        Object deepList = List.of("leaf");
        for (int i = 0; i < 15; i++) {
            deepList = List.of(deepList);
        }
        Map<String, Object> meta = new java.util.HashMap<>();
        meta.put("data", deepList);
        LogEntry entry = new LogEntry("info", "deep-list", meta, null, null, null, null);
        String json = assertDoesNotThrow(entry::toJson);
        assertTrue(json.contains("[max depth exceeded]"));
    }

    // --- null map key ---

    @Test
    void toJsonSkipsNullMetadataKeys() {
        // HashMap allows null keys; they must be silently skipped rather than producing "null":value
        java.util.Map<String, Object> meta = new java.util.HashMap<>();
        meta.put(null, "ghost");
        meta.put("real", "kept");
        LogEntry entry = new LogEntry("info", "null-key", meta, null, null, null, null);
        String json = entry.toJson();
        assertFalse(json.contains("\"null\""), "null key must be skipped, not serialised as \"null\"");
        assertTrue(json.contains("\"real\":\"kept\""));
    }

    // --- instance-scoped flush thread name ---

    @Test
    void flushThreadNamesAreUniquePerInstance() throws InterruptedException {
        // Snapshot the counter before construction so thread names are deterministic regardless
        // of which other tests ran (and created loggers) before this one.
        long base = LogiraLogger.INSTANCE_COUNTER.get();
        CapturingLogger a = new CapturingLogger(testConfig());
        CapturingLogger b = new CapturingLogger(testConfig());
        String nameA = "logira-flush-" + base;
        String nameB = "logira-flush-" + (base + 1);
        // Poll until both daemon threads appear — avoids a fixed sleep that races on loaded CI.
        long deadline = System.currentTimeMillis() + 2_000;
        boolean foundA = false, foundB = false;
        while (System.currentTimeMillis() < deadline && !(foundA && foundB)) {
            java.util.Set<String> names = Thread.getAllStackTraces().keySet().stream()
                    .map(Thread::getName).collect(java.util.stream.Collectors.toSet());
            foundA = names.contains(nameA);
            foundB = names.contains(nameB);
            if (!foundA || !foundB) Thread.sleep(10);
        }
        assertTrue(foundA, "expected scheduler thread " + nameA + " to be alive");
        assertTrue(foundB, "expected scheduler thread " + nameB + " to be alive");
        a.close();
        b.close();
    }

    // -------------------------------------------------------------------------
    // New tests for fixes applied in this revision
    // -------------------------------------------------------------------------

    // --- API key format validation ---

    @Test
    void configRejectsInvalidApiKeyFormat() {
        assertThrows(IllegalArgumentException.class,
                () -> LoggerConfig.builder("not-a-valid-key"),
                "plain string must be rejected");
        assertThrows(IllegalArgumentException.class,
                () -> LoggerConfig.builder("lgr_sandbox_tooshort"),
                "short hex part must be rejected");
        assertThrows(IllegalArgumentException.class,
                () -> LoggerConfig.builder("lgr_unknown_" + "a".repeat(64)),
                "unknown environment token must be rejected");
        assertThrows(IllegalArgumentException.class,
                () -> LoggerConfig.builder("lgr_sandbox_" + "g".repeat(64)),
                "non-hex chars in key must be rejected");
        // Both prefixes must be accepted
        assertDoesNotThrow(() -> LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64)));
        assertDoesNotThrow(() -> LoggerConfig.builder("lgr_live_"    + "b".repeat(64)));
    }

    // --- batchSize upper bound ---

    @Test
    void configRejectsBatchSizeOverHundred() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .batchSize(101)
                        .build());
    }

    @Test
    void configAcceptsBatchSizeOfHundred() {
        assertDoesNotThrow(() ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .batchSize(100)
                        .build());
    }

    // --- custom() level normalization ---

    @Test
    void customLevelIsNormalized() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.custom("ERROR", "uppercase");
        logger.custom("  Trace  ", "padded");
        logger.custom("WARN", "another");
        logger.flush();
        List<LogEntry> batch = logger.sent.get(0);
        assertEquals("error", batch.get(0).getLevelString(), "uppercase level must be lowercased");
        assertEquals("trace", batch.get(1).getLevelString(), "level must be trimmed and lowercased");
        assertEquals("warn",  batch.get(2).getLevelString(), "uppercase warn must be lowercased");
        logger.close();
    }

    // --- metadata defensive copy ---

    @Test
    void metadataDefensiveCopyIsolatesFromCallerMutation() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        Map<String, Object> meta = new HashMap<>();
        meta.put("key", "original");
        logger.info("msg", meta);
        // Mutate the map after enqueue — stored entry must be unaffected
        meta.put("key", "mutated");
        meta.put("extra", "injected");
        logger.flush();
        LogEntry entry = logger.sent.get(0).get(0);
        assertEquals("original", entry.getMetadata().get("key"),
                "stored metadata must not reflect caller mutation after enqueue");
        assertFalse(entry.getMetadata().containsKey("extra"),
                "caller-added keys after enqueue must not appear in stored metadata");
        logger.close();
    }

    @Test
    void storedMetadataIsUnmodifiable() {
        LogEntry entry = new LogEntry("info", "msg", Map.of("k", "v"), null, null, null, null);
        assertThrows(UnsupportedOperationException.class,
                () -> entry.getMetadata().put("k", "changed"),
                "getMetadata() must return an unmodifiable view");
    }

    // --- queue size cap ---

    @Test
    void queueIsCappedAtMaxQueueSize() {
        // maxQueueSize = 3, batchSize = 10 so auto-flush is never triggered
        LoggerConfig cfg = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .endpoint("http://localhost:0")
                .batchSize(10)
                .maxQueueSize(3)
                .flushIntervalMs(60_000L)
                .build();
        CapturingLogger logger = new CapturingLogger(cfg);
        for (int i = 0; i < 7; i++) logger.info("msg " + i);
        assertEquals(3, logger.queueSize(), "queue must be capped at maxQueueSize");
        logger.close();
    }

    @Test
    void queueCapDropsOldestEntries() {
        // With cap = 2: after enqueuing [a, b, c], only [b, c] survive
        LoggerConfig cfg = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .endpoint("http://localhost:0")
                .batchSize(10)
                .maxQueueSize(2)
                .flushIntervalMs(60_000L)
                .build();
        CapturingLogger logger = new CapturingLogger(cfg);
        logger.info("first");
        logger.info("second");
        logger.info("third");  // "first" must be evicted
        logger.flush();
        assertEquals(1, logger.sent.size());
        List<LogEntry> batch = logger.sent.get(0);
        assertEquals(2, batch.size());
        assertEquals("second", batch.get(0).getMessage(), "oldest entry must have been dropped");
        assertEquals("third",  batch.get(1).getMessage());
        logger.close();
    }

    // --- configurable timeouts ---

    @Test
    void configAcceptsCustomTimeouts() {
        LoggerConfig cfg = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .connectTimeoutMs(5_000L)
                .requestTimeoutMs(15_000L)
                .build();
        assertEquals(5_000L,  cfg.getConnectTimeoutMs());
        assertEquals(15_000L, cfg.getRequestTimeoutMs());
    }

    @Test
    void configRejectsOutOfRangeConnectTimeout() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .connectTimeoutMs(500L)
                        .build(), "below minimum must be rejected");
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .connectTimeoutMs(120_001L)
                        .build(), "above maximum must be rejected");
    }

    @Test
    void configRejectsOutOfRangeRequestTimeout() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .requestTimeoutMs(999L)
                        .build(), "below minimum must be rejected");
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .requestTimeoutMs(120_001L)
                        .build(), "above maximum must be rejected");
    }

    // --- blank environment coercion ---

    @Test
    void configBlankEnvironmentBecomesNull() {
        LoggerConfig cfg = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .environment("   ")
                .build();
        assertNull(cfg.getEnvironment(), "blank environment must be normalised to null");
    }

    @Test
    void configBlankServiceBecomesNull() {
        LoggerConfig cfg = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .service("   ")
                .build();
        assertNull(cfg.getService(), "blank service must be normalised to null");
    }

    @Test
    void configBlankServiceOmittedFromJson() {
        CapturingLogger logger = new CapturingLogger(
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("http://localhost:0")
                        .batchSize(1)
                        .flushIntervalMs(60_000L)
                        .service("   ")
                        .build());
        logger.info("msg");
        assertFalse(logger.sent.get(0).get(0).toJson().contains("\"service\""),
                "blank service must be omitted from serialised JSON");
        logger.close();
    }

    // --- maxQueueSize auto default ---

    @Test
    void configAutoMaxQueueSizeRespectsMinimum() {
        // 10 × batchSize < 1000 → clamped to 1000
        LoggerConfig small = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .batchSize(5).build();
        assertEquals(1000, small.getMaxQueueSize(), "10×5=50 < 1000, so minimum 1000 applies");

        // 10 × batchSize == 1000 → exactly 1000
        LoggerConfig exact = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .batchSize(100).build();
        assertEquals(1000, exact.getMaxQueueSize(), "10×100=1000 == minimum, so 1000");
    }

    @Test
    void configAutoMaxQueueSizeMinimumAlwaysApplies() {
        // batchSize is capped at 100, so 10×100=1000 is the highest auto value reachable.
        // The minimum floor of 1000 applies for any batchSize up to 100.
        // The 10×batchSize arm only matters if the batchSize cap is ever raised above 100.
        for (int b : new int[]{1, 5, 50, 100}) {
            LoggerConfig cfg = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                    .batchSize(b).build();
            assertEquals(1000, cfg.getMaxQueueSize(),
                    "auto maxQueueSize must be >= 1000 for batchSize=" + b);
        }
    }

    @Test
    void configExplicitMaxQueueSizeOverridesAuto() {
        LoggerConfig cfg = LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                .batchSize(5)
                .maxQueueSize(500)
                .build();
        assertEquals(500, cfg.getMaxQueueSize(), "explicit maxQueueSize must override auto");
    }

    // --- LogEntry equals / hashCode ---

    @Test
    void logEntryEqualsAndHashCodeAreConsistent() {
        Map<String, Object> meta = Map.of("k", "v");
        LogEntry a = new LogEntry("info", "hello", meta, "prod", "svc", "h1", "t1");
        LogEntry b = new LogEntry("info", "hello", meta, "prod", "svc", "h1", "t1");
        assertEquals(a, b, "identical entries must be equal");
        assertEquals(a.hashCode(), b.hashCode(), "equal entries must have equal hash codes");
    }

    @Test
    void logEntryNotEqualWhenFieldsDiffer() {
        LogEntry a = new LogEntry("info",  "hello", null, null, null, null, null);
        LogEntry b = new LogEntry("error", "hello", null, null, null, null, null);
        assertNotEquals(a, b);
    }

    // --- string truncation ---

    @Test
    void toJsonTruncatesOversizedMessage() {
        String huge = "x".repeat(70_000);
        LogEntry entry = new LogEntry("info", huge, null, null, null, null, null);
        String json = entry.toJson();
        // Serialized message field must be bounded; the truncation sentinel must appear
        assertTrue(json.contains("\u2026"), "oversized string must be truncated with ellipsis");
        // Raw huge string must not appear verbatim
        assertFalse(json.contains(huge), "full 70k string must not appear in JSON output");
    }

    @Test
    void toJsonTruncatesOversizedMetadataValue() {
        String huge = "y".repeat(70_000);
        Map<String, Object> meta = new java.util.HashMap<>();
        meta.put("data", huge);
        LogEntry entry = new LogEntry("info", "msg", meta, null, null, null, null);
        String json = entry.toJson();
        assertTrue(json.contains("\u2026"), "oversized metadata string must be truncated");
        assertFalse(json.contains(huge));
    }

    @Test
    void toJsonTruncatesOnUtf8ByteBoundaryNotCharBoundary() {
        // Each emoji is a surrogate pair (2 chars) and 4 UTF-8 bytes.
        // 20 000 emoji = 40 000 chars = 80 000 bytes — well above MAX_STRING_BYTES (65 536).
        // A char-count cut at 65 536 would split the last surrogate pair; a byte-aware cut must
        // not leave an orphaned high surrogate and must produce valid UTF-8.
        String emoji = "\uD83D\uDE00".repeat(20_000); // 😀 × 20 000
        LogEntry entry = new LogEntry("info", emoji, null, null, null, null, null);
        String json = entry.toJson();
        // Must be valid UTF-8: round-trip through bytes must not introduce replacement chars.
        byte[] encoded = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String decoded = new String(encoded, java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(decoded.contains("\uFFFD"), "truncated JSON must not contain UTF-8 replacement chars");
        assertTrue(json.contains("\u2026"), "truncated string must end with ellipsis");
        // Extract the raw (JSON-escaped) message value and verify its UTF-8 byte size is bounded.
        // The JSON structure is {"level":"info","message":"<value>"} with no other fields.
        int msgStart = json.indexOf("\"message\":\"") + "\"message\":\"".length();
        int msgEnd   = json.lastIndexOf("\"}");  // closing quote before the final brace
        assertTrue(msgEnd > msgStart, "message field must be present and non-empty");
        String msgValue = json.substring(msgStart, msgEnd);
        // The kept prefix is at most MAX_STRING_BYTES bytes; the ellipsis adds 3 bytes (U+2026 in UTF-8).
        int msgBytes = msgValue.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        assertTrue(msgBytes <= LogEntry.MAX_STRING_BYTES + 3,
                "message byte length must be at most MAX_STRING_BYTES + 3 (ellipsis), was: " + msgBytes);
    }

    @Test
    void toJsonStringUnderLimitIsNotTruncated() {
        // Exactly MAX_STRING_BYTES ASCII chars — must pass through untouched
        String exact = "a".repeat(LogEntry.MAX_STRING_BYTES);
        LogEntry entry = new LogEntry("info", exact, null, null, null, null, null);
        String json = entry.toJson();
        assertFalse(json.contains("\u2026"), "string at exactly the limit must not be truncated");
    }

    // --- timeout upper bound ---

    @Test
    void configAcceptsMaximumAllowedTimeouts() {
        assertDoesNotThrow(() ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .connectTimeoutMs(120_000L)
                        .requestTimeoutMs(120_000L)
                        .build());
    }

    // --- non-List Iterable serialization ---

    @Test
    void toJsonSerializesSetAsJsonArray() {
        // Set is an Iterable but not a List — must produce a JSON array, not a stringified "[a, b]"
        java.util.Set<String> tags = new java.util.LinkedHashSet<>(java.util.Arrays.asList("x", "y", "z"));
        Map<String, Object> meta = new HashMap<>();
        meta.put("tags", tags);
        LogEntry entry = new LogEntry("info", "set-meta", meta, null, null, null, null);
        String json = entry.toJson();
        // Must be an array, not the toString() rendering
        assertTrue(json.contains("[\"x\",\"y\",\"z\"]"),
                "Set must serialize as a JSON array, got: " + json);
        assertFalse(json.contains("\"[x, y, z]\""),
                "Set must NOT be serialized via toString()");
    }

    @Test
    void toJsonSerializesQueueAsJsonArray() {
        java.util.Queue<Integer> q = new java.util.ArrayDeque<>(java.util.Arrays.asList(1, 2, 3));
        Map<String, Object> meta = new HashMap<>();
        meta.put("q", q);
        LogEntry entry = new LogEntry("info", "queue-meta", meta, null, null, null, null);
        String json = entry.toJson();
        assertTrue(json.contains("[1,2,3]"), "Queue must serialize as a JSON array, got: " + json);
    }

    // --- endpoint userinfo rejection ---

    @Test
    void configRejectsEndpointWithUserinfo() {
        // Credentials embedded in the URL appear in server access logs.
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("https://user:secret@api.logirasdk.com")
                        .build());
    }

    // --- endpoint query-string / fragment rejection ---

    @Test
    void configRejectsEndpointWithQueryString() {
        // ?v=1 appended to the endpoint would become part of the batch URI query string,
        // turning /v1/logs/batch into the query value instead of the path — the HTTP call
        // would hit the wrong URL and produce a confusing 404.
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("https://api.logirasdk.com?v=1")
                        .build());
    }

    @Test
    void configRejectsEndpointWithFragment() {
        assertThrows(IllegalArgumentException.class, () ->
                LoggerConfig.builder("lgr_sandbox_" + "a".repeat(64))
                        .endpoint("https://api.logirasdk.com#prod")
                        .build());
    }

    // --- blank metadata key skipping ---

    @Test
    void toJsonSkipsBlankMetadataKeys() {
        // Blank string keys ("", "  ") must be silently dropped, like null keys.
        Map<String, Object> meta = new HashMap<>();
        meta.put("",   "empty-key");
        meta.put("  ", "blank-key");
        meta.put("ok", "kept");
        LogEntry entry = new LogEntry("info", "blank-keys", meta, null, null, null, null);
        String json = entry.toJson();
        assertFalse(json.contains("\"\":"),   "empty key must be skipped");
        assertFalse(json.contains("\"  \":"), "blank key must be skipped");
        assertTrue(json.contains("\"ok\":\"kept\""), "non-blank key must be retained");
    }

    // --- metadata entry count cap ---

    @Test
    void toJsonTruncatesOversizedMetadataMap() {
        // A map with more than MAX_METADATA_ENTRIES entries must not produce a multi-MB payload.
        Map<String, Object> huge = new HashMap<>();
        for (int i = 0; i < LogEntry.MAX_METADATA_ENTRIES + 500; i++) {
            huge.put("key" + i, "v");
        }
        LogEntry entry = new LogEntry("info", "big-meta", huge, null, null, null, null);
        String json = assertDoesNotThrow(entry::toJson);
        // Count the number of serialised keys by counting ":\"v\"" occurrences.
        int occurrences = 0;
        int idx = 0;
        while ((idx = json.indexOf(":\"v\"", idx)) != -1) { occurrences++; idx += 4; }
        assertTrue(occurrences <= LogEntry.MAX_METADATA_ENTRIES,
                "serialised entry count must not exceed MAX_METADATA_ENTRIES, was: " + occurrences);
    }

    // --- UTF-8 orphaned lead byte truncation ---

    @Test
    void toJsonTruncatesAtLeadByteWhenCutLandsOnIt() {
        // Build a string that places a 3-byte UTF-8 lead byte (0xE2 for '€') exactly AT the
        // cut boundary after the existing continuation-byte walk-back doesn't fire:
        //   65 532 ASCII 'A' chars  (65 532 bytes)
        //   + "€€"  (each € = 0xE2 0x82 0xAC = 3 bytes → 6 more bytes → 65 538 bytes total)
        //
        // With cut = 65 536, bytes[65 535] = 0xE2 (lead byte of the second '€').
        // 0xE2 & 0xC0 = 0xC0, which is NOT 0x80, so the continuation-byte loop would NOT fire.
        // Without the orphaned-lead-byte fix, bytes[65 535] would be included in the output
        // and decoded as U+FFFD by the JVM — triggering this assertion.
        String ascii = "A".repeat(65_532);
        String twoEuros = "€€"; // each euro sign is 3 UTF-8 bytes
        String input = ascii + twoEuros;
        // Verify test-setup assumption: the string is long enough to trigger truncation
        byte[] raw = input.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(raw.length > LogEntry.MAX_STRING_BYTES, "test setup: input must exceed the byte limit");
        // Also verify the byte at the cut point is a lead byte (not a continuation)
        assertEquals((byte) 0xE2, raw[LogEntry.MAX_STRING_BYTES - 1],
                "test setup: byte at cut-1 must be the euro lead byte 0xE2");

        LogEntry entry = new LogEntry("info", input, null, null, null, null, null);
        String json = entry.toJson();

        byte[] jsonBytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String decoded = new String(jsonBytes, java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(decoded.contains("\uFFFD"),
                "orphaned lead byte must not appear as U+FFFD replacement char in truncated output");
        assertTrue(json.contains("\u2026"), "truncated output must contain the ellipsis sentinel");
    }

    // --- validation still throws after close ---

    @Test
    void nullMessageStillThrowsAfterClose() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.close();
        // Programming errors must throw even on a closed logger so they surface during development.
        assertThrows(NullPointerException.class, () -> logger.info(null),
                "null message must throw NPE even after close()");
    }

    @Test
    void nullLevelStillThrowsAfterClose() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.close();
        assertThrows(IllegalArgumentException.class, () -> logger.custom(null, "msg"),
                "null level must throw IAE even after close()");
    }

    @Test
    void blankLevelStillThrowsAfterClose() {
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.close();
        assertThrows(IllegalArgumentException.class, () -> logger.custom("  ", "msg"),
                "blank level must throw IAE even after close()");
    }

    // --- concurrent close is idempotent ---

    @Test
    void concurrentCloseIsIdempotent() throws InterruptedException {
        // close() uses compareAndSet so only one thread should perform the actual shutdown.
        // Both threads must return without deadlock, duplicate drains, or exceptions.
        CapturingLogger logger = new CapturingLogger(testConfig());
        logger.info("x");
        Thread t1 = new Thread(logger::close);
        Thread t2 = new Thread(logger::close);
        t1.start(); t2.start();
        t1.join(3_000); t2.join(3_000);
        assertFalse(t1.isAlive(), "close thread 1 must have finished");
        assertFalse(t2.isAlive(), "close thread 2 must have finished");
        // No duplicate sends
        int total = logger.sent.stream().mapToInt(List::size).sum();
        assertTrue(total <= 1, "at most one entry should have been sent, was: " + total);
    }

    // --- interrupt flag restoration after InterruptedException in sendBatch ---

    /** Subclass whose sendBatch() always throws InterruptedException. */
    static class InterruptingLogger extends LogiraLogger {
        InterruptingLogger(LoggerConfig config) { super(config); }

        @Override
        void sendBatch(List<LogEntry> batch) throws InterruptedException {
            throw new InterruptedException("simulated interrupt");
        }
    }

    @Test
    void interruptFlagRestoredWhenSendBatchThrowsInterruptedException() throws InterruptedException {
        // flush() must restore the calling thread's interrupt flag when sendBatch() throws
        // InterruptedException; without this, callers that rely on isInterrupted() after flush()
        // would miss the signal.
        InterruptingLogger logger = new InterruptingLogger(testConfig());
        logger.info("msg");
        java.util.concurrent.atomic.AtomicBoolean interruptSeen = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread t = new Thread(() -> {
            logger.flush();
            interruptSeen.set(Thread.currentThread().isInterrupted());
        });
        t.start();
        t.join(2_000);
        assertTrue(interruptSeen.get(),
                "calling thread's interrupt flag must be set after sendBatch throws InterruptedException");
        logger.close();
    }
}
