package org.open592.runtime.logging;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/** Thread-safe, size-based rotating NDJSON file sink compatible with Windows, Linux, and macOS. */
public final class RotatingFileSink implements LogSink {

    private final Path activePath;
    private final long maxBytes;
    private final int maxFiles;
    private final ReentrantLock lock = new ReentrantLock();
    private OutputStream output;
    private long currentSize;

    /**
     * Opens or creates the active NDJSON file under {@code logDir}.
     *
     * @param logDir directory storing active and rotated NDJSON files
     * @param service base filename stem without extension
     * @param maxBytes size threshold in bytes before rotating
     * @param maxFiles maximum rotated backup files to retain
     * @throws IOException if directory creation or opening the file fails
     */
    public RotatingFileSink(Path logDir, String service, long maxBytes, int maxFiles)
            throws IOException {
        Objects.requireNonNull(logDir, "logDir");
        Objects.requireNonNull(service, "service");
        if (maxBytes <= 0L) {
            throw new IllegalArgumentException("maxBytes must be positive.");
        }
        if (maxFiles < 0) {
            throw new IllegalArgumentException("maxFiles must be non-negative.");
        }
        Files.createDirectories(logDir);
        this.activePath = logDir.resolve(service + ".ndjson");
        this.maxBytes = maxBytes;
        this.maxFiles = maxFiles;
        openActiveFile();
    }

    /**
     * Returns the path to the currently active NDJSON file.
     *
     * @return active NDJSON file path
     */
    public Path activePath() {
        return this.activePath;
    }

    /** {@inheritDoc} */
    @Override
    public void write(LogRecord record, String jsonLine) {
        byte[] payload = (jsonLine + "\n").getBytes(StandardCharsets.UTF_8);
        this.lock.lock();
        try {
            if (this.currentSize > 0L && this.currentSize + payload.length > this.maxBytes) {
                rotate();
            }
            if (this.output == null) {
                openActiveFile();
            }
            this.output.write(payload);
            this.currentSize += payload.length;
            if (record.level().severity() >= LogLevel.ERROR.severity()) {
                this.output.flush();
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } finally {
            this.lock.unlock();
        }
    }

    /** {@inheritDoc} */
    @Override
    public void flush() {
        this.lock.lock();
        try {
            if (this.output != null) {
                this.output.flush();
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } finally {
            this.lock.unlock();
        }
    }

    /** {@inheritDoc} */
    @Override
    public void close() {
        this.lock.lock();
        try {
            closeActiveFile();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } finally {
            this.lock.unlock();
        }
    }

    private void openActiveFile() throws IOException {
        this.currentSize = Files.exists(this.activePath) ? Files.size(this.activePath) : 0L;
        OutputStream raw = Files.newOutputStream(this.activePath, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        this.output = new BufferedOutputStream(raw, 8192);
    }

    private void closeActiveFile() throws IOException {
        if (this.output != null) {
            try {
                this.output.flush();
            } finally {
                OutputStream stream = this.output;
                this.output = null;
                stream.close();
            }
        }
    }

    private Path rotatedPath(int index) {
        String name = this.activePath.getFileName().toString();
        String stem = name.substring(0, name.length() - ".ndjson".length());
        return this.activePath.resolveSibling(stem + "." + index + ".ndjson");
    }

    private void rotate() throws IOException {
        closeActiveFile();
        if (this.maxFiles == 0) {
            Files.deleteIfExists(this.activePath);
            openActiveFile();
            return;
        }
        Files.deleteIfExists(rotatedPath(this.maxFiles));
        for (int index = this.maxFiles - 1; index >= 1; index--) {
            Path source = rotatedPath(index);
            Path destination = rotatedPath(index + 1);
            if (Files.exists(source)) {
                Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        if (Files.exists(this.activePath)) {
            Files.move(this.activePath, rotatedPath(1), StandardCopyOption.REPLACE_EXISTING);
        }
        openActiveFile();
    }
}
