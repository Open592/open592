package org.open592.runtime.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.open592.runtime.logging.ConsoleLogMode;
import org.open592.runtime.logging.LogConfig;
import org.open592.runtime.logging.LogContext;
import org.open592.runtime.logging.LogLevel;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.logging.MemorySink;

/** Unit tests for {@link NativeLibraryResolver}. */
public final class NativeLibraryResolverTest {

    /**
     * Verifies target-keyed resolution, SHA-256 verification, idempotency, and logging.
     *
     * @param tempDir temporary test directory
     * @throws Exception if test file I/O fails
     */
    @Test
    public void resolvesVerifiesAndLoadsIdempotently(@TempDir Path tempDir) throws Exception {
        HostPlatform platform = HostPlatform.parse("Windows 11", "amd64", "10.0", 27);
        Path targetDir = tempDir.resolve("windows-x86_64");
        Files.createDirectories(targetDir);
        Path dll = targetDir.resolve("jaggl.dll");
        Files.writeString(dll, "fake-native-payload", StandardCharsets.UTF_8);
        String expectedHash = NativeLibraryResolver.sha256Hex(dll);

        MemorySink sink = new MemorySink();
        Logger logger = createLogger(sink);
        List<String> loadedPaths = new ArrayList<>();
        AtomicInteger jawtLoads = new AtomicInteger();

        NativeLibraryResolver resolver = NativeLibraryResolver.builder(platform)
                .addSearchDirectory(tempDir)
                .expectedSha256("windows-x86_64/jaggl.dll", expectedHash)
                .systemLoader(loadedPaths::add).jawtLoader(jawtLoads::incrementAndGet)
                .logger(logger).build();

        resolver.loadJawtIfRequired();
        resolver.loadJawtIfRequired();
        assertEquals(1, jawtLoads.get());

        NativeLibraryResolver.ResolutionResult first = resolver.load("jaggl");
        assertTrue(first.digestChecked());
        assertFalse(first.alreadyLoaded());
        assertEquals(dll.toAbsolutePath().normalize(), first.resolvedPath());
        assertEquals(List.of(dll.toAbsolutePath().normalize().toString()), loadedPaths);

        NativeLibraryResolver.ResolutionResult second = resolver.load("jaggl");
        assertTrue(second.alreadyLoaded());
        assertEquals(1, loadedPaths.size());
        assertTrue(sink.records().stream()
                .anyMatch(record -> "runtime.natives".equals(record.component())
                        && "native.load.complete".equals(record.event())));
    }

    /**
     * Verifies SHA-256 mismatch and missing libraries fail with categorized exceptions.
     *
     * @param tempDir temporary test directory
     * @throws Exception if test file I/O fails
     */
    @Test
    public void rejectsTamperedAndMissingLibraries(@TempDir Path tempDir) throws Exception {
        HostPlatform platform = HostPlatform.parse("Linux", "x86_64", "6.8", 27);
        Path soFile = tempDir.resolve("libjagmisc.so");
        Files.writeString(soFile, "tampered-bytes", StandardCharsets.UTF_8);

        NativeLibraryResolver resolver = NativeLibraryResolver.builder(platform)
                .addSearchDirectory(tempDir)
                .expectedSha256("jagmisc",
                        "0000000000000000000000000000000000000000000000000000000000000000")
                .systemLoader(path -> {
                }).build();

        NativeLoadException mismatch = assertThrows(NativeLoadException.class,
                () -> resolver.load("jagmisc"));
        assertEquals(NativeLoadException.Reason.DIGEST_MISMATCH, mismatch.reason());

        NativeLoadException missing = assertThrows(NativeLoadException.class,
                () -> resolver.load("sw3d"));
        assertEquals(NativeLoadException.Reason.NOT_FOUND, missing.reason());
    }

    /**
     * Verifies macOS skips explicit jawt preloading.
     *
     * @param tempDir temporary test directory
     */
    @Test
    public void skipsJawtOnMacOs(@TempDir Path tempDir) {
        HostPlatform mac = HostPlatform.parse("Mac OS X", "aarch64", "15.2", 27);
        AtomicInteger jawtLoads = new AtomicInteger();
        NativeLibraryResolver resolver = NativeLibraryResolver.builder(mac)
                .addSearchDirectory(tempDir).jawtLoader(jawtLoads::incrementAndGet).build();
        resolver.loadJawtIfRequired();
        assertEquals(0, jawtLoads.get());
    }

    private static Logger createLogger(MemorySink sink) {
        LogConfig config = new LogConfig("client", LogLevel.DEBUG, Map.of(), null,
                LogConfig.DEFAULT_MAX_BYTES, 0, ConsoleLogMode.OFF);
        return new Logger(config, "", List.of(sink), LogContext.EMPTY, 1L, "test-host");
    }
}
