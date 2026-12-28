# CLAUDE.md — logira-sdk-java

Java client library for the Logira logging API.

## Package

- Maven: `com.logirasdk:logira-sdk-java:0.1.0`
- Main class: `io.logira.Logger` (public name: `LogiraLogger`)
- Java version: 11+

## Commands

```bash
mvn compile       # compile sources
mvn test          # run JUnit 5 tests + generate JaCoCo coverage report → target/site/jacoco/
mvn exec:java     # run ConsumeTest (mainClass configured in pom.xml)
mvn package       # build JAR → target/logira-sdk-java-0.1.0.jar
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
| `endpoint` | `https://api.logirasdk.com` | bare origin; `http`/`https` scheme only; no path, no `/v1` suffix, no query string, no fragment, no userinfo (`user:pass@`) |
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
- **Queue cap**: when the in-memory queue exceeds `maxQueueSize`, the **oldest** entry is dropped and a warning is logged. Under sustained endpoint failure the requeue path also caps from the **tail** (newest dropped) to preserve older failed entries. The cap is enforced per-enqueue with a single `if`/drop (not `while`) because all enqueue operations are serialized under the lock — only one entry is added at a time, so the queue can exceed the cap by at most one before the drop.
- **`close()` during JVM shutdown**: if `removeShutdownHook` throws `IllegalStateException` (hook already running), `close()` returns immediately — the hook thread is already executing `shutdown()` and will drain the queue. Do not call `shutdown()` from the `close()` path in this case to avoid a concurrent double-drain.
- **`close()` requires `batchSize > 1` for the requeue test** — `failedBatchIsRequeued` in the test suite enqueues one entry and then manually flushes; it assumes the single enqueue does not auto-flush. `testConfig()` uses `batchSize = 5`.
- **UTF-8 string truncation**: `escapeJson` encodes to bytes, then applies two passes at the cut point: (1) walk back while `bytes[cut-1]` is a continuation byte (`10xxxxxx` = 0x80–0xBF); (2) if `bytes[cut-1]` is still a lead byte (`11xxxxxx` = 0xC0–0xFF), discard it too. Without pass 2, a lead byte at the exact cut boundary is included with no continuation bytes, which the JVM decodes as U+FFFD. The same two-pass logic applies to the 200-byte error-detail truncation in `sendBatch`. The check is always on the **last kept** byte (`bytes[cut-1]`), never the first dropped byte.
- **`shutdown()` sets `closed = true` first** — before stopping the scheduler — so new `enqueue()` calls are gated out even on the JVM hook path, not just via `close()`.
- **Input validation runs before the `closed` check** — `enqueue()` validates `level` and `message` before testing `closed.get()`. This means `logger.info(null)` throws `NullPointerException` even after `close()`, surfacing programming errors in development instead of silently swallowing them.
- **`InterruptedException` from `sendBatch` restores the interrupt flag** — `drainQueue()`'s broad `catch (Exception e)` block re-interrupts the calling thread when the caught exception is `InterruptedException`, so callers that rely on `Thread.isInterrupted()` after `flush()` observe the signal correctly. The failed batch is still requeued.
- **Drain budget in `shutdown()`** is computed as `min(connectTimeoutMs + requestTimeoutMs + 1000, 60000)` and used as the `tryAcquire` timeout on `drainPermit`. This replaces the old spin-wait and blocks efficiently without polling.
- **Hostname resolution** tries `$HOSTNAME` environment variable first (instant, works in containers); falls back to `InetAddress.getLocalHost()` only when unset.
- **`sendBatch` throws clause**: `throws IOException, InterruptedException, PermanentApiException`. Subclasses (e.g. test `CapturingLogger`) may declare a narrower set but not a broader set of checked exceptions.
- **`INSTANCE_COUNTER`** is package-visible (not `private`) to allow the thread-name test to predict scheduler thread names deterministically. It is never decremented.
- **`LogEntry.MAX_STRING_BYTES`** is package-visible for use in truncation tests. It is `65_536` bytes (UTF-8), matching the largest plan's `max_metadata_bytes` limit.
- **`LogEntry.MAX_METADATA_ENTRIES`** (`300`) is package-visible. It caps the number of entries serialised from any single map object in `appendMapObject` — entries beyond the cap are silently dropped. Without this cap, a metadata map with tens of thousands of keys produces a multi-MB request body the server permanently rejects.
- **Blank and null metadata keys are skipped** — `appendMapObject` skips any key where `key == null` or `key.toString().isBlank()`. Blank string keys produce unintended JSON keys and are treated the same as null.
- **`appendIterable` handles all `Iterable` types** — `appendValue` dispatches `List`, `Set`, `Queue`, `Deque`, and any other `java.lang.Iterable` (that isn't a `Map`) to `appendIterable`, which serialises them as JSON arrays using an enhanced for-loop. Using index-based `List.get(i)` for non-`ArrayList` types (e.g. `LinkedList`) would be O(n²); the iterator-based approach is always O(n). `Map` is not `Iterable` in Java, so there is no ambiguity in the dispatch order.
- **`LogiraLogger.MAX_RESPONSE_BODY_BYTES`** (`4_096`) caps the HTTP response body read from the server for error responses; success (2xx) bodies are discarded immediately via `BodySubscribers.replacing("")`. This prevents OOM if a misconfigured or malicious endpoint returns an unbounded response body. The error detail is further truncated to 200 bytes in the exception message for readability.
- **Endpoint is fully validated at `build()` time** — the following all throw `IllegalArgumentException`: no scheme or non-http(s) scheme (`ftp://`, `//`), a path component beyond the root (`/api`), a `/v1` suffix, a query string (`?v=1`), a fragment (`#prod`), and userinfo (`user:pass@host`). Endpoint with userinfo is explicitly rejected because credentials embedded in a URL appear in server access logs, proxies, and browser history; the API key belongs in the `x-api-key` header only.
- **HTTP endpoint HTTPS warning**: `LoggerConfig.build()` logs a `WARNING` if the endpoint uses plain `http://` with a non-local host — the API key would be transmitted unencrypted. Local hosts (`localhost`, `127.*`, `::1`, `[::1]`, `0:0:0:0:0:0:0:1`) are exempt.
- **`Map.of()` in ConsumeTest** does not accept `null` values — all metadata values must be non-null.
- **`LogiraLogger` is the class name**; `Logger` is reserved by `java.util.logging`.
- **JaCoCo** runs automatically during `mvn test` and writes `target/site/jacoco/index.html`.
