package org.open592.runtime.logging;

/**
 * Optional cross-service correlation context attached to emitted log records.
 *
 * @param traceId distributed trace identifier, or {@code null}
 * @param sessionId player or connection session identifier, or {@code null}
 * @param tick monotonic server tick or client frame index, or {@code null}
 */
public record LogContext(String traceId, String sessionId, Long tick) {

    /** Empty correlation context with no attached identifiers. */
    public static final LogContext EMPTY = new LogContext(null, null, null);

    /**
     * Merges non-null values from {@code overlay} onto this context.
     *
     * @param overlay additional context fields
     * @return merged correlation context
     */
    public LogContext merge(LogContext overlay) {
        if (overlay == null) {
            return this;
        }
        return new LogContext(overlay.traceId != null ? overlay.traceId : this.traceId,
                overlay.sessionId != null ? overlay.sessionId : this.sessionId,
                overlay.tick != null ? overlay.tick : this.tick);
    }
}
