package org.open592.runtime.logging;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Standardized lifecycle helper emitting startup, uptime, failure, and shutdown records. */
public final class ServiceLifecycle {

    private final Logger logger;
    private final long startNanos;
    private long startedNanos;

    /**
     * Begins tracking service startup and emits {@code service.starting}.
     *
     * @param logger service lifecycle logger
     * @param metadata additional startup attributes
     */
    public ServiceLifecycle(Logger logger, Map<String, Object> metadata) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.startNanos = System.nanoTime();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("java_version", System.getProperty("java.version", "unknown"));
        fields.put("os_name", System.getProperty("os.name", "unknown"));
        fields.put("os_arch", System.getProperty("os.arch", "unknown"));
        if (metadata != null) {
            fields.putAll(metadata);
        }
        this.logger.info("service.starting", "Service starting.", fields);
    }

    /**
     * Marks startup complete and emits {@code service.started} with {@code duration_ms}.
     *
     * @param metadata additional readiness attributes
     */
    public void markStarted(Map<String, Object> metadata) {
        this.startedNanos = System.nanoTime();
        double durationMs = (this.startedNanos - this.startNanos) / 1_000_000.0;
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("duration_ms", Math.round(durationMs * 1000.0) / 1000.0);
        if (metadata != null) {
            fields.putAll(metadata);
        }
        this.logger.info("service.started", "Service started.", fields);
    }

    /**
     * Emits {@code service.failed} with structured error detail and flushes all sinks.
     *
     * @param throwable fatal failure cause
     * @param metadata additional context attributes
     */
    public void markFailed(Throwable throwable, Map<String, Object> metadata) {
        this.logger.fatal("service.failed", "Service encountered a fatal error.", throwable,
                metadata);
        this.logger.flush();
    }

    /**
     * Emits {@code service.stopping} and {@code service.stopped}, then closes all sinks.
     *
     * @param reason shutdown trigger reason
     * @param metadata additional shutdown attributes
     */
    public void stop(String reason, Map<String, Object> metadata) {
        Map<String, Object> stoppingFields = new LinkedHashMap<>();
        stoppingFields.put("reason", reason);
        if (metadata != null) {
            stoppingFields.putAll(metadata);
        }
        this.logger.info("service.stopping", "Service stopping.", stoppingFields);

        long reference = this.startedNanos != 0L ? this.startedNanos : this.startNanos;
        double uptimeMs = (System.nanoTime() - reference) / 1_000_000.0;
        Map<String, Object> stoppedFields = new LinkedHashMap<>();
        stoppedFields.put("reason", reason);
        stoppedFields.put("uptime_ms", Math.round(uptimeMs * 1000.0) / 1000.0);
        this.logger.info("service.stopped", "Service stopped.", stoppedFields);
        this.logger.close();
    }
}
