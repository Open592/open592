package org.open592.runtime.platform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * OS-appropriate user data, cache, log, and native library directory resolver with explicit
 * {@code OPEN592_DATA_DIR} override and legacy {@code .jagex_cache_32} discovery support.
 */
public final class RuntimePaths {

    /** Environment variable overriding the root Open592 user data directory. */
    public static final String DATA_DIR_ENV = "OPEN592_DATA_DIR";

    /** System property overriding the root Open592 user data directory when env is unset. */
    public static final String DATA_DIR_PROPERTY = "open592.dataDir";

    private static final String APP_DIR_NAME = "open592";

    private final Path dataDir;
    private final Path cacheDir;
    private final Path logsDir;
    private final Path nativesDir;
    private final Path preferencesDir;
    private final Path userHome;

    private RuntimePaths(Path dataDir, Path cacheDir, Path userHome) {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir").toAbsolutePath().normalize();
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir").toAbsolutePath().normalize();
        this.logsDir = this.dataDir.resolve("logs");
        this.nativesDir = this.dataDir.resolve("natives");
        this.preferencesDir = this.dataDir.resolve("preferences");
        this.userHome = Objects.requireNonNull(userHome, "userHome").toAbsolutePath().normalize();
    }

    /**
     * Detects standard runtime paths for the current host platform, environment variables, and user
     * home directory.
     *
     * @return resolved runtime paths
     */
    public static RuntimePaths detect() {
        String propertyOverride = System.getProperty(DATA_DIR_PROPERTY);
        Map<String, String> env = System.getenv();
        Path home = Path.of(System.getProperty("user.home", "."));
        if (propertyOverride != null && !propertyOverride.isBlank()
                && (env.get(DATA_DIR_ENV) == null || env.get(DATA_DIR_ENV).isBlank())) {
            Path override = Path.of(propertyOverride.trim());
            return new RuntimePaths(override, override.resolve("cache"), home);
        }
        return resolve(HostPlatform.detect(), env, home);
    }

    /**
     * Resolves OS-appropriate directories from explicit inputs without inspecting global state.
     *
     * @param platform normalized host platform
     * @param env environment variable map
     * @param userHome user home directory
     * @return resolved runtime paths
     */
    public static RuntimePaths resolve(HostPlatform platform, Map<String, String> env,
            Path userHome) {
        Objects.requireNonNull(platform, "platform");
        Objects.requireNonNull(env, "env");
        Objects.requireNonNull(userHome, "userHome");

        String explicitOverride = env.get(DATA_DIR_ENV);
        if (explicitOverride != null && !explicitOverride.isBlank()) {
            Path root = Path.of(explicitOverride.trim());
            return new RuntimePaths(root, root.resolve("cache"), userHome);
        }

        return switch (platform.os()) {
            case WINDOWS -> resolveWindows(env, userHome);
            case MACOS -> resolveMacOs(userHome);
            case LINUX -> resolveLinux(env, userHome);
        };
    }

    /**
     * Returns the root user data directory.
     *
     * @return root data directory
     */
    public Path dataDir() {
        return this.dataDir;
    }

    /**
     * Returns the OS-appropriate cache directory.
     *
     * @return cache directory
     */
    public Path cacheDir() {
        return this.cacheDir;
    }

    /**
     * Returns the structured NDJSON log output directory.
     *
     * @return log directory
     */
    public Path logsDir() {
        return this.logsDir;
    }

    /**
     * Returns the default local native shared library directory.
     *
     * @return native library directory
     */
    public Path nativesDir() {
        return this.nativesDir;
    }

    /**
     * Returns the preferences storage directory.
     *
     * @return preferences directory
     */
    public Path preferencesDir() {
        return this.preferencesDir;
    }

    /**
     * Resolves a cache store subdirectory for a given mode store ID and game subdirectory.
     *
     * @param storeId revision 592 store identifier (typically {@code 32} for live)
     * @param gameSubdir logical game subdirectory (for example {@code "runescape"})
     * @return resolved store directory path
     */
    public Path cacheStoreDir(int storeId, String gameSubdir) {
        Path base = this.cacheDir.resolve("store_" + storeId);
        if (gameSubdir == null || gameSubdir.isBlank()) {
            return base;
        }
        return base.resolve(gameSubdir.trim());
    }

