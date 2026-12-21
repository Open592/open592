package org.open592.runtime.logging;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** In-memory log sink capturing structured records and encoded JSON lines for unit tests. */
public final class MemorySink implements LogSink {

    private final List<LogRecord> records = new CopyOnWriteArrayList<>();
    private final List<String> lines = new CopyOnWriteArrayList<>();

    /** Creates an empty in-memory sink. */
    public MemorySink() {
    }

    /**
     * Returns an unmodifiable snapshot of captured {@link LogRecord} instances.
     *
     * @return captured log records
     */
    public List<LogRecord> records() {
        return List.copyOf(this.records);
    }

    /**
     * Returns an unmodifiable snapshot of captured NDJSON lines.
     *
     * @return captured JSON lines
     */
    public List<String> lines() {
        return List.copyOf(this.lines);
    }

    /** {@inheritDoc} */
    @Override
    public void write(LogRecord record, String jsonLine) {
        this.records.add(record);
        this.lines.add(jsonLine);
    }

    /** {@inheritDoc} */
    @Override
    public void flush() {
    }

    /** {@inheritDoc} */
    @Override
    public void close() {
    }
}
