package org.open592.pipeline.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.runtime.logging.Logger;

/**
 * Ordered Stage 3 bytecode transformation pipeline integrating {@link NativeAbiGuard} verification
 * around every registered {@link BytecodeTransformer}.
 */
public final class TransformPipeline {

    /**
     * Aggregated execution report produced by {@link #run(BytecodeModel, TransformContext)}.
     *
     * @param stepResults per-transformer execution summaries in pipeline order
     * @param nativeBaseline pre-transform JNI ABI snapshot verified against the output
     */
    public record Report(List<TransformResult> stepResults,
            NativeAbiGuard.Snapshot nativeBaseline) {

        /**
         * Defensively copies {@code stepResults}.
         *
         * @param stepResults ordered transformer results
         * @param nativeBaseline baseline JNI snapshot
         */
        public Report {
            stepResults = List.copyOf(Objects.requireNonNull(stepResults, "stepResults"));
            Objects.requireNonNull(nativeBaseline, "nativeBaseline");
        }

        /**
         * Returns the aggregate count of bytecode sites rewritten across all transformers.
         *
         * @return total sites patched
         */
        public int totalSitesPatched() {
            int total = 0;
            for (TransformResult result : this.stepResults) {
                total += result.sitesPatched();
            }
            return total;
        }
    }

    private final List<BytecodeTransformer> transformers;
    private final NativeAbiGuard abiGuard;

    /**
     * Creates a pipeline running {@code transformers} in sequence under {@code abiGuard}.
     *
     * @param transformers ordered transformers to execute
     * @param abiGuard JNI ABI protection guard
     */
    public TransformPipeline(List<BytecodeTransformer> transformers, NativeAbiGuard abiGuard) {
        this.transformers = List.copyOf(Objects.requireNonNull(transformers, "transformers"));
        this.abiGuard = Objects.requireNonNull(abiGuard, "abiGuard");
    }

    /**
     * Builds the canonical revision 592 Stage 3 pipeline containing all core proven transformers
     * and patchers.
     *
     * @return standard Stage 3 pipeline
     */
    public static TransformPipeline standard() {
        return new TransformPipeline(List.of(new JsrInlinerTransformer(),
                new AppletMigrationTransformer(), new JsObjectMigrationTransformer(),
                new ModernJavaVersionPatchTransformer(), new NativeLoaderPatchTransformer(),
                new HostCheckPatchTransformer(), new RsaKeyPatchTransformer()),
                new NativeAbiGuard());
    }

    /**
     * Returns the immutable list of configured transformers.
     *
     * @return ordered transformers
     */
    public List<BytecodeTransformer> transformers() {
        return this.transformers;
    }

    /**
     * Executes all transformers in order against {@code model}, verifying {@link NativeAbiGuard}
     * invariants after every pass.
     *
     * @param model mutable bytecode model
     * @param context execution context
     * @return aggregated pipeline report
     */
    public Report run(BytecodeModel model, TransformContext context) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(context, "context");
        Logger logger = context.logger();
        NativeAbiGuard.Snapshot baseline = this.abiGuard.capture(model);
        List<TransformResult> results = new ArrayList<>();

        for (BytecodeTransformer transformer : this.transformers) {
            if (logger != null) {
                logger.info("transform.start", "Executing Stage 3 bytecode transformer.",
                        Map.of("transformer_id", transformer.id()));
            }
            TransformResult result = transformer.transform(model, context);
            this.abiGuard.verifyOrThrow(model, baseline);
            results.add(result);
            if (logger != null) {
                logger.info("transform.complete", "Completed Stage 3 bytecode transformer.",
                        Map.of("transformer_id", result.transformerId(), "classes_visited",
                                result.classesVisited(), "classes_modified",
                                result.classesModified(), "sites_patched", result.sitesPatched()));
            }
        }

        return new Report(results, baseline);
    }
}
