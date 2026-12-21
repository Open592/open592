package org.open592.pipeline.transform;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import org.objectweb.asm.util.CheckClassAdapter;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;

/**
 * Transformer Lab providing isolated {@link ClassSlice} extraction, ASM {@link CheckClassAdapter}
 * plus {@link BasicVerifier} bytecode validation, and double-run byte-for-byte determinism checks.
 */
public final class TransformerLab {

    /**
     * Result of ASM structural and operand-stack bytecode verification.
     *
     * @param classesChecked number of classes verified
     * @param methodsChecked number of methods analyzed with {@link BasicVerifier}
     * @param errors list of verification errors (empty when valid)
     */
    public record ValidationReport(int classesChecked, int methodsChecked, List<String> errors) {

        /**
         * Defensively copies {@code errors}.
         *
         * @param classesChecked classes verified
         * @param methodsChecked methods verified
         * @param errors verification errors
         */
        public ValidationReport {
            errors = List.copyOf(Objects.requireNonNull(errors, "errors"));
        }

        /**
         * Reports whether every inspected class and method passed verification without errors.
         *
         * @return {@code true} when {@link #errors()} is empty
         */
        public boolean isValid() {
            return this.errors.isEmpty();
        }
    }

    /**
     * Result of running a {@link TransformPipeline} twice on independent clones to verify
     * byte-for-byte determinism.
     *
     * @param deterministic {@code true} when both runs emitted identical SHA-256 digests for every
     *            class
     * @param classesCompared count of classes compared
     * @param digestByQualifiedClass deterministic SHA-256 map from the first run
     * @param divergentClasses qualified class IDs whose bytecode differed between runs
     */
    public record DeterminismReport(boolean deterministic, int classesCompared,
            Map<String, String> digestByQualifiedClass, List<String> divergentClasses) {

        /**
         * Defensively copies map and list fields.
         *
         * @param deterministic whether outputs matched byte-for-byte
         * @param classesCompared count of compared classes
         * @param digestByQualifiedClass first-run class digests
         * @param divergentClasses mismatched class IDs
         */
        public DeterminismReport {
            digestByQualifiedClass = Collections.unmodifiableMap(new TreeMap<>(
                    Objects.requireNonNull(digestByQualifiedClass, "digestByQualifiedClass")));
            divergentClasses = List
                    .copyOf(Objects.requireNonNull(divergentClasses, "divergentClasses"));
        }
    }

    /**
     * Combined laboratory experiment summary covering transformation, ASM verification, and
     * double-run determinism.
     *
     * @param transformReport Stage 3 pipeline execution summary
     * @param validationReport ASM {@link CheckClassAdapter} and {@link BasicVerifier} report
     * @param determinismReport double-run determinism verification report
     * @param transformedModel resulting transformed model from the first run
     */
    public record ExperimentReport(TransformPipeline.Report transformReport,
            ValidationReport validationReport, DeterminismReport determinismReport,
            BytecodeModel transformedModel) {
    }

    /** Creates a new transformer laboratory instance. */
    public TransformerLab() {
    }

    /**
     * Extracts an isolated {@link ClassSlice} containing deep copies of {@code classNames} from
     * {@code libraryName} in {@code fullModel}.
     *
     * @param fullModel source multi-component bytecode model
     * @param libraryName component library to slice
     * @param classNames internal names of classes to extract
     * @return isolated class slice
     */
    public ClassSlice extractSlice(BytecodeModel fullModel, String libraryName,
            Collection<String> classNames) {
        Objects.requireNonNull(fullModel, "fullModel");
        Objects.requireNonNull(libraryName, "libraryName");
        Objects.requireNonNull(classNames, "classNames");

        Library source = fullModel.requireLibrary(libraryName);
        Library sliceLib = new Library(libraryName);
        List<String> extractedNames = new ArrayList<>();
        for (String name : classNames) {
            ClassEntry entry = source.require(name);
            sliceLib.put(entry.copy(fullModel.classPath()));
            extractedNames.add(name);
        }
        return new ClassSlice(libraryName, extractedNames, BytecodeModel.fromLibrary(sliceLib));
    }

    /**
     * Validates a single serialized classfile using ASM {@link CheckClassAdapter} and
     * {@link BasicVerifier}.
     *
     * @param classBytes serialized JVM classfile bytes
     * @return validation report
     */
    public ValidationReport validateBytecode(byte[] classBytes) {
        Objects.requireNonNull(classBytes, "classBytes");
        List<String> errors = new ArrayList<>();
        int methodsChecked = validateSingleClassBytes("<single>", classBytes, errors);
        return new ValidationReport(1, methodsChecked, errors);
    }

