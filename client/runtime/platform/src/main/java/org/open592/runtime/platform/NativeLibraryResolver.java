package org.open592.runtime.platform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.open592.runtime.logging.ConsoleLogMode;
import org.open592.runtime.logging.LogConfig;
import org.open592.runtime.logging.LogContext;
import org.open592.runtime.logging.LogLevel;
import org.open592.runtime.logging.Logger;

/**
 * Target-keyed native shared library resolver and loader performing explicit SHA-256 verification,
 * idempotent same-loader loading via {@link System#load(String)}, and structured
 * {@code runtime.natives} diagnostics.
 */
public final class NativeLibraryResolver {

    /**
     * Outcome of resolving, verifying, and optionally loading a native shared library.
     *
     * @param logicalName logical native library name (for example {@code "jaggl"})
     * @param targetKey canonical {@code <os>-<arch>} target key
     * @param resolvedPath absolute normalized path to the native shared library
     * @param sha256Hex lowercase 64-character SHA-256 digest of the library binary
     * @param digestChecked {@code true} when an expected SHA-256 entry was verified
     * @param alreadyLoaded {@code true} when this library was already loaded previously
     */
    public record ResolutionResult(String logicalName, String targetKey, Path resolvedPath,
            String sha256Hex, boolean digestChecked, boolean alreadyLoaded) {
    }

    private static final AtomicReference<NativeLibraryResolver> ACTIVE_RESOLVER = new AtomicReference<>();

    private final HostPlatform platform;
    private final List<Path> searchDirectories;
    private final Map<String, String> expectedDigests;
    private final Consumer<String> systemLoader;
    private final Runnable jawtLoader;
    private final Logger logger;
    private final Map<String, ResolutionResult> loadedByName = new ConcurrentHashMap<>();
    private final AtomicBoolean jawtLoaded = new AtomicBoolean(false);

    private NativeLibraryResolver(Builder builder) {
        this.platform = builder.platform;
        this.searchDirectories = List.copyOf(builder.searchDirectories);
        this.expectedDigests = Collections.unmodifiableMap(new LinkedHashMap<>(builder.digests));
        this.systemLoader = builder.systemLoader;
        this.jawtLoader = builder.jawtLoader;
        this.logger = builder.logger != null ? builder.logger : createFallbackLogger();
    }

    /**
     * Creates a new resolver builder initialized for the detected host platform.
     *
     * @return fresh resolver builder
     */
    public static Builder builder() {
        return new Builder(HostPlatform.detect());
    }

    /**
     * Creates a new resolver builder targeting an explicit {@link HostPlatform}.
     *
     * @param platform explicit target platform
     * @return fresh resolver builder
     */
    public static Builder builder(HostPlatform platform) {
        return new Builder(Objects.requireNonNull(platform, "platform"));
    }

    /**
     * Installs {@code resolver} as the process-wide resolver invoked by patched revision 592 native
     * loading hooks.
     *
     * @param resolver configured native library resolver
     */
    public static void installDefault(NativeLibraryResolver resolver) {
        ACTIVE_RESOLVER.set(Objects.requireNonNull(resolver, "resolver"));
    }

    /**
     * Returns the currently installed process-wide resolver, lazily initializing a default resolver
     * pointing at {@link RuntimePaths#detect()} when none was explicitly installed.
     *
     * @return active process-wide native library resolver
     */
    public static NativeLibraryResolver active() {
        NativeLibraryResolver current = ACTIVE_RESOLVER.get();
        if (current != null) {
            return current;
        }
        RuntimePaths paths = RuntimePaths.detect();
        NativeLibraryResolver fallback = builder(HostPlatform.detect())
                .addSearchDirectory(paths.nativesDir()).build();
        if (ACTIVE_RESOLVER.compareAndSet(null, fallback)) {
            return fallback;
        }
        return ACTIVE_RESOLVER.get();
    }

    /**
     * Static runtime hook replacing {@code client!fd.<init>} OS-sniffing {@code jaggl} loading.
     */
    public static void loadJaggl() {
        NativeLibraryResolver resolver = active();
        resolver.loadJawtIfRequired();
        resolver.load("jaggl");
    }

    /**
     * Static runtime hook replacing {@code SignLink} message 20 reflective {@code jagmisc} loading.
     */
    public static void loadJagmisc() {
        active().load("jagmisc");
    }

