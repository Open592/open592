package org.open592.runtime.logging;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Canonical v1 NDJSON log record emitted across Open592 Java modules.
 *
 * @param schema fixed schema version identifier (1)
 * @param timestamp UTC instant when the event was recorded
 * @param level symbolic severity level
 * @param service low-cardinality service identifier
 * @param component dotted subsystem name
 * @param event low-cardinality dotted machine event key
 * @param message human-readable summary message
 * @param pid operating system process identifier
 * @param host host machine name
 * @param build build version, git commit, and dirty-checkout identity
 * @param context optional correlation identifiers
 * @param fields flat map of primitive event attributes
 * @param error optional structured failure detail
 */
public record LogRecord(int schema, Instant timestamp, LogLevel level, String service,
        String component, String event, String message, long pid, String host, BuildInfo build,
        LogContext context, Map<String, Object> fields, LogError error) {

    /** Canonical schema version number for Open592 log records. */
    public static final int SCHEMA_VERSION = 1;

    /**
     * Defensively copies fields into an unmodifiable insertion-ordered map.
     *
     * @param schema schema version
     * @param timestamp event UTC timestamp
     * @param level severity level
     * @param service service name
     * @param component subsystem name
     * @param event machine event key
     * @param message summary message
     * @param pid process ID
     * @param host host name
     * @param build build identity
     * @param context correlation context
     * @param fields event attributes
     * @param error optional error payload
     */
    public LogRecord {
        build = build != null ? build : BuildInfo.current();
        context = context != null ? context : LogContext.EMPTY;
        fields = fields == null || fields.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }
}
