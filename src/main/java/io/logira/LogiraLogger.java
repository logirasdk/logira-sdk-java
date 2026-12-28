package io.logira;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class LogiraLogger implements Closeable {

    private static final Logger LOG = Logger.getLogger(LogiraLogger.class.getName());

    /** Thrown by {@link #sendBatch} for 4xx errors (except 429) that must not be retried. */
    static final class PermanentApiException extends Exception {
        PermanentApiException(String message) { super(message); }
    }

    static final java.util.concurrent.atomic.AtomicLong INSTANCE_COUNTER =
            new java.util.concurrent.atomic.AtomicLong(0);

    private final String apiKey;
    private final URI    batchUri;
    private final int    batchSize;
    private final int    maxQueueSize;
    private final String service;
    private final String hostname;
    private final String environment;
    private final long   connectTimeoutMs;
    private final long   requestTimeoutMs;

    private final ArrayDeque<LogEntry>    queue = new ArrayDeque<>();
    private final ReentrantLock          lock  = new ReentrantLock();

    private final Semaphore drainPermit = new Semaphore(1);
    private final AtomicBoolean closed   = new AtomicBoolean(false);
    private final HttpClient    httpClient;
    private final ScheduledExecutorService scheduler;
    private final Thread shutdownHook;

    public LogiraLogger(LoggerConfig config) {
        this.apiKey           = config.getApiKey();
        this.batchUri         = URI.create(config.getEndpoint().replaceAll("/+$", "") + "/v1/logs/batch");
        this.batchSize        = config.getBatchSize();
        this.maxQueueSize     = config.getMaxQueueSize();
        this.service          = config.getService();
        this.environment      = config.getEnvironment();
        this.connectTimeoutMs = config.getConnectTimeoutMs();
        this.requestTimeoutMs = config.getRequestTimeoutMs();
        this.hostname         = resolveHostname();

        if (maxQueueSize < batchSize) {
            LOG.warning("[logira-sdk] maxQueueSize (" + maxQueueSize + ") is smaller than batchSize ("
                    + batchSize + "); the queue will always be below auto-flush threshold — entries "
                    + "will only be sent on the scheduled interval or via flush().");
        }

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();

        long id = INSTANCE_COUNTER.getAndIncrement();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "logira-flush-" + id);
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(this::drainQueue, config.getFlushIntervalMs(),
                config.getFlushIntervalMs(), TimeUnit.MILLISECONDS);

        this.shutdownHook = new Thread(this::shutdown, "logira-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    public void info(String message)                                                            { enqueue(LogLevel.INFO.value(),  message, null, null); }
    public void info(String message, Map<String, Object> meta)                                 { enqueue(LogLevel.INFO.value(),  message, meta, null); }
    public void info(String message, Map<String, Object> meta, String traceId)                 { enqueue(LogLevel.INFO.value(),  message, meta, traceId); }

    public void warn(String message)                                                            { enqueue(LogLevel.WARN.value(),  message, null, null); }
    public void warn(String message, Map<String, Object> meta)                                 { enqueue(LogLevel.WARN.value(),  message, meta, null); }
    public void warn(String message, Map<String, Object> meta, String traceId)                 { enqueue(LogLevel.WARN.value(),  message, meta, traceId); }

    public void error(String message)                                                           { enqueue(LogLevel.ERROR.value(), message, null, null); }
    public void error(String message, Map<String, Object> meta)                                { enqueue(LogLevel.ERROR.value(), message, meta, null); }
    public void error(String message, Map<String, Object> meta, String traceId)                { enqueue(LogLevel.ERROR.value(), message, meta, traceId); }

    public void debug(String message)                                                           { enqueue(LogLevel.DEBUG.value(), message, null, null); }
    public void debug(String message, Map<String, Object> meta)                                { enqueue(LogLevel.DEBUG.value(), message, meta, null); }
    public void debug(String message, Map<String, Object> meta, String traceId)                { enqueue(LogLevel.DEBUG.value(), message, meta, traceId); }

    public void custom(String level, String message)                                                           { enqueue(level, message, null, null); }
    public void custom(String level, String message, Map<String, Object> meta)                                 { enqueue(level, message, meta, null); }
    public void custom(String level, String message, Map<String, Object> meta, String traceId)                 { enqueue(level, message, meta, traceId); }

    /** Public flush — no-op after {@link #close()}. */
    public void flush() {
        if (closed.get()) return;
        drainQueue();
    }

    /** Returns the number of log entries currently buffered in the queue. */
    int queueSize() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    /** Internal drain used by the scheduler, shutdown, and size-triggered auto-flush. */
    private void drainQueue() {
        if (!drainPermit.tryAcquire()) return;
        try {
            List<LogEntry> batch;
            lock.lock();
            try {
                if (queue.isEmpty()) return;
                batch = new ArrayList<>(queue);
                queue.clear();
            } finally {
                lock.unlock();
            }

            try {
                sendBatch(batch);
            } catch (PermanentApiException e) {
                LOG.log(Level.SEVERE, "[logira-sdk] batch permanently rejected — discarding: " + e.getMessage());
            } catch (Exception e) {
                // Restore the interrupt flag if sendBatch() was interrupted so callers on the
                // current thread (e.g. flush()) can observe it; the entry is still requeued.
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                LOG.log(Level.WARNING, "[logira-sdk] flush failed — will retry: " + e.getMessage(), e);
                lock.lock();
                try {
                    // Prepend the failed batch so it is retried before any entries that arrived
                    // during the HTTP call. Iterate in reverse so batch[0] ends up at the head;
                    // entries added via enqueue() during the HTTP call stay at the tail.
                    // The cap below then trims from the tail (newest dropped first) to prevent
                    // unbounded growth under sustained endpoint failure.
                    for (int i = batch.size() - 1; i >= 0; i--) {
                        queue.addFirst(batch.get(i));
                    }
                    // After prepending the failed batch, cap from the tail (drop newest entries)
                    // so the queue never grows without bound under sustained endpoint failure.
                    int dropped = 0;
                    while (queue.size() > maxQueueSize) {
                        queue.removeLast();
                        dropped++;
                    }
                    if (dropped > 0) {
                        LOG.warning("[logira-sdk] queue capacity exceeded after requeue; dropped "
                                + dropped + " entries. Increase maxQueueSize or check endpoint reachability.");
                    }
                } finally {
                    lock.unlock();
                }
            }
        } finally {
            drainPermit.release();
        }
    }

    private void shutdown() {
        // Prevent new enqueues from racing with the final drain — entries arriving after
        // this point will be silently dropped (the JVM is shutting down anyway).
        closed.set(true);
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
            LOG.warning("[logira-sdk] shutdown interrupted; attempting final flush on interrupted thread");
        }
        // A size-triggered drainQueue() can be in flight on another thread while awaitTermination
        // was running. That drain holds the drainPermit. Block until it releases so the final
        // drain below sees a consistent, fully-requeued state. The timeout mirrors the HTTP
        // budget; capped at 60 s to avoid blocking the shutdown hook thread indefinitely.
        long drainBudgetMs = Math.min(connectTimeoutMs + requestTimeoutMs + 1_000L, 60_000L);
        try {
            if (!drainPermit.tryAcquire(drainBudgetMs, TimeUnit.MILLISECONDS)) {
                LOG.warning("[logira-sdk] timed out waiting for in-flight flush during shutdown; some entries may be lost");
            } else {
                drainPermit.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warning("[logira-sdk] shutdown interrupted while waiting for in-flight drain");
        }
        // Clear a pending interrupt before the final drain so the HTTP client does not
        // throw InterruptedException immediately, silently losing the remaining entries.
        // The interrupt flag is restored afterward to honour the caller's signal.
        boolean wasInterrupted = Thread.interrupted();
        try {
            drainQueue();
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // JVM shutdown has started — the hook will execute shutdown() on another thread.
            // Do not call shutdown() here to avoid a concurrent double-shutdown.
            return;
        }
        shutdown();
    }

    private void enqueue(String level, String message, Map<String, Object> metadata, String traceId) {
        // Validate inputs before the closed check: programming errors (null/blank) must always
        // throw so they are caught in development, even if the logger has been closed.
        if (level == null || level.isBlank())
            throw new IllegalArgumentException("level must not be null or blank");
        if (message == null)
            throw new NullPointerException("message must not be null");
        if (closed.get()) return;
        // Normalize to lowercase so custom("ERROR", ...) stores "error", same as error(...).
        level = level.trim().toLowerCase(java.util.Locale.ROOT);
        LogEntry entry = new LogEntry(level, message, metadata, environment, service, hostname, traceId);
        boolean shouldFlush;

        lock.lock();
        try {
            queue.addLast(entry);
            if (queue.size() > maxQueueSize) {
                // Queue full: drop the oldest entry to stay within the cap.
                queue.removeFirst();
                LOG.warning("[logira-sdk] queue capacity exceeded (" + maxQueueSize
                        + "); oldest entry dropped. Increase maxQueueSize or check endpoint reachability.");
            }
            shouldFlush = queue.size() >= batchSize;
        } finally {
            lock.unlock();
        }

        if (shouldFlush) drainQueue();
    }

    // Cap error response bodies to prevent OOM if the server sends an unbounded response.
    // 4 096 bytes is far more than any real Logira error payload; success bodies are discarded.
    private static final int MAX_RESPONSE_BODY_BYTES = 4_096;

    void sendBatch(List<LogEntry> batch) throws IOException, InterruptedException, PermanentApiException {
        StringBuilder body = new StringBuilder("{\"logs\":[");
        for (int i = 0; i < batch.size(); i++) {
            if (i > 0) body.append(',');
            body.append(batch.get(i).toJson());
        }
        body.append("]}");

        HttpRequest request = HttpRequest.newBuilder()
                .uri(batchUri)
                .timeout(Duration.ofMillis(requestTimeoutMs))
                .header("Content-Type", "application/json")
                .header("x-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();

        // Use a custom BodyHandler that:
        //   • discards the body entirely for 2xx (not needed, avoids buffering)
        //   • caps error bodies at MAX_RESPONSE_BODY_BYTES to prevent OOM from a
        //     malicious or misconfigured server sending an unbounded response body.
        HttpResponse<String> response = httpClient.send(request, ri -> {
            if (ri.statusCode() >= 200 && ri.statusCode() < 300) {
                return HttpResponse.BodySubscribers.replacing("");
            }
            return HttpResponse.BodySubscribers.mapping(
                    HttpResponse.BodySubscribers.ofByteArray(),
                    bytes -> new String(bytes, 0,
                            Math.min(bytes.length, MAX_RESPONSE_BODY_BYTES), StandardCharsets.UTF_8));
        });

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String detail = response.body();
            if (detail != null) {
                byte[] detailBytes = detail.getBytes(StandardCharsets.UTF_8);
                if (detailBytes.length > 200) {
                    int cut = 200;
                    while (cut > 0 && (detailBytes[cut - 1] & 0xC0) == 0x80) cut--;
                    // Discard an orphaned lead byte (11xxxxxx) left after the continuation loop.
                    if (cut > 0 && (detailBytes[cut - 1] & 0xC0) == 0xC0) cut--;
                    detail = new String(detailBytes, 0, cut, StandardCharsets.UTF_8) + "\u2026";
                }
            }
            String msg = "HTTP " + response.statusCode() + ": " + detail;
            // 4xx except 429 (Too Many Requests) are permanent — retrying won't help
            int status = response.statusCode();
            if (status >= 400 && status < 500 && status != 429) {
                throw new PermanentApiException(msg);
            }
            throw new IOException(msg);
        }
    }

    private static String resolveHostname() {
        // Check the environment variable first — available immediately in most containers/VMs
        // and avoids a potentially blocking reverse-DNS lookup via InetAddress.getLocalHost().
        String envHostname = System.getenv("HOSTNAME");
        if (envHostname != null && !envHostname.isBlank()) return envHostname.trim();
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            LOG.warning("[logira-sdk] hostname resolution failed (" + e.getMessage()
                    + "); set the HOSTNAME environment variable to override. Falling back to \"unknown\".");
            return "unknown";
        }
    }
}
