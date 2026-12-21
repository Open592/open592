package org.open592.runtime.logging;

import java.util.Locale;
import java.util.Optional;

/** Supported log severity levels aligned with OpenTelemetry numeric severity values. */
public enum LogLevel {
    /** Ultra-granular diagnostic events for packet, frame, or call tracing. */
    TRACE("trace", 1),
    /** Detailed developer diagnostics. */
    DEBUG("debug", 5),
    /** Operational and service lifecycle milestones. */
    INFO("info", 9),
    /** Recoverable anomalies and fallback conditions. */
    WARN("warn", 13),
    /** Subsystem or request failures. */
    ERROR("error", 17),
    /** Unrecoverable process failures preceding shutdown. */
    FATAL("fatal", 21);

    private final String label;
    private final int severity;

    LogLevel(String label, int severity) {
        this.label = label;
        this.severity = severity;
    }

    /**
     * Returns the lowercase wire label written into NDJSON records.
     *
     * @return lowercase level name
     */
    public String label() {
        return this.label;
    }

    /**
     * Returns the OpenTelemetry-aligned numeric severity for this level.
     *
     * @return numeric severity value
     */
    public int severity() {
        return this.severity;
    }

    /**
     * Parses a case-insensitive log level string.
     *
     * @param raw candidate level string, possibly {@code null}
     * @return parsed level, or empty when unrecognized
     */
    public static Optional<LogLevel> parse(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (LogLevel level : values()) {
            if (level.label.equals(normalized)) {
                return Optional.of(level);
            }
        }
        return Optional.empty();
    }
}
