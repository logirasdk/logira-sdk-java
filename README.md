# logira-sdk-java

Official Java client library for [Logira](https://logirasdk.com) — structured logging as a service.

## Requirements

- Java 11 or higher
- No external runtime dependencies (uses `java.net.http` from the standard library)

## Installation

### Maven

Add the dependency to your `pom.xml`:

```xml
<dependency>
  <groupId>io.logira</groupId>
  <artifactId>logira-sdk</artifactId>
  <version>0.1.0</version>
</dependency>
```

### Gradle

```groovy
implementation 'io.logira:logira-sdk:0.1.0'
```

Or with the Kotlin DSL:

```kotlin
implementation("io.logira:logira-sdk:0.1.0")
```

## Quick Start

```java
import io.logira.LogiraLogger;
import io.logira.LoggerConfig;

LoggerConfig config = LoggerConfig.builder("lgr_live_your_api_key_here")
    .service("my-service")
    .build();

LogiraLogger logger = new LogiraLogger(config);

logger.info("Application started");
logger.warn("Cache miss", Map.of("key", "user:42", "latency_ms", 12));
logger.error("Payment failed", Map.of("order_id", "ord_9x1"), "trace-abc-123");

logger.close();
```

## Configuration

Build a `LoggerConfig` using the builder. The API key is validated immediately when `LoggerConfig.builder(apiKey)` is called — it must match the pattern `lgr_(sandbox|live)_[0-9a-f]{64}`.

```java
LoggerConfig config = LoggerConfig.builder("lgr_live_your_api_key_here")
    .service("payments-service")
    .environment("production")     // falls back to APP_ENV environment variable
    .endpoint("https://api.logirasdk.com")
    .batchSize(20)
    .flushIntervalMs(5000)
    .connectTimeoutMs(10000)
    .requestTimeoutMs(10000)
    .build();
```

### Configuration Options

| Option | Default | Description |
|--------|---------|-------------|
| `apiKey` | — | **Required.** Must match `lgr_(sandbox\|live)_[0-9a-f]{64}`. Validated at `builder()` call time. |
| `service` | `null` | Service name attached to every log entry. |
| `environment` | `$APP_ENV` | Environment name. Falls back to the `APP_ENV` environment variable if not set. |
| `endpoint` | `https://api.logirasdk.com` | Bare origin, no path or `/v1` suffix. |
| `batchSize` | `20` | Number of entries per batch. Range: 1–100. |
| `flushIntervalMs` | `5000` | How often the background scheduler flushes the queue, in milliseconds. |
| `connectTimeoutMs` | `10000` | TCP connection timeout in milliseconds. |
| `requestTimeoutMs` | `10000` | HTTP request timeout in milliseconds. |

## Log Levels

Each level has three overloads: message only, message + metadata, and message + metadata + trace ID.

### info

```java
logger.info("User signed in");
logger.info("User signed in", Map.of("user_id", "u_123", "ip", "1.2.3.4"));
logger.info("User signed in", Map.of("user_id", "u_123"), "trace-xyz-789");
```

### warn

```java
logger.warn("Rate limit approaching");
logger.warn("Rate limit approaching", Map.of("current", 450, "limit", 500));
logger.warn("Rate limit approaching", Map.of("current", 450), "trace-xyz-789");
```

### error

```java
logger.error("Database connection failed");
logger.error("Database connection failed", Map.of("host", "db.example.com", "port", 5432));
logger.error("Database connection failed", Map.of("host", "db.example.com"), "trace-xyz-789");
```

### debug

```java
logger.debug("Query executed");
logger.debug("Query executed", Map.of("sql", "SELECT * FROM users", "rows", 42));
logger.debug("Query executed", Map.of("sql", "SELECT * FROM users"), "trace-xyz-789");
```

### custom

Use `custom` for any log level beyond the four named helpers:

```java
logger.custom("trace", "Entering checkout flow");
logger.custom("trace", "Entering checkout flow", Map.of("cart_id", "cart_88"));
logger.custom("trace", "Entering checkout flow", Map.of("cart_id", "cart_88"), "trace-xyz-789");
```

The level string is normalized to lowercase (e.g. `"ERROR"` becomes `"error"`).

## Try-With-Resources

`LogiraLogger` implements `java.io.Closeable`. Use try-with-resources to ensure the queue is drained and resources are released:

```java
LoggerConfig config = LoggerConfig.builder("lgr_live_your_api_key_here")
    .service("batch-job")
    .build();

try (LogiraLogger logger = new LogiraLogger(config)) {
    for (Order order : orders) {
        processOrder(order);
        logger.info("Order processed", Map.of("order_id", order.getId()));
    }
} // close() drains queue, stops scheduler, removes shutdown hook
```

Calling `close()` explicitly is the preferred pattern for short-lived processes and jobs. For long-running services, the automatic shutdown hook handles flushing on JVM exit.

## Flushing

### Explicit flush

Flush the queue immediately without closing the logger:

```java
logger.flush();
```

### Automatic flush

Logs are flushed automatically in two situations:

- **Batch size reached** — when the queue accumulates `batchSize` entries, a flush is triggered immediately.
- **Scheduler interval** — a background daemon thread flushes whatever is in the queue every `flushIntervalMs` milliseconds.

### Shutdown hook

A `Runtime.getRuntime().addShutdownHook` thread is registered on construction. It drains the queue when the JVM exits normally (e.g. `System.exit`, end of `main`). The hook is removed when `close()` is called to avoid a double-drain.

## Batching and Flushing Details

Logs are buffered in an in-memory queue and sent to the Logira API in batches via `POST /v1/logs/batch`. If a batch request fails with a transient error (network issue, 5xx, 429), the entries are prepended back to the queue for retry on the next flush. Permanent errors (4xx responses other than 429) result in the batch being discarded.

The queue is thread-safe — multiple threads can call log methods concurrently.

## Raw HTTP API

If you prefer to send logs without the SDK, POST directly to the Logira ingest endpoint:

```bash
curl -X POST https://api.logirasdk.com/v1/logs/batch \
  -H "Content-Type: application/json" \
  -H "x-api-key: lgr_live_your_api_key_here" \
  -d '{
    "logs": [
      {
        "level": "info",
        "message": "Order processed",
        "service": "payments-service",
        "metadata": { "order_id": "ord_9x1" }
      }
    ]
  }'
```

For single log entries use `POST /v1/logs/create`. See the [API reference](https://logirasdk.com/api-reference) for the full log schema and field descriptions.
