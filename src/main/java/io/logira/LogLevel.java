package io.logira;

public enum LogLevel {
    INFO, WARN, ERROR, DEBUG;

    private final String lowercase = name().toLowerCase(java.util.Locale.ROOT);

    public String value() { return lowercase; }
}