    /**
     * Resolves the revision 592 preferences filename inside {@link #preferencesDir()}.
     *
     * @param gameName game identifier (for example {@code "runescape"})
     * @param storeId store identifier ({@code 33} for rc, {@code 34} for wip, otherwise live)
     * @return preferences file path
     */
    public Path preferencesFile(String gameName, int storeId) {
        String safeGame = gameName == null || gameName.isBlank() ? "runescape" : gameName.trim();
        String suffix = switch (storeId) {
            case 33 -> "_rc";
            case 34 -> "_wip";
            default -> "";
        };
        return this.preferencesDir.resolve("jagex_" + safeGame + "_preferences" + suffix + ".dat");
    }

    /**
     * Ensures that the data, cache, logs, natives, and preferences directories exist on disk.
     *
     * @throws IOException if creating any directory fails
     */
    public void ensureDirectories() throws IOException {
        Files.createDirectories(this.dataDir);
        Files.createDirectories(this.cacheDir);
        Files.createDirectories(this.logsDir);
        Files.createDirectories(this.nativesDir);
        Files.createDirectories(this.preferencesDir);
    }

    /**
     * Discovers existing legacy Jagex cache directories (such as {@code .jagex_cache_32} or
     * {@code .file_store_32}) under the configured user home directory for explicit read-only
     * import without writing to legacy system roots.
     *
     * @param storeId legacy store identifier (typically {@code 32})
     * @return ordered list of existing legacy cache directories
     */
    public List<Path> discoverLegacyCacheDirs(int storeId) {
        return discoverLegacyCacheDirs(this.userHome, storeId);
    }

    /**
     * Discovers the first existing legacy cache directory under {@code homeDir} for explicit
     * import.
     *
     * @param homeDir user home directory to inspect
     * @param storeId legacy store identifier (typically {@code 32})
     * @return optional first existing legacy cache directory
     */
    public static Optional<Path> discoverLegacyCacheDir(Path homeDir, int storeId) {
        List<Path> found = discoverLegacyCacheDirs(homeDir, storeId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.getFirst());
    }

    /**
     * Discovers all existing legacy Jagex cache directories under {@code homeDir}.
     *
     * @param homeDir user home directory to inspect
     * @param storeId legacy store identifier (typically {@code 32})
     * @return immutable list of existing directories
     */
    public static List<Path> discoverLegacyCacheDirs(Path homeDir, int storeId) {
        Objects.requireNonNull(homeDir, "homeDir");
        List<Path> candidates = List.of(homeDir.resolve(".jagex_cache_" + storeId),
                homeDir.resolve(".file_store_" + storeId),
                homeDir.resolve("jagexcache").resolve("runescape"));
        List<Path> existing = new ArrayList<>();
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                existing.add(candidate.toAbsolutePath().normalize());
            }
        }
        return List.copyOf(existing);
    }

    private static RuntimePaths resolveWindows(Map<String, String> env, Path userHome) {
        String localAppData = env.get("LOCALAPPDATA");
        String appData = env.get("APPDATA");
        Path base;
        if (localAppData != null && !localAppData.isBlank()) {
            base = Path.of(localAppData.trim()).resolve(APP_DIR_NAME);
        } else if (appData != null && !appData.isBlank()) {
            base = Path.of(appData.trim()).resolve(APP_DIR_NAME);
        } else {
            base = userHome.resolve("AppData").resolve("Local").resolve(APP_DIR_NAME);
        }
        return new RuntimePaths(base, base.resolve("cache"), userHome);
    }

    private static RuntimePaths resolveMacOs(Path userHome) {
        Path data = userHome.resolve("Library").resolve("Application Support")
                .resolve(APP_DIR_NAME);
        Path cache = userHome.resolve("Library").resolve("Caches").resolve(APP_DIR_NAME);
        return new RuntimePaths(data, cache, userHome);
    }

    private static RuntimePaths resolveLinux(Map<String, String> env, Path userHome) {
        String xdgData = env.get("XDG_DATA_HOME");
        Path dataBase = xdgData != null && !xdgData.isBlank()
                ? Path.of(xdgData.trim())
                : userHome.resolve(".local").resolve("share");
        String xdgCache = env.get("XDG_CACHE_HOME");
        Path cacheBase = xdgCache != null && !xdgCache.isBlank()
                ? Path.of(xdgCache.trim())
                : userHome.resolve(".cache");
        return new RuntimePaths(dataBase.resolve(APP_DIR_NAME), cacheBase.resolve(APP_DIR_NAME),
                userHome);
    }
}
