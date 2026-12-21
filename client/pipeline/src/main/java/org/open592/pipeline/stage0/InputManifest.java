package org.open592.pipeline.stage0;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.open592.pipeline.InputVerifier;
import org.open592.runtime.logging.Logger;

/**
 * SHA-256 allowlist manifest parser and verifier for {@code ClientFiles.sha256} and
 * {@code JagexLauncher.sha256} in {@code open592-nonfree}.
 */
public final class InputManifest {

    /** Filename of the client corpus allowlist manifest. */
    public static final String CLIENT_FILES_MANIFEST = "ClientFiles.sha256";

    /** Filename of the launcher/appletviewer allowlist manifest. */
    public static final String JAGEX_LAUNCHER_MANIFEST = "JagexLauncher.sha256";

    private final Map<String, String> expectedDigests;

    private InputManifest(Map<String, String> expectedDigests) {
        this.expectedDigests = Collections.unmodifiableMap(new TreeMap<>(expectedDigests));
    }

    /**
     * Parses a single {@code sha256sum}-formatted manifest file into an {@link InputManifest}.
     *
     * @param manifestPath path to a {@code .sha256} manifest file
     * @return parsed manifest
     * @throws IOException if reading or parsing fails
     */
    public static InputManifest parse(Path manifestPath) throws IOException {
        Objects.requireNonNull(manifestPath, "manifestPath");
        Map<String, String> entries = new TreeMap<>();
        parseInto(manifestPath, entries);
        return new InputManifest(entries);
    }

    /**
     * Loads and merges both standard revision 592 manifests ({@code ClientFiles.sha256} and
     * {@code JagexLauncher.sha256}) from {@code nonfreeRoot}.
     *
     * @param nonfreeRoot root directory of {@code open592-nonfree}
     * @return combined 46-entry allowlist manifest
     * @throws IOException if either manifest file cannot be read or parsed
     */
    public static InputManifest loadStandardCorpus(Path nonfreeRoot) throws IOException {
        Objects.requireNonNull(nonfreeRoot, "nonfreeRoot");
        Map<String, String> entries = new TreeMap<>();
        parseInto(nonfreeRoot.resolve(CLIENT_FILES_MANIFEST), entries);
        parseInto(nonfreeRoot.resolve(JAGEX_LAUNCHER_MANIFEST), entries);
        return new InputManifest(entries);
    }