    /**
     * Static runtime hook replacing {@code SignLink} reflective {@code Runtime.load0} {@code sw3d}
     * loading.
     */
    public static void loadSw3d() {
        NativeLibraryResolver resolver = active();
        resolver.loadJawtIfRequired();
        resolver.load("sw3d");
    }

    /**
     * Static runtime hook replacing {@code SignLink} message 11 private
     * {@code ClassLoader.nativeLibraries} reflection during shutdown.
     */
    public static void unloadClientLibraries() {
        NativeLibraryResolver resolver = active();
        resolver.logger.info("native.unload.skipped",
                "Skipped legacy ClassLoader.nativeLibraries reflection; JVM manages library lifetime.",
                Map.of("target", resolver.platform.targetKey(), "loaded_count",
                        resolver.loadedByName.size()));
    }

    /**
     * Returns the target platform bound to this resolver.
     *
     * @return host platform descriptor
     */
    public HostPlatform platform() {
        return this.platform;
    }

    /**
     * Returns the ordered search directories consulted during resolution.
     *
     * @return immutable search directory list
     */
    public List<Path> searchDirectories() {
        return this.searchDirectories;
    }

    /**
     * Resolves a logical native library name against configured search directories, checking
     * target-keyed subdirectories ({@code
     *
    <dir>
     * /<os>-<arch>/<mapped>}) before flat entries ({@code
     *
    <dir>
     * /<mapped>}).
     *
     * @param logicalName logical library name without prefix or extension
     * @return absolute normalized path to the located shared library
     * @throws NativeLoadException if no matching file exists
     */
    public Path resolvePath(String logicalName) {
        String mappedFilename = this.platform.mapLibraryFilename(logicalName);
        String targetKey = this.platform.targetKey();
        List<Path> candidates = new ArrayList<>();
        for (Path directory : this.searchDirectories) {
            Path targetCandidate = directory.resolve(targetKey).resolve(mappedFilename)
                    .toAbsolutePath().normalize();
            candidates.add(targetCandidate);
            if (Files.isRegularFile(targetCandidate)) {
                return targetCandidate;
            }
            Path flatCandidate = directory.resolve(mappedFilename).toAbsolutePath().normalize();
            candidates.add(flatCandidate);
            if (Files.isRegularFile(flatCandidate)) {
                return flatCandidate;
            }
        }

        this.logger.warn("native.resolve.missing",
                "Native shared library not found in search paths.",
                Map.of("library", logicalName, "mapped_filename", mappedFilename, "target",
                        targetKey, "search_dir_count", this.searchDirectories.size()));
        throw new NativeLoadException(NativeLoadException.Reason.NOT_FOUND, logicalName, null,
                "Native library '" + logicalName + "' (" + mappedFilename
                        + ") not found for target " + targetKey + ". Searched: " + candidates);
    }

    /**
     * Resolves {@code logicalName} and verifies its SHA-256 digest when an expected digest is
     * configured.
     *
     * @param logicalName logical library name
     * @return verified resolution metadata
     * @throws NativeLoadException if resolution, I/O, or SHA-256 verification fails
     */
    public ResolutionResult verify(String logicalName) {
        Path resolved = resolvePath(logicalName);
        String actualDigest;
        try {
            actualDigest = sha256Hex(resolved);
        } catch (IOException exception) {
            this.logger.error("native.verify.io_error",
                    "Failed reading native library for hashing.", exception,
                    Map.of("library", logicalName, "path", resolved.toString(), "target",
                            this.platform.targetKey()));
            throw new NativeLoadException(NativeLoadException.Reason.IO_ERROR, logicalName,
                    resolved, "Failed to read native library " + resolved, exception);
        }

        String expectedDigest = lookupExpectedDigest(logicalName,
                resolved.getFileName().toString());
        boolean digestChecked = false;
        if (expectedDigest != null) {
            digestChecked = true;
            if (!expectedDigest.equalsIgnoreCase(actualDigest)) {
                this.logger.error("native.verify.mismatch",
                        "Native library SHA-256 digest mismatch.", null,
                        Map.of("library", logicalName, "path", resolved.toString(), "target",
                                this.platform.targetKey(), "expected_sha256", expectedDigest,
                                "actual_sha256", actualDigest));
                throw new NativeLoadException(NativeLoadException.Reason.DIGEST_MISMATCH,
                        logicalName, resolved,
                        "SHA-256 mismatch for native library '" + logicalName + "' at " + resolved
                                + ": expected " + expectedDigest + " but got " + actualDigest);
            }
        }

        this.logger.info("native.verify.ok", "Resolved and verified native shared library.",
                Map.of("library", logicalName, "path", resolved.toString(), "target",
                        this.platform.targetKey(), "sha256", actualDigest, "digest_checked",
                        digestChecked));
        return new ResolutionResult(logicalName, this.platform.targetKey(), resolved, actualDigest,
                digestChecked, false);
    }

