# CLAUDE.md — logira-sdk-java

Java client library for the Logira logging API.

## Package

- Maven: `io.logira:logira-sdk:0.1.0`
- Main class: `io.logira.Logger` (public name: `LogiraLogger`)
- Java version: 11+

## Commands

```bash
mvn compile       # compile sources
mvn test          # run JUnit 5 tests + generate JaCoCo coverage report → target/site/jacoco/
mvn exec:java     # run ConsumeTest (mainClass configured in pom.xml)
mvn package       # build JAR → target/logira-sdk-0.1.0.jar
```

## Structure

```
src/main/java/io/logira/
  Logger.java         # LogiraLogger class (public alias)
  LoggerConfig.java   # builder-style config
  LogEntry.java       # value object per log entry; owns toJson() and escapeJson()
  LogLevel.java       # enum: INFO, WARN, ERROR, DEBUG
  scripts/
    ConsumeTest.java  # 80 logs across 4 services using sandbox key
src/test/java/io/logira/
  LoggerTest.java     # JUnit 5 tests using a sendBatch-overriding subclass
```

## Architecture

- `LoggerConfig` uses builder pattern: `LoggerConfig.builder("apiKey").batchSize(20).flushIntervalMs(5000).build()`
- `ScheduledExecutorService` drives the flush interval (single daemon thread per instance)
- `Runtime.getRuntime().addShutdownHook` handles process exit; removed in `close()` to prevent double-drain
- `ReentrantLock` protects the queue for all enqueue, drain, and requeue operations
- `Semaphore(1)` (`drainPermit`) gates concurrent drains — `drainQueue()` uses non-blocking `tryAcquire()`; `shutdown()` uses timed `tryAcquire(drainBudgetMs)` to wait for any in-flight drain before the final flush
- Queue is `ArrayDeque<LogEntry>` for O(1) `addLast` / `removeFirst` / `addFirst` / `removeLast`; retry prepend uses a reverse loop of `addFirst()` calls
- `sendBatch` is package-private (`void sendBatch(List<LogEntry>) throws IOException, InterruptedException, PermanentApiException`) so tests can subclass without exposing it publicly
- HTTP via `java.net.http.HttpClient` (Java 11+) — no external runtime dependencies
- JSON serialized manually via `toJson()` / `escapeJson()` — no Jackson/Gson dependency
- `PermanentApiException` (4xx except 429): batch discarded. Any other exception: batch prepended back to queue for retry.

## Configuration (`LoggerConfig.Builder`)

| Field | Default | Constraints |
|---|---|---|
| `apiKey` | — | required; must match `lgr_(sandbox\|live)_[0-9a-f]{64}` |
| `endpoint` | `https://api.logira.com` | bare origin; must use `http` or `https` scheme; no `/v1` suffix; no path component |
| `batchSize` | 20 | 1–100 (API enforces 100-entry batch limit) |
| `maxQueueSize` | auto (`max(1000, 10 × batchSize)`) | ≥ 0; 0 = auto |
| `flushIntervalMs` | 5000 | ≥ 100 ms |
| `connectTimeoutMs` | 10000 | 1000–120000 ms |
| `requestTimeoutMs` | 10000 | 1000–120000 ms |
| `service` | `null` | blank coerced to null at build time; omitted from entries when null |
| `environment` | `$APP_ENV` | read at `builder()` call time; blank → null → omitted from entries |

## Gotchas

- **API key format is validated at `builder()` call time**, not `.build()` — `LoggerConfig.builder("bad-key")` throws immediately.
- **`batchSize > 100` is rejected** — the API enforces a 100-entry-per-batch limit server-side; exceeding it would cause a permanent 4xx and silent discard.
- **`custom()` normalises the level** to `trim().toLowerCase(Locale.ROOT)` — `custom("ERROR", ...)` stores `"error"`, identical to `error(...)`. `Locale.ROOT` is required; `toLowerCase()` without it produces `"ınfo"` on Turkish/Azerbaijani JVMs.
- **Queue cap**: when the in-memory queue exceeds `maxQueueSize`, the **oldest** entry is dropped and a warning is logged. Under sustained endpoint failure the requeue path also caps from the **tail** (newest dropped) to preserve older failed entries.
- **`close()` during JVM shutdown**: if `removeShutdownHook` throws `IllegalStateException` (hook already running), `close()` returns immediately — the hook thread is already executing `shutdown()` and will drain the queue. Do not call `shutdown()` from the `close()` path in this case to avoid a concurrent double-drain.
- **`close()` requires `batchSize > 1` for the requeue test** — `failedBatchIsRequeued` in the test suite enqueues one entry and then manually flushes; it assumes the single enqueue does not auto-flush. `testConfig()` uses `batchSize = 5`.
- **UTF-8 string truncation**: `escapeJson` encodes to bytes and walks back from `bytes[cut-1]` (last kept byte) to avoid splitting multi-byte sequences. The check is on the **last kept** byte, not the first dropped byte — inspecting `bytes[cut]` (the first dropped byte) is semantically wrong even if it gives the right answer for most ASCII-dominant inputs.
- **`shutdown()` sets `closed = true` first** — before stopping the scheduler — so new `enqueue()` calls are gated out even on the JVM hook path, not just via `close()`.
- **Drain budget in `shutdown()`** is computed as `min(connectTimeoutMs + requestTimeoutMs + 1000, 60000)` and used as the `tryAcquire` timeout on `drainPermit`. This replaces the old spin-wait and blocks efficiently without polling.
- **Hostname resolution** tries `$HOSTNAME` environment variable first (instant, works in containers); falls back to `InetAddress.getLocalHost()` only when unset.
- **`sendBatch` throws clause**: `throws IOException, InterruptedException, PermanentApiException`. Subclasses (e.g. test `CapturingLogger`) may declare a narrower set but not a broader set of checked exceptions.
- **`INSTANCE_COUNTER`** is package-visible (not `private`) to allow the thread-name test to predict scheduler thread names deterministically. It is never decremented.
- **`LogEntry.MAX_STRING_BYTES`** is package-visible for use in truncation tests. It is `65_536` bytes (UTF-8), matching the largest plan's `max_metadata_bytes` limit.
- **`LogiraLogger.MAX_RESPONSE_BODY_BYTES`** (`4_096`) caps the HTTP response body read from the server for error responses; success (2xx) bodies are discarded immediately via `BodySubscribers.replacing("")`. This prevents OOM if a misconfigured or malicious endpoint returns an unbounded response body. The error detail is further truncated to 200 bytes in the exception message for readability.
- **Endpoint scheme is validated at `build()` time** — `//api.logira.com` (null scheme) and `ftp://api.logira.com` both throw `IllegalArgumentException`. Without this check, `HttpRequest.newBuilder().uri(batchUri)` would throw on every send and the batch would be silently retried forever.
- **HTTP endpoint HTTPS warning**: `LoggerConfig.build()` logs a `WARNING` if the endpoint uses plain `http://` with a non-local host — the API key would be transmitted unencrypted. Local hosts (`localhost`, `127.*`, `::1`) are exempt.
- **`Map.of()` in ConsumeTest** does not accept `null` values — all metadata values must be non-null.
- **`LogiraLogger` is the class name**; `Logger` is reserved by `java.util.logging`.
- **JaCoCo** runs automatically during `mvn test` and writes `target/site/jacoco/index.html`.
