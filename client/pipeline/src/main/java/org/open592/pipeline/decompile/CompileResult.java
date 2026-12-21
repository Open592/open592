package org.open592.pipeline.decompile;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Structured outcome of Stage 6 JDK 27 source compilation via {@link SourceCompiler}.
 *
 * @param success {@code true} if compilation completed with zero errors
 * @param sourceFileCount number of {@code .java} source files compiled
 * @param errorCount number of compiler errors reported
 * @param warningCount number of compiler warnings reported
 * @param diagnostics formatted compiler diagnostic lines
 * @param outputDirectory directory receiving compiled {@code .class} files
 */
public record CompileResult(boolean success, int sourceFileCount, int errorCount, int warningCount,
        List<String> diagnostics, Path outputDirectory) {

    /**
     * Validates and defensively copies diagnostic fields.
     *
     * @param success compilation success flag
     * @param sourceFileCount compiled source count
     * @param errorCount compiler error count
     * @param warningCount compiler warning count
     * @param diagnostics formatted diagnostics
     * @param outputDirectory compiled classes directory
     */
    public CompileResult {
        diagnostics = List.copyOf(Objects.requireNonNull(diagnostics, "diagnostics"));
        Objects.requireNonNull(outputDirectory, "outputDirectory");
    }
}