    /**
     * Resolves, verifies, and idempotently loads {@code logicalName} via
     * {@link System#load(String)} (or the configured test loader).
     *
     * @param logicalName logical library name
     * @return resolution and load result
     * @throws NativeLoadException if resolution, SHA-256 verification, or linking fails
     */
    public ResolutionResult load(String logicalName) {
        Objects.requireNonNull(logicalName, "logicalName");
        ResolutionResult existing = this.loadedByName.get(logicalName);
        if (existing != null) {
            this.logger.debug("native.load.cached", "Native library already loaded.",
                    Map.of("library", logicalName, "path", existing.resolvedPath().toString(),
                            "target", this.platform.targetKey()));
            return new ResolutionResult(existing.logicalName(), existing.targetKey(),
                    existing.resolvedPath(), existing.sha256Hex(), existing.digestChecked(), true);
        }

        ResolutionResult verified = verify(logicalName);
        String absolutePath = verified.resolvedPath().toString();
        this.logger.info("native.load.start", "Loading verified native shared library.",
                Map.of("library", logicalName, "path", absolutePath, "target",
                        this.platform.targetKey(), "sha256", verified.sha256Hex()));
        try {
            this.systemLoader.accept(absolutePath);
        } catch (UnsatisfiedLinkError | SecurityException error) {
            this.logger.error("native.load.failed", "System.load failed for native shared library.",
                    error, Map.of("library", logicalName, "path", absolutePath, "target",
                            this.platform.targetKey()));
            throw new NativeLoadException(NativeLoadException.Reason.LINK_ERROR, logicalName,
                    verified.resolvedPath(),
                    "Failed to load native library '" + logicalName + "' from " + absolutePath,
                    error);
        }

        this.loadedByName.put(logicalName, verified);
        this.logger.info("native.load.complete", "Successfully loaded native shared library.",
                Map.of("library", logicalName, "path", absolutePath, "target",
                        this.platform.targetKey()));
        return verified;
    }

