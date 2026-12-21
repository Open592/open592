package org.open592.runtime.logging;

import java.util.Locale;

/** Rendering mode for console log output on standard error. */
public enum ConsoleLogMode {
    /** Single-line human-readable development output. */
    PRETTY,
    /** Compact raw NDJSON lines matching the file sink schema. */
    JSON,
    /** Disables console output entirely. */
    OFF;

    /**
     * Parses a case-insensitive console mode string, defaulting to {@link #PRETTY}.
     *
     * @param raw environment or configuration string, possibly {@code null}
     * @return parsed console mode
     */
    public static ConsoleLogMode parseOrDefault(String raw) {
        if (raw == null) {
            return PRETTY;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "json" -> JSON;
            case "off" -> OFF;
            default -> PRETTY;
        };
    }
}
