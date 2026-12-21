package org.open592.pipeline;

import java.nio.file.Path;
import java.util.Objects;
import org.open592.pipeline.decompile.DecompileResult;
import org.open592.pipeline.stage0.VerifiedCorpus;
import org.open592.pipeline.transform.TransformPipeline;
import org.open592.pipeline.transform.TransformerLab;

/**
 * End-to-end build report summarizing Stage 0 verification, Stage 3 bytecode transforms, ASM
 * bytecode validation, transformed client JAR output, and optional Vineflower decompilation.
 *
 * @param corpus verified Stage 0 corpus inventory
 * @param transformReport Stage 3 transformation and JNI ABI guard report
 * @param validationReport ASM {@code CheckClassAdapter} and {@code BasicVerifier} report
 * @param clientJarPath deterministic JAR containing transformed JDK 27 client classes
 * @param decompileResult optional Vineflower decompilation summary, or {@code null}
 */
public record PipelineReport(VerifiedCorpus corpus, TransformPipeline.Report transformReport,
        TransformerLab.ValidationReport validationReport, Path clientJarPath,
        DecompileResult decompileResult) {

    /**
     * Validates non-null report components.
     *
     * @param corpus verified corpus
     * @param transformReport Stage 3 transform report
     * @param validationReport bytecode validation report
     * @param clientJarPath output client JAR
     * @param decompileResult optional decompile report
     */
    public PipelineReport {
        Objects.requireNonNull(corpus, "corpus");
        Objects.requireNonNull(transformReport, "transformReport");
        Objects.requireNonNull(validationReport, "validationReport");
        Objects.requireNonNull(clientJarPath, "clientJarPath");
    }
}
