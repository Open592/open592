package org.open592.runtime.logging;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Runtime logging configuration shared across file and console sinks.
 *
 * @param service service identifier written into records and active filename
 * @param level global default minimum log level
 * @param overrides prefix-based per-component log level overrides
 * @param logDir directory receiving rotating NDJSON files, or {@code null} to disable file output
 * @param maxBytes active file size limit in bytes prior to rotation
 * @param maxFiles maximum rotated backup files retained
 * @param consoleMode console output rendering mode
 */
public record LogConfig(String service, LogLevel level, Map<String, LogLevel> overrides,
        Path logDir, long maxBytes, int maxFiles, ConsoleLogMode consoleMode) {

    /** Default active file size threshold in bytes (10 MiB). */
    public static final long DEFAULT_MAX_BYTES = 10L * 1024L * 1024L;

    /** Default number of rotated backup files retained. */
    public static final int DEFAULT_MAX_FILES = 5;

    /**
     * Validates configuration bounds and defensively copies overrides.
     *
     * @param service service identifier
     * @param level default log level
     * @param overrides component prefix overrides
     * @param logDir optional log directory
     * @param maxBytes rotation byte threshold
     * @param maxFiles backup count
     * @param consoleMode console output mode
     */
    public LogConfig {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(consoleMode, "consoleMode");
        if (maxBytes <= 0L) {
            throw new IllegalArgumentException("maxBytes must be positive.");
        }
        if (maxFiles < 0) {
            throw new IllegalArgumentException("maxFiles must be non-negative.");
        }
        overrides = overrides == null || overrides.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(overrides));
    }

    /**
     * Loads logging configuration from standard {@code OPEN592_LOG_*} environment variables.
     *
     * @param service service name written to records and log files
     * @return resolved logging configuration
     */
    public static LogConfig fromEnvironment(String service) {
        return fromMap(service, System.getenv());
    }

    /**
     * Loads logging configuration from an explicit environment key-value map.
     *
     * @param service service name written to records and log files
     * @param env environment map
     * @return resolved logging configuration
     */
    public static LogConfig fromMap(String service, Map<String, String> env) {
        LogLevel level = LogLevel.parse(env.get("OPEN592_LOG_LEVEL")).orElse(LogLevel.INFO);
        Map<String, LogLevel> overrides = parseOverrides(env.get("OPEN592_LOG_OVERRIDES"));
        String dirValue = env.get("OPEN592_LOG_DIR");
        Path logDir = dirValue != null && !dirValue.isBlank() ? Path.of(dirValue) : Path.of("logs");
        long maxBytes = parsePositiveLong(env.get("OPEN592_LOG_MAX_BYTES"), DEFAULT_MAX_BYTES);
        int maxFiles = parseNonNegativeInt(env.get("OPEN592_LOG_MAX_FILES"), DEFAULT_MAX_FILES);
        ConsoleLogMode consoleMode = ConsoleLogMode.parseOrDefault(env.get("OPEN592_LOG_CONSOLE"));
        return new LogConfig(service, level, overrides, logDir, maxBytes, maxFiles, consoleMode);
    }

    /**
     * Resolves the effective minimum {@link LogLevel} for a dotted component identifier.
     *
     * @param component dotted subsystem identifier
     * @return effective minimum severity level
     */
    public LogLevel resolveLevel(String component) {
        LogLevel matched = null;
        int matchedLength = -1;
        for (Map.Entry<String, LogLevel> entry : this.overrides.entrySet()) {
            String prefix = entry.getKey();
            boolean exact = component.equals(prefix);
            boolean child = component.startsWith(prefix + ".");
            if ((exact || child) && prefix.length() > matchedLength) {
                matched = entry.getValue();
                matchedLength = prefix.length();
            }
        }
        return matched != null ? matched : this.level;
    }

    private static Map<String, LogLevel> parseOverrides(String raw) {
        Map<String, LogLevel> result = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return Collections.unmodifiableMap(result);
        }
        int position = 0;
        while (position <= raw.length()) {
            int comma = raw.indexOf(',', position);
            String token = comma < 0 ? raw.substring(position) : raw.substring(position, comma);
            String trimmed = token.trim();
            int separator = trimmed.indexOf('=');
            if (separator > 0) {
                String prefix = trimmed.substring(0, separator).trim();
                String levelRaw = trimmed.substring(separator + 1);
                if (!prefix.isEmpty()) {
                    LogLevel.parse(levelRaw).ifPresent(parsed -> result.put(prefix, parsed));
                }
            }
            if (comma < 0) {
                break;
            }
            position = comma + 1;
        }
        return Collections.unmodifiableMap(result);
    }

    private static long parsePositiveLong(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0L ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int parseNonNegativeInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed >= 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
