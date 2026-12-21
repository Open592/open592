package org.open592.runtime.logging;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.Properties;

/**
 * Build and source-checkout identity embedded in every structured {@link LogRecord}.
 *
 * @param version semantic project version loaded from the repository {@code VERSION} file
 * @param commit full git HEAD commit hash, or {@code "unknown"} outside a git checkout
 * @param dirty whether the build checkout had staged, unstaged, or untracked changes
 * @param dirtyHash canonical SHA-256 content hash of the dirty checkout manifest, or {@code null}
 *            when clean
 */
public record BuildInfo(String version, String commit, boolean dirty, String dirtyHash) {

    /** Classpath resource path for build-time generated metadata. */
    public static final String RESOURCE_PATH = "/META-INF/open592/build-info.properties";

    private static final String FALLBACK_VERSION = "0.0.0-unknown";
    private static final String FALLBACK_COMMIT = "unknown";
    private static final int SHORT_HASH_LENGTH = 12;
    private static final BuildInfo CURRENT = loadBundled();

    /**
     * Validates non-blank version and commit strings and enforces consistency between {@code dirty}
     * and {@code dirtyHash}.
     *
     * @param version semantic project version
     * @param commit git commit SHA or {@code "unknown"}
     * @param dirty dirty checkout flag
     * @param dirtyHash 64-character SHA-256 hex digest when dirty, or {@code null} when clean
     */
    public BuildInfo {
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(commit, "commit");
        if (version.isBlank()) {
            throw new IllegalArgumentException("version must not be blank.");
        }
        if (commit.isBlank()) {
            throw new IllegalArgumentException("commit must not be blank.");
        }
        dirtyHash = dirtyHash != null && !dirtyHash.isBlank() ? dirtyHash.trim() : null;
        if (dirty && dirtyHash == null) {
            throw new IllegalArgumentException("dirtyHash must be present when dirty is true.");
        }
        if (!dirty && dirtyHash != null) {
            throw new IllegalArgumentException("dirtyHash must be null when dirty is false.");
        }
    }

    /**
     * Returns the process build identity loaded from the build-time classpath resource.
     *
     * @return current build metadata
     */
    public static BuildInfo current() {
        return CURRENT;
    }

    /**
     * Parses a {@link BuildInfo} instance from Java properties containing {@code version},
     * {@code commit}, {@code dirty}, and optional {@code dirty_hash}.
     *
     * @param properties build metadata properties
     * @return parsed {@link BuildInfo}
     */
    public static BuildInfo fromProperties(Properties properties) {
        Objects.requireNonNull(properties, "properties");
        String version = properties.getProperty("version", FALLBACK_VERSION).trim();
        if (version.isEmpty()) {
            version = FALLBACK_VERSION;
        }
        String commit = properties.getProperty("commit", FALLBACK_COMMIT).trim();
        if (commit.isEmpty()) {
            commit = FALLBACK_COMMIT;
        }
        boolean dirty = Boolean.parseBoolean(properties.getProperty("dirty", "false").trim());
        String dirtyHash = properties.getProperty("dirty_hash", "").trim();
        if (dirty && dirtyHash.isEmpty()) {
            dirty = false;
        }
        return new BuildInfo(version, commit, dirty, dirty ? dirtyHash : null);
    }

    /**
     * Formats a compact SemVer 2.0.0 build tag such as {@code 0.0.1+74e1214a9b2c} or
     * {@code 0.0.1+74e1214a9b2c.dirty.a1b2c3d4e5f6}.
     *
     * @return human-readable compact build tag
     */
    public String displayTag() {
        String shortCommit = FALLBACK_COMMIT.equals(this.commit)
                ? FALLBACK_COMMIT
                : this.commit.substring(0, Math.min(SHORT_HASH_LENGTH, this.commit.length()));
        if (this.dirty && this.dirtyHash != null) {
            String shortDirty = this.dirtyHash.substring(0,
                    Math.min(SHORT_HASH_LENGTH, this.dirtyHash.length()));
            return this.version + "+" + shortCommit + ".dirty." + shortDirty;
        }
        return this.version + "+" + shortCommit;
    }

    private static BuildInfo loadBundled() {
        try (InputStream stream = BuildInfo.class.getResourceAsStream(RESOURCE_PATH)) {
            if (stream == null) {
                return new BuildInfo(FALLBACK_VERSION, FALLBACK_COMMIT, false, null);
            }
            Properties properties = new Properties();
            properties.load(stream);
            return fromProperties(properties);
        } catch (IOException ignored) {
            return new BuildInfo(FALLBACK_VERSION, FALLBACK_COMMIT, false, null);
        }
    }
}
