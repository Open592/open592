package org.open592.pipeline;

import java.util.Map;
import java.util.Objects;
import org.open592.runtime.applet.HostEventSink;
import org.open592.runtime.logging.LogError;
import org.open592.runtime.logging.LogLevel;
import org.open592.runtime.logging.Logger;

/**
 * Adapter bridging {@link org.open592.runtime.applet.DesktopAppletHost} telemetry directly into the
 * canonical Open592 structured NDJSON {@link Logger}.
 */
public final class LoggingHostEventSink implements HostEventSink {

    private final Logger logger;

    /**
     * Constructs a host event sink backed by {@code logger}.
     *
     * @param logger structured logger receiving desktop host events
     */
    public LoggingHostEventSink(Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** {@inheritDoc} */
    @Override
    public void emit(String level, String event, String message, Map<String, Object> fields,
            Throwable error) {
        LogLevel resolvedLevel = LogLevel.parse(level).orElse(LogLevel.INFO);
        LogError logError = error != null ? LogError.fromThrowable(error) : null;
        this.logger.log(resolvedLevel, event, message, fields, logError);
    }
}
