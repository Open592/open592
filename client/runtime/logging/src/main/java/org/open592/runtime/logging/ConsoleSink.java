package org.open592.runtime.logging;

import java.io.PrintStream;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;

/** Console log sink writing either pretty-formatted lines or raw NDJSON to standard error. */
public final class ConsoleSink implements LogSink {

    private final ConsoleLogMode mode;
    private final PrintStream stream;

    /**
     * Creates a console sink writing to {@code System.err}.
     *
     * @param mode console rendering mode
     */
    public ConsoleSink(ConsoleLogMode mode) {
        this(mode, System.err);
    }

    /**
     * Creates a console sink writing to a supplied {@link PrintStream}.
     *
     * @param mode console rendering mode
     * @param stream destination print stream
     */
    public ConsoleSink(ConsoleLogMode mode, PrintStream stream) {
        this.mode = Objects.requireNonNull(mode, "mode");
        this.stream = Objects.requireNonNull(stream, "stream");
    }

    /** {@inheritDoc} */
    @Override
    public void write(LogRecord record, String jsonLine) {
        if (this.mode == ConsoleLogMode.OFF) {
            return;
        }
        if (this.mode == ConsoleLogMode.JSON) {
            this.stream.println(jsonLine);
            return;
        }
        String levelLabel = String.format(Locale.ROOT, "%-5s",
                record.level().label().toUpperCase(Locale.ROOT));
        StringBuilder line = new StringBuilder(160);
        line.append(DateTimeFormatter.ISO_INSTANT.format(record.timestamp())).append(' ')
                .append(levelLabel).append(" [").append(record.service()).append('/')
                .append(record.component()).append("] ").append(record.event()).append(": ")
                .append(record.message());
        if (record.error() != null) {
            line.append(" error=").append(record.error().type()).append(':')
                    .append(record.error().message());
        }
        this.stream.println(line);
    }

    /** {@inheritDoc} */
    @Override
    public void flush() {
        this.stream.flush();
    }

    /** {@inheritDoc} */
    @Override
    public void close() {
        this.stream.flush();
    }
}
