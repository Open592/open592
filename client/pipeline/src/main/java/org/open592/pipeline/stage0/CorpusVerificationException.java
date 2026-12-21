package org.open592.pipeline.stage0;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * Exception raised when Stage 0 SHA-256 verification against the revision 592 allowlist fails due
 * to missing or modified corpus files.
 */
public final class CorpusVerificationException extends IOException {

    private static final long serialVersionUID = 1L;

    private final List<String> missingPaths;
    private final List<String> mismatchedPaths;

    /**
     * Constructs a verification exception summarizing missing and mismatched allowlist entries.
     *
     * @param message summary error message
     * @param missingPaths relative paths missing from the corpus directory
     * @param mismatchedPaths relative paths whose actual SHA-256 differed from the manifest
     */
    public CorpusVerificationException(String message, List<String> missingPaths,
            List<String> mismatchedPaths) {
        super(message);
        this.missingPaths = List.copyOf(Objects.requireNonNull(missingPaths, "missingPaths"));
        this.mismatchedPaths = List
                .copyOf(Objects.requireNonNull(mismatchedPaths, "mismatchedPaths"));
    }

    /**
     * Returns the allowlisted relative paths missing from disk.
     *
     * @return immutable list of missing relative paths
     */
    public List<String> missingPaths() {
        return this.missingPaths;
    }

    /**
     * Returns the allowlisted relative paths failing SHA-256 verification.
     *
     * @return immutable list of mismatched relative paths
     */
    public List<String> mismatchedPaths() {
        return this.mismatchedPaths;
    }
}
