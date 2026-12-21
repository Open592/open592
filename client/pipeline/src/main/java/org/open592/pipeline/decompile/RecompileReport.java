package org.open592.pipeline.decompile;

import java.nio.file.Path;
import java.util.Objects;
import org.open592.pipeline.ast.AstPostProcessor;
import org.open592.pipeline.stage0.VerifiedCorpus;
import org.open592.pipeline.transform.TransformPipeline;
import org.open592.pipeline.transform.TransformerLab;

/**
 * End-to-end report for full Stage 0 through Stage 6 deobfuscation, Vineflower decompilation,
 * JavaParser AST post-processing, and JDK 27 recompilation of both the 537-class client and the
 * 7-class SignLink bundle.
 *
 * @param corpus verified Stage 0 corpus inventory
 * @param transformReport Stage 3 compatibility, ZKM deobfuscation, and remapping report
 * @param bytecodeValidationReport ASM {@code CheckClassAdapter} and {@code BasicVerifier} report
 * @param clientDecompileResult Stage 4 Vineflower decompilation result for {@code client}
 * @param signLinkDecompileResult Stage 4 Vineflower decompilation result for {@code signlink}
 * @param clientAstReport Stage 5 JavaParser AST post-processing result for {@code client}
 * @param signLinkAstReport Stage 5 JavaParser AST post-processing result for {@code signlink}
 * @param clientCompileResult Stage 6 JDK 27 {@code javac} compilation result for {@code client}
 * @param signLinkCompileResult Stage 6 JDK 27 {@code javac} compilation result for {@code signlink}
 * @param clientRecompiledJar path to deterministic {@code client-recompiled.jar}
 * @param signLinkRecompiledJar path to deterministic {@code signlink-recompiled.jar}
 */
public record RecompileReport(VerifiedCorpus corpus, TransformPipeline.Report transformReport,
        TransformerLab.ValidationReport bytecodeValidationReport,
        DecompileResult clientDecompileResult, DecompileResult signLinkDecompileResult,
        AstPostProcessor.ProcessReport clientAstReport,
        AstPostProcessor.ProcessReport signLinkAstReport, CompileResult clientCompileResult,
        CompileResult signLinkCompileResult, Path clientRecompiledJar, Path signLinkRecompiledJar) {

    /**
     * Validates all required report fields.
     *
     * @param corpus verified corpus
     * @param transformReport Stage 3 transform report
     * @param bytecodeValidationReport bytecode validation report
     * @param clientDecompileResult client decompile summary
     * @param signLinkDecompileResult signlink decompile summary
     * @param clientAstReport client AST report
     * @param signLinkAstReport signlink AST report
     * @param clientCompileResult client compile summary
     * @param signLinkCompileResult signlink compile summary
     * @param clientRecompiledJar client recompiled JAR path
     * @param signLinkRecompiledJar signlink recompiled JAR path
     */
    public RecompileReport {
        Objects.requireNonNull(corpus, "corpus");
        Objects.requireNonNull(transformReport, "transformReport");
        Objects.requireNonNull(bytecodeValidationReport, "bytecodeValidationReport");
        Objects.requireNonNull(clientDecompileResult, "clientDecompileResult");
        Objects.requireNonNull(signLinkDecompileResult, "signLinkDecompileResult");
        Objects.requireNonNull(clientAstReport, "clientAstReport");
        Objects.requireNonNull(signLinkAstReport, "signLinkAstReport");
        Objects.requireNonNull(clientCompileResult, "clientCompileResult");
        Objects.requireNonNull(signLinkCompileResult, "signLinkCompileResult");
        Objects.requireNonNull(clientRecompiledJar, "clientRecompiledJar");
        Objects.requireNonNull(signLinkRecompiledJar, "signLinkRecompiledJar");
    }
}