    /**
     * Creates an {@link InputManifest} directly from an in-memory map of relative paths to
     * lowercase 64-character SHA-256 digests.
     *
     * @param entries expected digest map
     * @return constructed manifest
     */
    public static InputManifest of(Map<String, String> entries) {
        Objects.requireNonNull(entries, "entries");
        Map<String, String> validated = new TreeMap<>();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String normalizedPath = normalizeRelativePath(entry.getKey());
            String normalizedDigest = normalizeSha256(entry.getValue(), normalizedPath);
            validated.put(normalizedPath, normalizedDigest);
        }
        return new InputManifest(validated);
    }

    /**
     * Returns the sorted immutable map of normalized relative paths to expected SHA-256 digests.
     *
     * @return expected digest map
     */
    public Map<String, String> entries() {
        return this.expectedDigests;
    }

    /**
     * Returns the total number of allowlisted files in this manifest.
     *
     * @return entry count
     */
    public int size() {
        return this.expectedDigests.size();
    }

    /**
     * Verifies every allowlisted file under {@code corpusRoot} against its expected SHA-256 digest.
     *
     * @param corpusRoot root directory containing the corpus files
     * @param logger optional structured logger (may be {@code null})
     * @return verified immutable corpus inventory
     * @throws IOException if any file is missing, fails SHA-256 verification, or cannot be read
     */
    public VerifiedCorpus verify(Path corpusRoot, Logger logger) throws IOException {
        Objects.requireNonNull(corpusRoot, "corpusRoot");
        Path normalizedRoot = corpusRoot.toAbsolutePath().normalize();
        if (logger != null) {
            logger.info("corpus.verify.start", "Starting Stage 0 SHA-256 corpus verification.",
                    Map.of("root", normalizedRoot.toString(), "manifest_entries",
                            this.expectedDigests.size()));
        }

        List<String> missing = new ArrayList<>();
        List<String> mismatched = new ArrayList<>();
        Map<String, VerifiedCorpus.VerifiedFile> verified = new TreeMap<>();

        for (Map.Entry<String, String> entry : this.expectedDigests.entrySet()) {
            String relativePath = entry.getKey();
            String expectedDigest = entry.getValue();
            Path target = normalizedRoot.resolve(relativePath).normalize();
            if (!target.startsWith(normalizedRoot)) {
                throw new IOException("Manifest path escapes corpus root: " + relativePath);
            }
            if (!Files.isRegularFile(target)) {
                missing.add(relativePath);
                if (logger != null) {
                    logger.error("corpus.verify.missing", "Allowlisted corpus file is missing.",
                            null, Map.of("relative_path", relativePath));
                }
                continue;
            }
            String actualDigest = InputVerifier.sha256Hex(target);
            if (!expectedDigest.equals(actualDigest)) {
                mismatched.add(relativePath);
                if (logger != null) {
                    logger.error("corpus.verify.mismatch",
                            "Allowlisted corpus file failed SHA-256 check.", null,
                            Map.of("relative_path", relativePath, "expected_sha256", expectedDigest,
                                    "actual_sha256", actualDigest));
                }
                continue;
            }
            verified.put(relativePath, new VerifiedCorpus.VerifiedFile(relativePath, target,
                    actualDigest, Files.size(target)));
        }

        if (!missing.isEmpty() || !mismatched.isEmpty()) {
            throw new CorpusVerificationException("Stage 0 SHA-256 verification failed: "
                    + missing.size() + " missing, " + mismatched.size() + " mismatched.", missing,
                    mismatched);
        }

        if (logger != null) {
            logger.info("corpus.verify.complete", "Verified all allowlisted revision 592 inputs.",
                    Map.of("verified_count", verified.size()));
        }
        return new VerifiedCorpus(normalizedRoot, verified);
    }

    private static void parseInto(Path manifestPath, Map<String, String> target)
            throws IOException {
        List<String> lines = Files.readAllLines(manifestPath, StandardCharsets.UTF_8);
        int lineNumber = 0;
        for (String rawLine : lines) {
            lineNumber++;
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int separator = findWhitespaceSeparator(line);
            if (separator <= 0) {
                throw new IOException(
                        "Malformed SHA-256 manifest entry at " + manifestPath + ":" + lineNumber);
            }
            String rawDigest = line.substring(0, separator);
            String rawPath = line.substring(separator).trim();
            if (rawPath.startsWith("*")) {
                rawPath = rawPath.substring(1);
            }
            String relativePath = normalizeRelativePath(rawPath);
            String digest = normalizeSha256(rawDigest, manifestPath + ":" + lineNumber);
            String existing = target.putIfAbsent(relativePath, digest);
            if (existing != null && !existing.equals(digest)) {
                throw new IOException(
                        "Conflicting SHA-256 digests in manifest for path: " + relativePath);
            }
        }
    }

    private static int findWhitespaceSeparator(String line) {
        for (int index = 0; index < line.length(); index++) {
            if (Character.isWhitespace(line.charAt(index))) {
                return index;
            }
        }
        return -1;
    }

    private static String normalizeRelativePath(String rawPath) {
        Objects.requireNonNull(rawPath, "rawPath");
        String normalized = rawPath.trim().replace('\\', '/');
        if (normalized.isEmpty() || normalized.startsWith("/") || normalized.contains(":")) {
            throw new IllegalArgumentException("Manifest path must be a relative path: " + rawPath);
        }
        int position = 0;
        while (position <= normalized.length()) {
            int slash = normalized.indexOf('/', position);
            String segment = slash < 0
                    ? normalized.substring(position)
                    : normalized.substring(position, slash);
            if ("..".equals(segment) || ".".equals(segment) || segment.isEmpty()) {
                throw new IllegalArgumentException(
                        "Manifest path contains unsafe segment: " + rawPath);
            }
            if (slash < 0) {
                break;
            }
            position = slash + 1;
        }
        return normalized;
    }

    private static String normalizeSha256(String rawDigest, String location) {
        String normalized = Objects.requireNonNull(rawDigest, "rawDigest").trim()
                .toLowerCase(Locale.ROOT);
        if (normalized.length() != 64) {
            throw new IllegalArgumentException(
                    "Invalid SHA-256 digest length at " + location + ": " + rawDigest);
        }
        for (int index = 0; index < normalized.length(); index++) {
            char ch = normalized.charAt(index);
            boolean valid = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f');
            if (!valid) {
                throw new IllegalArgumentException(
                        "Invalid hexadecimal SHA-256 digest at " + location + ": " + rawDigest);
            }
        }
        return normalized;
    }
}
