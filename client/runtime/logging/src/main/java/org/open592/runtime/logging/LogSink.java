package org.open592.runtime.logging;

/** Output destination receiving structured {@link LogRecord} entries and encoded NDJSON lines. */
public interface LogSink extends AutoCloseable {

    /**
     * Writes a single structured log record to this sink.
     *
     * @param record structured record metadata
     * @param jsonLine pre-encoded RFC 8259 JSON line without trailing newline
     */
    void write(LogRecord record, String jsonLine);

    /** Flushes buffered output to underlying storage. */
    void flush();

    /** Flushes and releases resources held by this sink. */
    @Override
    void close();
}
