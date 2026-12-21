package org.open592.runtime.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests for the Java 27 structured logging library. */
public final class LoggingTest {

    /** Verifies longest-prefix component level overrides and correlation propagation. */
    @Test
    public void appliesPrefixOverridesAndCorrelationContext() {
        LogConfig config = new LogConfig("client", LogLevel.WARN,
                Map.of("runtime", LogLevel.INFO, "runtime.applet", LogLevel.TRACE), null,
                LogConfig.DEFAULT_MAX_BYTES, LogConfig.DEFAULT_MAX_FILES, ConsoleLogMode.OFF);
        MemorySink sink = new MemorySink();
        Logger root = new Logger(config, "runtime", List.of(sink), LogContext.EMPTY, 99L, "host");
        Logger applet = root.child("applet", new LogContext("trace-1", "sess-1", 12L));

        root.debug("runtime.skip", "Filtered at info.", Map.of());
        applet.trace("applet.init", "Initialized surface.", Map.of("width", 765));

        assertEquals(1, sink.records().size());
        String json = sink.lines().getFirst();
        assertTrue(json.contains("\"schema\":1"));
        assertTrue(json.contains("\"service\":\"client\""));
        assertTrue(json.contains("\"component\":\"runtime.applet\""));
        assertTrue(json.contains("\"severity\":1"));
        assertTrue(json.contains("\"trace_id\":\"trace-1\""));
        assertTrue(json.contains("\"session_id\":\"sess-1\""));
        assertTrue(json.contains("\"tick\":12"));
        assertTrue(json.contains("\"width\":765"));
    }

    /**
     * Verifies rotating file sink splits NDJSON logs cleanly at configured byte bounds.
     *
     * @param tempDir temporary test log directory
     * @throws IOException if file creation fails
     */
    @Test
    public void rotatesNdjsonFilesWhenMaxBytesExceeded(@TempDir Path tempDir) throws IOException {
        LogConfig config = new LogConfig("client", LogLevel.INFO, Map.of(), tempDir, 240L, 2,
                ConsoleLogMode.OFF);
        try (Logger logger = Logger.create(config, "lifecycle")) {
            for (int index = 0; index < 8; index++) {
                logger.info("frame.render", "Rendered frame.", Map.of("frame", index));
            }
        }

        assertTrue(Files.exists(tempDir.resolve("client.ndjson")));
        assertTrue(Files.exists(tempDir.resolve("client.1.ndjson")));
        assertTrue(Files.exists(tempDir.resolve("client.2.ndjson")));
        assertFalse(Files.exists(tempDir.resolve("client.3.ndjson")));
    }

    /** Verifies lifecycle helper emits standard start, failure, and stop events. */
    @Test
    public void emitsStandardLifecycleEvents() {
        LogConfig config = new LogConfig("client-pipeline", LogLevel.INFO, Map.of(), null,
                LogConfig.DEFAULT_MAX_BYTES, LogConfig.DEFAULT_MAX_FILES, ConsoleLogMode.OFF);
        MemorySink sink = new MemorySink();
        Logger logger = new Logger(config, "lifecycle", List.of(sink), LogContext.EMPTY, 1L,
                "host");

        ServiceLifecycle lifecycle = new ServiceLifecycle(logger, Map.of("stage", "init"));
        lifecycle.markStarted(Map.of());
        lifecycle.markFailed(new IllegalStateException("broken"), Map.of());
        lifecycle.stop("complete", Map.of());

        List<String> events = sink.records().stream().map(LogRecord::event).toList();
        assertEquals(List.of("service.starting", "service.started", "service.failed",
                "service.stopping", "service.stopped"), events);
        assertEquals("broken", sink.records().get(2).error().message());
    }

    /** Verifies bundled build metadata and JSON serialization for clean and dirty builds. */
    @Test
    public void embedsBuildMetadataInRecordsAndJson() {
        BuildInfo bundled = BuildInfo.current();
        assertEquals("0.0.1", bundled.version());
        assertTrue(bundled.commit().matches("[0-9a-f]{40}"));
        if (bundled.dirty()) {
            assertTrue(bundled.dirtyHash() != null && bundled.dirtyHash().matches("[0-9a-f]{64}"));
        } else {
            assertNull(bundled.dirtyHash());
        }

        Properties props = new Properties();
        props.setProperty("version", "0.0.1");
        props.setProperty("commit", "0123456789abcdef0123456789abcdef01234567");
        props.setProperty("dirty", "true");
        props.setProperty("dirty_hash", "a".repeat(64));
        BuildInfo dirtyBuild = BuildInfo.fromProperties(props);
        assertEquals("0.0.1+0123456789ab.dirty.aaaaaaaaaaaa", dirtyBuild.displayTag());

        BuildInfo cleanBuild = new BuildInfo("0.0.1", "0123456789abcdef0123456789abcdef01234567",
                false, null);
        assertEquals("0.0.1+0123456789ab", cleanBuild.displayTag());

        LogConfig config = new LogConfig("client", LogLevel.INFO, Map.of(), null,
                LogConfig.DEFAULT_MAX_BYTES, LogConfig.DEFAULT_MAX_FILES, ConsoleLogMode.OFF);
        MemorySink sink = new MemorySink();
        new Logger(config, "lifecycle", List.of(sink), LogContext.EMPTY, 1L, "host", cleanBuild)
                .info("build.clean", "Clean build.", Map.of());
        new Logger(config, "lifecycle", List.of(sink), LogContext.EMPTY, 1L, "host", dirtyBuild)
                .child("sub", LogContext.EMPTY).info("build.dirty", "Dirty build.", Map.of());

        assertTrue(sink.lines().get(0).contains("\"build\":{\"version\":\"0.0.1\",\"commit\":"
                + "\"0123456789abcdef0123456789abcdef01234567\",\"dirty\":false}"));
        assertFalse(sink.lines().get(0).contains("dirty_hash"));
        assertTrue(sink.lines().get(1)
                .contains("\"dirty\":true,\"dirty_hash\":\"" + "a".repeat(64) + "\"}"));
    }
}
