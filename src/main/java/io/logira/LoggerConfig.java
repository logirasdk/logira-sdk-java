package io.logira;

/**
 * Immutable configuration for {@link LogiraLogger}.
 *
 * <p>The {@code endpoint} must be the base URL of the Logira API <em>without</em> a
 * {@code /v1} suffix — the SDK appends {@code /v1/logs/batch} itself.
 * Example: {@code https://api.logirasdk.com} (not {@code https://api.logirasdk.com/v1}).
 */
public final class LoggerConfig {
    private final String apiKey;
    private final String endpoint;
    private final int    batchSize;
    private final int    maxQueueSize;
    private final long   flushIntervalMs;
    private final long   connectTimeoutMs;
    private final long   requestTimeoutMs;
    private final String service;
    private final String environment;

    private LoggerConfig(Builder builder) {
        this.apiKey           = builder.apiKey;
        this.endpoint         = builder.endpoint;
        this.batchSize        = builder.batchSize;
        // 0 = auto: 10× batchSize, minimum 1000
        this.maxQueueSize     = builder.maxQueueSize > 0
                ? builder.maxQueueSize
                : Math.max(1000, 10 * builder.batchSize);
        this.flushIntervalMs  = builder.flushIntervalMs;
        this.connectTimeoutMs = builder.connectTimeoutMs;
        this.requestTimeoutMs = builder.requestTimeoutMs;
        // Coerce blank service/environment to null so they are omitted from log entries
        String svc = builder.service;
        this.service     = (svc != null && svc.isBlank()) ? null : svc;
        String env = builder.environment;
        this.environment = (env != null && env.isBlank()) ? null : env;
    }

    public String getApiKey()           { return apiKey; }
    public String getEndpoint()         { return endpoint; }
    public int    getBatchSize()        { return batchSize; }
    public int    getMaxQueueSize()     { return maxQueueSize; }
    public long   getFlushIntervalMs()  { return flushIntervalMs; }
    public long   getConnectTimeoutMs() { return connectTimeoutMs; }
    public long   getRequestTimeoutMs() { return requestTimeoutMs; }
    public String getService()          { return service; }
    public String getEnvironment()      { return environment; }

    public static Builder builder(String apiKey) {
        return new Builder(apiKey);
    }

    public static final class Builder {
        private static final java.util.regex.Pattern API_KEY_PATTERN =
                java.util.regex.Pattern.compile("^lgr_(sandbox|live)_[0-9a-f]{64}$");

        private final String apiKey;
        private String endpoint         = "https://api.logirasdk.com";
        private int    batchSize        = 20;
        private int    maxQueueSize     = 0;        // 0 = auto (10 × batchSize, min 1000)
        private long   flushIntervalMs  = 5_000L;
        private long   connectTimeoutMs = 10_000L;
        private long   requestTimeoutMs = 10_000L;
        private String service          = null;
        // Read at builder() call time. null (env var unset) or blank → field omitted from log entries.
        private String environment      = System.getenv("APP_ENV");

        private Builder(String apiKey) {
            if (apiKey == null || apiKey.isBlank())
                throw new IllegalArgumentException("apiKey is required");
            if (!API_KEY_PATTERN.matcher(apiKey).matches())
                throw new IllegalArgumentException(
                    "apiKey does not match expected format lgr_(sandbox|live)_<64 hex chars>");
            this.apiKey = apiKey;
        }

        public Builder endpoint(String endpoint)             { this.endpoint = endpoint; return this; }
        public Builder batchSize(int batchSize)              { this.batchSize = batchSize; return this; }
        public Builder maxQueueSize(int maxQueueSize)        { this.maxQueueSize = maxQueueSize; return this; }
        public Builder flushIntervalMs(long flushIntervalMs) { this.flushIntervalMs = flushIntervalMs; return this; }
        public Builder connectTimeoutMs(long ms)             { this.connectTimeoutMs = ms; return this; }
        public Builder requestTimeoutMs(long ms)             { this.requestTimeoutMs = ms; return this; }
        public Builder service(String service)               { this.service = service; return this; }
        public Builder environment(String environment)       { this.environment = environment; return this; }

        public LoggerConfig build() {
            if (batchSize < 1)
                throw new IllegalArgumentException("batchSize must be >= 1");
            if (batchSize > 100)
                throw new IllegalArgumentException("batchSize must be <= 100 (API limit per batch)");
            if (maxQueueSize < 0)
                throw new IllegalArgumentException("maxQueueSize must be >= 0 (0 = auto)");
            if (flushIntervalMs < 100)
                throw new IllegalArgumentException("flushIntervalMs must be >= 100 ms");
            if (connectTimeoutMs < 1_000 || connectTimeoutMs > 120_000)
                throw new IllegalArgumentException("connectTimeoutMs must be between 1000 and 120000 ms");
            if (requestTimeoutMs < 1_000 || requestTimeoutMs > 120_000)
                throw new IllegalArgumentException("requestTimeoutMs must be between 1000 and 120000 ms");
            if (endpoint == null || endpoint.isBlank())
                throw new IllegalArgumentException("endpoint must not be null or blank");
            if (endpoint.replaceAll("/+$", "").endsWith("/v1"))
                throw new IllegalArgumentException(
                    "endpoint must not include the /v1 suffix — the SDK appends it automatically");
            java.net.URI parsedEndpoint;
            try {
                parsedEndpoint = java.net.URI.create(endpoint.replaceAll("/+$", ""));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("endpoint is not a valid URI: " + e.getMessage(), e);
            }
            String path = parsedEndpoint.getPath();
            if (path != null && !path.isEmpty() && !path.equals("/"))
                throw new IllegalArgumentException(
                    "endpoint must be a bare origin URL with no path component — got: " + endpoint);
            if (parsedEndpoint.getQuery() != null)
                throw new IllegalArgumentException(
                    "endpoint must not include a query string — got: " + endpoint);
            if (parsedEndpoint.getFragment() != null)
                throw new IllegalArgumentException(
                    "endpoint must not include a fragment — got: " + endpoint);
            if (parsedEndpoint.getUserInfo() != null)
                throw new IllegalArgumentException(
                    "endpoint must not include userinfo (user:password@host) — the API key "
                    + "is sent via the x-api-key header; embedding credentials in the URL "
                    + "exposes them in server access logs");
            String scheme = parsedEndpoint.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                throw new IllegalArgumentException(
                    "endpoint must use http or https — got: " + endpoint);
            }
            if ("http".equalsIgnoreCase(scheme)) {
                String host = parsedEndpoint.getHost();
                boolean isLocal = host != null && (host.equals("localhost")
                        || host.startsWith("127.") || host.equals("::1") || host.equals("[::1]")
                        || host.equals("0:0:0:0:0:0:0:1"));
                if (!isLocal) {
                    java.util.logging.Logger.getLogger(LoggerConfig.class.getName()).warning(
                            "[logira-sdk] endpoint uses HTTP, not HTTPS — the API key will be "
                            + "transmitted unencrypted: " + endpoint);
                }
            }
            return new LoggerConfig(this);
        }
    }
}
