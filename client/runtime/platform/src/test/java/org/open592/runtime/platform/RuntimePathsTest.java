package org.open592.runtime.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests for {@link RuntimePaths}. */
public final class RuntimePathsTest {

    /**
     * Verifies OS-specific path layouts across Windows, macOS, Linux XDG, and explicit override.
     *
     * @param tempDir temporary test directory
     */
    @Test
    public void resolvesPlatformAppropriatePathsAndOverride(@TempDir Path tempDir) {
        HostPlatform win = HostPlatform.parse("Windows 11", "amd64", "10.0", 27);
        Path localAppData = tempDir.resolve("LocalAppData");
        RuntimePaths winPaths = RuntimePaths.resolve(win,
                Map.of("LOCALAPPDATA", localAppData.toString()), tempDir);
        assertEquals(localAppData.resolve("open592").normalize(), winPaths.dataDir());
        assertEquals(localAppData.resolve("open592").resolve("cache").normalize(),
                winPaths.cacheDir());

        HostPlatform mac = HostPlatform.parse("Mac OS X", "aarch64", "15.0", 27);
        RuntimePaths macPaths = RuntimePaths.resolve(mac, Map.of(), tempDir);
        assertEquals(tempDir.resolve("Library").resolve("Application Support").resolve("open592")
                .normalize(), macPaths.dataDir());
        assertEquals(tempDir.resolve("Library").resolve("Caches").resolve("open592").normalize(),
                macPaths.cacheDir());

        HostPlatform linux = HostPlatform.parse("Linux", "x86_64", "6.8", 27);
        Path xdgData = tempDir.resolve("xdg-data");
        Path xdgCache = tempDir.resolve("xdg-cache");
        RuntimePaths linuxPaths = RuntimePaths.resolve(linux,
                Map.of("XDG_DATA_HOME", xdgData.toString(), "XDG_CACHE_HOME", xdgCache.toString()),
                tempDir);
        assertEquals(xdgData.resolve("open592").normalize(), linuxPaths.dataDir());
        assertEquals(xdgCache.resolve("open592").normalize(), linuxPaths.cacheDir());

        Path overrideDir = tempDir.resolve("custom-data");
        RuntimePaths overridden = RuntimePaths.resolve(linux,
                Map.of(RuntimePaths.DATA_DIR_ENV, overrideDir.toString()), tempDir);
        assertEquals(overrideDir.normalize(), overridden.dataDir());
        assertEquals(overrideDir.resolve("cache").normalize(), overridden.cacheDir());
    }

    /**
     * Verifies legacy {@code .jagex_cache_32} directory discovery under user home.
     *
     * @param homeDir temporary user home directory
     * @throws Exception if test directory creation fails
     */
    @Test
    public void discoversLegacyJagexCacheDirectory(@TempDir Path homeDir) throws Exception {
        assertTrue(RuntimePaths.discoverLegacyCacheDir(homeDir, 32).isEmpty());
        Path legacyDir = Files.createDirectories(homeDir.resolve(".jagex_cache_32"));
        assertEquals(legacyDir.toAbsolutePath().normalize(),
                RuntimePaths.discoverLegacyCacheDir(homeDir, 32).orElseThrow());
    }
}