    /**
     * Loads the JDK AWT native interface library ({@code jawt}) on Windows and Linux platforms
     * where {@code jaggl} and {@code sw3d} depend on JAWT symbols.
     */
    public void loadJawtIfRequired() {
        if (this.platform.os() == HostPlatform.OperatingSystem.MACOS) {
            this.logger.debug("native.jawt.skipped", "Skipping explicit jawt preload on macOS.",
                    Map.of("target", this.platform.targetKey()));
            return;
        }
        if (this.jawtLoaded.compareAndSet(false, true)) {
            try {
                this.jawtLoader.run();
                this.logger.info("native.jawt.loaded", "Loaded JDK jawt support library.",
                        Map.of("target", this.platform.targetKey()));
            } catch (UnsatisfiedLinkError error) {
                this.jawtLoaded.set(false);
                this.logger.error("native.jawt.failed", "Failed loading JDK jawt support library.",
                        error, Map.of("target", this.platform.targetKey()));
                throw new NativeLoadException(NativeLoadException.Reason.LINK_ERROR, "jawt", null,
                        "Failed to load JDK jawt library.", error);
            }
        }
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 digest of {@code file}.
     *
     * @param file file to hash
     * @return 64-character lowercase hexadecimal SHA-256 string
     * @throws IOException if reading {@code file} fails
     */
    public static String sha256Hex(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        MessageDigest digest = createSha256();
        byte[] content = Files.readAllBytes(file);
        return HexFormat.of().formatHex(digest.digest(content));
    }

    private String lookupExpectedDigest(String logicalName, String mappedFilename) {
        String targetScopedKey = this.platform.targetKey() + "/" + mappedFilename;
        String digest = this.expectedDigests.get(targetScopedKey);
        if (digest != null) {
            return digest;
        }
        digest = this.expectedDigests.get(mappedFilename);
        if (digest != null) {
            return digest;
        }
        return this.expectedDigests.get(logicalName);
    }

    private static MessageDigest createSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm unavailable.", exception);
        }
    }

    @SuppressWarnings("restricted")
    private static void defaultSystemLoad(String absolutePath) {
        System.load(absolutePath);
    }

    @SuppressWarnings("restricted")
    private static void defaultLoadJawt() {
        System.loadLibrary("jawt");
    }

    private static Logger createFallbackLogger() {
        LogConfig config = new LogConfig("client", LogLevel.INFO, Map.of(), null,
                LogConfig.DEFAULT_MAX_BYTES, 0, ConsoleLogMode.OFF);
        return new Logger(config, "runtime.natives", List.of(), LogContext.EMPTY,
                ProcessHandle.current().pid(), "localhost");
    }

    /** Fluent builder for {@link NativeLibraryResolver}. */
    public static final class Builder {

        private final HostPlatform platform;
        private final List<Path> searchDirectories = new ArrayList<>();
        private final Map<String, String> digests = new LinkedHashMap<>();
        private Consumer<String> systemLoader = NativeLibraryResolver::defaultSystemLoad;
        private Runnable jawtLoader = NativeLibraryResolver::defaultLoadJawt;
        private Logger logger;

        private Builder(HostPlatform platform) {
            this.platform = platform;
        }

        /**
         * Appends a directory to search for native shared libraries.
         *
         * @param directory search root directory
         * @return this builder
         */
        public Builder addSearchDirectory(Path directory) {
            this.searchDirectories.add(Objects.requireNonNull(directory, "directory"));
            return this;
        }

        /**
         * Appends multiple search directories in resolution priority order.
         *
         * @param directories search root directories
         * @return this builder
         */
        public Builder searchDirectories(List<Path> directories) {
            Objects.requireNonNull(directories, "directories");
            for (Path directory : directories) {
                addSearchDirectory(directory);
            }
            return this;
        }

        /**
         * Registers an expected SHA-256 digest for a library key (either
         * {@code "<os>-<arch>/<filename>"}, {@code "<filename>"}, or logical name).
         *
         * @param key library identifier key
         * @param sha256Hex expected 64-character hexadecimal SHA-256 digest
         * @return this builder
         */
        public Builder expectedSha256(String key, String sha256Hex) {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(sha256Hex, "sha256Hex");
            String normalized = sha256Hex.trim().toLowerCase(Locale.ROOT);
            if (normalized.length() != 64) {
                throw new IllegalArgumentException(
                        "Expected 64-character hexadecimal SHA-256 digest for key: " + key);
            }
            this.digests.put(key, normalized);
            return this;
        }

        /**
         * Registers multiple expected SHA-256 digests.
         *
         * @param expectedMap map of library keys to 64-character hex digests
         * @return this builder
         */
        public Builder expectedSha256All(Map<String, String> expectedMap) {
            Objects.requireNonNull(expectedMap, "expectedMap");
            for (Map.Entry<String, String> entry : expectedMap.entrySet()) {
                expectedSha256(entry.getKey(), entry.getValue());
            }
            return this;
        }

        /**
         * Overrides the native loading function (defaults to {@link System#load(String)}).
         *
         * @param loader absolute-path native loader callback
         * @return this builder
         */
        public Builder systemLoader(Consumer<String> loader) {
            this.systemLoader = Objects.requireNonNull(loader, "loader");
            return this;
        }

        /**
         * Overrides the {@code jawt} preload action (defaults to
         * {@code System.loadLibrary("jawt")}).
         *
         * @param loader jawt loader callback
         * @return this builder
         */
        public Builder jawtLoader(Runnable loader) {
            this.jawtLoader = Objects.requireNonNull(loader, "loader");
            return this;
        }

        /**
         * Binds a structured {@link Logger} for {@code runtime.natives} diagnostics.
         *
         * @param parentLogger structured logger instance
         * @return this builder
         */
        public Builder logger(Logger parentLogger) {
            this.logger = Objects.requireNonNull(parentLogger, "parentLogger")
                    .child("runtime.natives", LogContext.EMPTY);
            return this;
        }

        /**
         * Builds the configured {@link NativeLibraryResolver}.
         *
         * @return configured resolver
         */
        public NativeLibraryResolver build() {
            return new NativeLibraryResolver(this);
        }
    }
}
