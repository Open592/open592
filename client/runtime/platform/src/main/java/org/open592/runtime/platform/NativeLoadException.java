package org.open592.runtime.platform;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Unchecked diagnostic exception thrown when explicit native library resolution, SHA-256
 * verification, or {@link System#load(String)} fails.
 */
public final class NativeLoadException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** Categorized failure reason for structured diagnostics and fallback decisions. */
    public enum Reason {
        /** No matching native library file existed in any configured search directory. */
        NOT_FOUND,
        /** Native library SHA-256 digest did not match the configured manifest expectation. */
        DIGEST_MISMATCH,
        /** Reading the native library file failed prior to loading. */
        IO_ERROR,
        /** {@link System#load(String)} or dependent library loading threw a linkage error. */
        LINK_ERROR
    }

    private final Reason reason;
    private final String libraryName;
    private final Path resolvedPath;

    /**
     * Constructs a native load exception without an underlying cause.
     *
     * @param reason structured failure category
     * @param libraryName logical native library name
     * @param resolvedPath resolved filesystem path if located, or {@code null}
     * @param message human-readable diagnostic summary
     */
    public NativeLoadException(Reason reason, String libraryName, Path resolvedPath,
            String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "reason");
        this.libraryName = Objects.requireNonNull(libraryName, "libraryName");
        this.resolvedPath = resolvedPath;
    }

    /**
     * Constructs a native load exception wrapping a lower-level throwable cause.
     *
     * @param reason structured failure category
     * @param libraryName logical native library name
     * @param resolvedPath resolved filesystem path if located, or {@code null}
     * @param message human-readable diagnostic summary
     * @param cause underlying failure cause
     */
    public NativeLoadException(Reason reason, String libraryName, Path resolvedPath, String message,
            Throwable cause) {
        super(message, cause);
        this.reason = Objects.requireNonNull(reason, "reason");
        this.libraryName = Objects.requireNonNull(libraryName, "libraryName");
        this.resolvedPath = resolvedPath;
    }

    /**
     * Returns the categorized failure reason.
     *
     * @return failure category
     */
    public Reason reason() {
        return this.reason;
    }

    /**
     * Returns the logical native library name that failed to resolve or load.
     *
     * @return logical library name
     */
    public String libraryName() {
        return this.libraryName;
    }

    /**
     * Returns the resolved library path when resolution succeeded prior to failure.
     *
     * @return resolved path, or {@code null}
     */
    public Path resolvedPath() {
        return this.resolvedPath;
    }
}