    /**
     * Validates every class across all libraries in {@code model} using ASM
     * {@link CheckClassAdapter} and {@link BasicVerifier}.
     *
     * @param model bytecode model to validate
     * @return aggregate validation report
     */
    public ValidationReport validateModel(BytecodeModel model) {
        Objects.requireNonNull(model, "model");
        List<String> errors = new ArrayList<>();
        int classesChecked = 0;
        int methodsChecked = 0;

        for (Library library : model.libraries()) {
            for (ClassEntry entry : library.entries()) {
                classesChecked++;
                try {
                    byte[] bytes = entry.toBytecode(model.classPath());
                    methodsChecked += validateSingleClassBytes(entry.qualifiedId(), bytes, errors);
                } catch (RuntimeException exception) {
                    errors.add(entry.qualifiedId() + ": bytecode serialization failed: "
                            + exception.getMessage());
                }
            }
        }
        return new ValidationReport(classesChecked, methodsChecked, errors);
    }

    /**
     * Executes {@code pipeline} twice on independent deep copies of {@code sourceModel} and checks
     * that every emitted class produces an identical SHA-256 digest across both runs.
     *
     * @param sourceModel immutable source model
     * @param pipeline transformation pipeline to test
     * @param context execution context
     * @return determinism verification report
     */
    public DeterminismReport verifyDeterminism(BytecodeModel sourceModel,
            TransformPipeline pipeline, TransformContext context) {
        Objects.requireNonNull(sourceModel, "sourceModel");
        Objects.requireNonNull(pipeline, "pipeline");
        Objects.requireNonNull(context, "context");

        BytecodeModel run1 = sourceModel.copy();
        BytecodeModel run2 = sourceModel.copy();
        pipeline.run(run1, context);
        pipeline.run(run2, context);

        Map<String, String> digests1 = hashAllClasses(run1);
        Map<String, String> digests2 = hashAllClasses(run2);
        List<String> divergent = new ArrayList<>();

        for (Map.Entry<String, String> entry : digests1.entrySet()) {
            String other = digests2.get(entry.getKey());
            if (!entry.getValue().equals(other)) {
                divergent.add(entry.getKey());
            }
        }
        for (String key : digests2.keySet()) {
            if (!digests1.containsKey(key)) {
                divergent.add(key);
            }
        }

        return new DeterminismReport(divergent.isEmpty(), digests1.size(), digests1, divergent);
    }

    /**
     * Runs a complete laboratory experiment on {@code slice}: pipeline execution, ASM bytecode
     * validation, and double-run determinism verification.
     *
     * @param slice isolated class slice
     * @param pipeline transformation pipeline
     * @param context execution context
     * @return combined experiment report
     */
    public ExperimentReport runExperiment(ClassSlice slice, TransformPipeline pipeline,
            TransformContext context) {
        Objects.requireNonNull(slice, "slice");
        Objects.requireNonNull(pipeline, "pipeline");
        Objects.requireNonNull(context, "context");

        BytecodeModel working = slice.model().copy();
        TransformPipeline.Report transformReport = pipeline.run(working, context);
        ValidationReport validationReport = validateModel(working);
        DeterminismReport determinismReport = verifyDeterminism(slice.model(), pipeline, context);
        return new ExperimentReport(transformReport, validationReport, determinismReport, working);
    }

    private static int validateSingleClassBytes(String label, byte[] classBytes,
            List<String> errors) {
        int methodsChecked = 0;
        try {
            ClassNode checkedNode = new ClassNode(Opcodes.ASM9);
            ClassReader reader = new ClassReader(classBytes);
            reader.accept(new CheckClassAdapter(checkedNode, true), 0);

            Analyzer<BasicValue> analyzer = new Analyzer<>(new BasicVerifier());
            for (MethodNode method : checkedNode.methods) {
                methodsChecked++;
                if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                    continue;
                }
                try {
                    analyzer.analyze(checkedNode.name, method);
                } catch (AnalyzerException exception) {
                    errors.add(label + "." + method.name + method.desc + ": "
                            + exception.getMessage());
                }
            }
        } catch (RuntimeException exception) {
            errors.add(label + ": CheckClassAdapter rejected class: " + exception.getMessage());
        }
        return methodsChecked;
    }

    private static Map<String, String> hashAllClasses(BytecodeModel model) {
        Map<String, String> hashes = new TreeMap<>();
        MessageDigest sha256 = createSha256();
        HexFormat hex = HexFormat.of();
        for (Library library : model.libraries()) {
            for (ClassEntry entry : library.entries()) {
                byte[] bytes = entry.toBytecode(model.classPath());
                sha256.reset();
                hashes.put(entry.qualifiedId(), hex.formatHex(sha256.digest(bytes)));
            }
        }
        return hashes;
    }

    private static MessageDigest createSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm unavailable.", exception);
        }
    }
}
