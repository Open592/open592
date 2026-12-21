package org.open592.runtime.applet;

import java.util.Map;

/**
 * Structured event observer allowing {@link DesktopAppletHost} lifecycle and navigation telemetry
 * to bridge directly into {@code org.open592.runtime.logging.Logger} without coupling the applet
 * compatibility module to external logging sinks.
 */
@FunctionalInterface
public interface HostEventSink {

    /** No-op event sink discarding emitted host telemetry. */
    HostEventSink NO_OP = (level, event, message, fields, error) -> {
    };

    /**
     * Receives a structured host event.
     *
     * @param level severity label ({@code "trace"}, {@code "debug"}, {@code "info"},
     *            {@code "warn"}, {@code "error"}, or {@code "fatal"})
     * @param event low-cardinality machine event key
     * @param message concise human-readable summary
     * @param fields optional primitive attributes
     * @param error optional throwable cause, or {@code null}
     */
    void emit(String level, String event, String message, Map<String, Object> fields,
            Throwable error);
}
