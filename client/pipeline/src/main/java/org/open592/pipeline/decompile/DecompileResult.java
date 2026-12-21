package org.open592.pipeline.decompile;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Summary of a Stage 4 Vineflower 1.12.0 decompilation run.
 *
 * @param outputDirectory destination directory containing emitted {@code .java} files
 * @param classesDecompiled count of emitted Java source files
 * @param errorCount count of Vineflower error messages reported during decompilation
 * @param emittedFiles deterministically sorted list of emitted source file paths
 * @param durationMillis wall-clock duration in milliseconds
 */
public record DecompileResult(Path outputDirectory, int classesDecompiled, int errorCount,
        List<Path> emittedFiles, long durationMillis) {

    /**
     * Validates and defensively copies result fields.
     *
     * @param outputDirectory destination source directory
     * @param classesDecompiled emitted source count
     * @param errorCount decompiler error count
     * @param emittedFiles emitted source paths
     * @param durationMillis duration in milliseconds
     */
    public DecompileResult {
        Objects.requireNonNull(outputDirectory, "outputDirectory");
        emittedFiles = List.copyOf(Objects.requireNonNull(emittedFiles, "emittedFiles"));
    }
}
