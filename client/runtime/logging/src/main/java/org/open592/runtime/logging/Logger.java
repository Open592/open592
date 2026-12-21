package org.open592.runtime.logging;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Structured logger emitting canonical v1 NDJSON records across Java client and pipeline modules.
 */
public final class Logger implements AutoCloseable {

    private final LogConfig config;
    private final String component;
    private final int effectiveSeverity;
    private final List<LogSink> sinks;
    private final LogContext context;
    private final long pid;
    private final String host;
    private final BuildInfo build;

    /**
     * Constructs a logger bound to a configuration, component, sinks, and correlation context using
     * {@link BuildInfo#current()}.
     *
     * @param config shared logging configuration
     * @param component dotted subsystem identifier
     * @param sinks output destinations
     * @param context optional correlation identifiers
     * @param pid operating system process identifier
     * @param host host machine name
     */
    public Logger(LogConfig config, String component, List<LogSink> sinks, LogContext context,
            long pid, String host) {
        this(config, component, sinks, context, pid, host, BuildInfo.current());
    }

    /**
     * Constructs a logger bound to a configuration, component, sinks, correlation context, and
     * explicit build identity.
     *
     * @param config shared logging configuration
     * @param component dotted subsystem identifier
     * @param sinks output destinations
     * @param context optional correlation identifiers
     * @param pid operating system process identifier
     * @param host host machine name
     * @param build build identity embedded in emitted records
     */
    public Logger(LogConfig config, String component, List<LogSink> sinks, LogContext context,
            long pid, String host, BuildInfo build) {
        this.config = Objects.requireNonNull(config, "config");
        this.component = Objects.requireNonNull(component, "component");
        this.effectiveSeverity = config.resolveLevel(component).severity();
        this.sinks = List.copyOf(Objects.requireNonNull(sinks, "sinks"));
        this.context = context != null ? context : LogContext.EMPTY;
        this.pid = pid;
        this.host = Objects.requireNonNull(host, "host");
        this.build = build != null ? build : BuildInfo.current();
    }

    /**
     * Creates a root logger wired with rotating file and optional console sinks from
     * {@code config}.
     *
     * @param config logging configuration
     * @param component root component identifier
     * @return configured logger instance
     * @throws IOException if opening the rotating file sink fails
     */
    public static Logger create(LogConfig config, String component) throws IOException {
        List<LogSink> sinks = new ArrayList<>();
        if (config.logDir() != null) {
            sinks.add(new RotatingFileSink(config.logDir(), config.service(), config.maxBytes(),
                    config.maxFiles()));
        }
        if (config.consoleMode() != ConsoleLogMode.OFF) {
            sinks.add(new ConsoleSink(config.consoleMode()));
        }
        return new Logger(config, component, sinks, LogContext.EMPTY, ProcessHandle.current().pid(),
                resolveHostname());
    }

    /**
     * Reports whether a record at {@code level} passes this logger's active severity threshold.
     *
     * @param level candidate severity level
     * @return {@code true} if enabled
     */
    public boolean isEnabled(LogLevel level) {
        return level.severity() >= this.effectiveSeverity;
    }

    /**
     * Creates a child logger scoped to a dotted sub-component with merged correlation context.
     *
     * @param subComponent child component suffix
     * @param extraContext additional correlation context
     * @return scoped child logger
     */
    public Logger child(String subComponent, LogContext extraContext) {
        String nextComponent = this.component.isEmpty()
                ? subComponent
                : this.component + "." + subComponent;
        return new Logger(this.config, nextComponent, this.sinks, this.context.merge(extraContext),
                this.pid, this.host, this.build);
    }

    /**
     * Creates a sibling logger on the same component with merged correlation context.
     *
     * @param extraContext additional correlation context
     * @return logger carrying merged context
     */
    public Logger withContext(LogContext extraContext) {
        return new Logger(this.config, this.component, this.sinks, this.context.merge(extraContext),
                this.pid, this.host, this.build);
    }

    /**
     * Emits a structured log record when {@code level} meets this logger's threshold.
     *
     * @param level severity level
     * @param event low-cardinality machine event key
     * @param message concise summary message
     * @param fields optional primitive attributes
     * @param error optional structured failure detail
     */
    public void log(LogLevel level, String event, String message, Map<String, Object> fields,
            LogError error) {
        if (!isEnabled(level)) {
            return;
        }
        LogRecord record = new LogRecord(LogRecord.SCHEMA_VERSION, Instant.now(), level,
                this.config.service(), this.component, event, message, this.pid, this.host,
                this.build, this.context, fields, error);
        String jsonLine = JsonLogEncoder.encode(record);
        for (LogSink sink : this.sinks) {
            sink.write(record, jsonLine);
        }
    }

    /**
     * Emits a trace-level event.
     *
     * @param event machine event key
     * @param message summary message
     * @param fields optional attributes
     */
    public void trace(String event, String message, Map<String, Object> fields) {
        log(LogLevel.TRACE, event, message, fields, null);
    }

    /**
     * Emits a debug-level event.
     *
     * @param event machine event key
     * @param message summary message
     * @param fields optional attributes
     */
    public void debug(String event, String message, Map<String, Object> fields) {
        log(LogLevel.DEBUG, event, message, fields, null);
    }

    /**
     * Emits an informational event.
     *
     * @param event machine event key
     * @param message summary message
     * @param fields optional attributes
     */
    public void info(String event, String message, Map<String, Object> fields) {
        log(LogLevel.INFO, event, message, fields, null);
    }

    /**
     * Emits a warning event.
     *
     * @param event machine event key
     * @param message summary message
     * @param fields optional attributes
     */
    public void warn(String event, String message, Map<String, Object> fields) {
        log(LogLevel.WARN, event, message, fields, null);
    }

    /**
     * Emits an error event carrying a converted {@link Throwable}.
     *
     * @param event machine event key
     * @param message summary message
     * @param throwable thrown error or exception, possibly {@code null}
     * @param fields optional attributes
     */
    public void error(String event, String message, Throwable throwable,
            Map<String, Object> fields) {
        LogError error = throwable != null ? LogError.fromThrowable(throwable) : null;
        log(LogLevel.ERROR, event, message, fields, error);
    }

    /**
     * Emits a fatal error event carrying a converted {@link Throwable}.
     *
     * @param event machine event key
     * @param message summary message
     * @param throwable thrown error or exception, possibly {@code null}
     * @param fields optional attributes
     */
    public void fatal(String event, String message, Throwable throwable,
            Map<String, Object> fields) {
        LogError error = throwable != null ? LogError.fromThrowable(throwable) : null;
        log(LogLevel.FATAL, event, message, fields, error);
    }

    /** Flushes all attached sinks. */
    public void flush() {
        for (LogSink sink : this.sinks) {
            sink.flush();
        }
    }

    /** Flushes and closes all attached sinks. */
    @Override
    public void close() {
        for (LogSink sink : this.sinks) {
            sink.close();
        }
    }

    private static String resolveHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException ignored) {
            return "unknown";
        }
    }
}
