package org.open592.pipeline.stage0;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/** Immutable inventory of SHA-256-verified revision 592 corpus artifacts from Stage 0. */
public final class VerifiedCorpus {

    /** Verified relative path of the authoritative Pack200 client archive. */
    public static final String CLIENT_PACK200 = "ClientFiles/runescape_314604542.pack200";

    /** Verified relative path of the unpacked client JAR container. */
    public static final String CLIENT_JAR = "ClientFiles/runescape.jar";

    /** Verified relative path of the Jagex JS5 client archive. */
    public static final String CLIENT_JS5 = "ClientFiles/runescape_-682932437.js5";

    /** Verified relative path of the revision 592 loader archive. */
    public static final String LOADER_JAR = "ClientFiles/loader.jar";

    /** Verified relative path of the Jagex JS5 class decoder pack. */
    public static final String UNPACKCLASS_PACK = "ClientFiles/unpackclass_-1911426584.pack";

    /** Verified relative path of the historical desktop applet viewer JAR. */
    public static final String APPLETVIEWER_JAR = "JagexLauncher/bin/jagexappletviewer.jar";

    /**
     * Metadata for a single SHA-256-verified corpus file.
     *
     * @param relativePath normalized forward-slash path relative to the corpus root
     * @param absolutePath absolute normalized filesystem path
     * @param sha256Hex verified lowercase 64-character SHA-256 digest
     * @param sizeBytes verified file size in bytes
     */
    public record VerifiedFile(String relativePath, Path absolutePath, String sha256Hex,
            long sizeBytes) {
    }

    private final Path rootDirectory;
    private final Map<String, VerifiedFile> files;

    /**
     * Constructs an immutable verified corpus view.
     *
     * @param rootDirectory corpus root directory (for example {@code open592-nonfree})
     * @param files verified file map keyed by normalized relative path
     */
    public VerifiedCorpus(Path rootDirectory, Map<String, VerifiedFile> files) {
        this.rootDirectory = Objects.requireNonNull(rootDirectory, "rootDirectory").toAbsolutePath()
                .normalize();
        this.files = Collections
                .unmodifiableMap(new TreeMap<>(Objects.requireNonNull(files, "files")));
    }

    /**
     * Returns the normalized corpus root directory.
     *
     * @return corpus root directory
     */
    public Path rootDirectory() {
        return this.rootDirectory;
    }

    /**
     * Returns all verified corpus entries sorted deterministically by relative path.
     *
     * @return immutable verified file map
     */
    public Map<String, VerifiedFile> files() {
        return this.files;
    }

    /**
     * Returns the count of verified allowlisted entries.
     *
     * @return verified file count
     */
    public int size() {
        return this.files.size();
    }

    /**
     * Looks up a verified file by normalized relative path.
     *
     * @param relativePath forward-slash relative path
     * @return optional verified file descriptor
     */
    public Optional<VerifiedFile> find(String relativePath) {
        Objects.requireNonNull(relativePath, "relativePath");
        return Optional.ofNullable(this.files.get(relativePath.replace('\\', '/')));
    }

    /**
     * Requires a verified file to exist in the corpus and returns its descriptor.
     *
     * @param relativePath forward-slash relative path
     * @return verified file descriptor
     * @throws IllegalArgumentException if {@code relativePath} is absent from this corpus
     */
    public VerifiedFile require(String relativePath) {
        return find(relativePath).orElseThrow(() -> new IllegalArgumentException(
                "Required verified corpus file missing from manifest: " + relativePath));
    }
}
