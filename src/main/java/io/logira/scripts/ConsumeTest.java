package io.logira.scripts;

import io.logira.LogiraLogger;
import io.logira.LoggerConfig;

import java.util.Map;

public class ConsumeTest {

    private static final String[] SERVICES = {
        "api-gateway", "auth-service", "billing-service", "notification-service"
    };
    private static final String[] LEVELS = { "info", "warn", "error", "debug" };

    public static void main(String[] args) throws Exception {
        String apiKey = System.getenv("LOGIRA_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("LOGIRA_API_KEY environment variable is required");
            System.exit(1);
        }

        // One logger per service so the `service` field is set correctly on every log entry.
        LogiraLogger[] loggers = new LogiraLogger[SERVICES.length];
        for (int s = 0; s < SERVICES.length; s++) {
            loggers[s] = new LogiraLogger(
                LoggerConfig.builder(apiKey)
                    .endpoint(System.getenv().getOrDefault("LOGIRA_ENDPOINT", "https://api.logirasdk.com"))
                    .batchSize(20)
                    .flushIntervalMs(2_000L)
                    .service(SERVICES[s])
                    .environment("sandbox")
                    .build()
            );
        }

        // 80 logs: 20 per service, rotating through all four levels.
        for (int i = 0; i < 80; i++) {
            int svcIdx = i % SERVICES.length;
            String level   = LEVELS[i % LEVELS.length];
            String message = "Test log " + (i + 1) + " from " + SERVICES[svcIdx];
            Map<String, Object> meta = Map.of("index", i + 1, "batch", (i / 20) + 1);

            loggers[svcIdx].custom(level, message, meta, "trace-" + (i % 10));
            System.out.printf("[%-5s] %-26s %s%n", level.toUpperCase(), SERVICES[svcIdx], message);
        }

        for (LogiraLogger logger : loggers) logger.close();
        System.out.println("\nDone. 80 logs sent across 4 services.");
    }
}
