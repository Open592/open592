package org.open592.pipeline.mapping;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.comments.JavadocComment;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.NativeAbiGuard;

/**
 * Candidate mapping harvester that reads candidate YAML mapping files or documented Java source
 * files, validates every candidate against {@link MappingValidator} and {@link NativeAbiGuard},
 * rejects conflicts or protected-symbol violations, and merges accepted entries deterministically
 * into sorted YAML mapping files.
 */
public final class MappingHarvester {

    /**
     * Structured outcome of harvesting and merging candidate mappings.
     *
     * @param mergedSet resulting merged immutable mapping set
     * @param acceptedEntries number of new or updated mapping entries accepted
     * @param rejectedReasons reasons why individual candidates were rejected
     */
    public record HarvestResult(MappingSet mergedSet, int acceptedEntries,
            List<String> rejectedReasons) {

        /**
         * Defensively copies {@code rejectedReasons}.
         *
         * @param mergedSet resulting mapping set
         * @param acceptedEntries accepted entry count
         * @param rejectedReasons rejection descriptions
         */
        public HarvestResult {
            Objects.requireNonNull(mergedSet, "mergedSet");
            rejectedReasons = List
                    .copyOf(Objects.requireNonNull(rejectedReasons, "rejectedReasons"));
        }
    }

    private final NativeAbiGuard abiGuard;

    /** Creates a mapping harvester backed by a default {@link NativeAbiGuard}. */
    public MappingHarvester() {
        this(new NativeAbiGuard());
    }

    /**
     * Creates a mapping harvester backed by an explicit {@link NativeAbiGuard}.
     *
     * @param abiGuard JNI ABI protection guard
     */
    public MappingHarvester(NativeAbiGuard abiGuard) {
        this.abiGuard = Objects.requireNonNull(abiGuard, "abiGuard");
    }

    /**
     * Harvests class renames and Javadoc comments from Java source files under {@code sourcesDir}
     * carrying {@code @OriginalClass("...")} annotations (or matching original names in
     * {@code existing}).
     *
     * @param sourcesDir directory containing documented or renamed Java source files
     * @param libraryName target component library name
     * @param existing baseline mapping set used to resolve already-mapped classes
     * @return extracted candidate mapping set
     * @throws IOException if scanning or reading source files fails
     */
    public MappingSet extractFromSources(Path sourcesDir, String libraryName, MappingSet existing)
            throws IOException {
        Objects.requireNonNull(sourcesDir, "sourcesDir");
        Objects.requireNonNull(libraryName, "libraryName");
        Objects.requireNonNull(existing, "existing");

        List<Path> javaFiles = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(sourcesDir)) {
            walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".java"))
                    .forEach(javaFiles::add);
        }
        Collections.sort(javaFiles);

        ParserConfiguration config = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21);
        JavaParser parser = new JavaParser(config);
        MappingSet.Builder builder = MappingSet.builder(libraryName);

        for (Path javaFile : javaFiles) {
            String content = Files.readString(javaFile, StandardCharsets.UTF_8);
            ParseResult<CompilationUnit> parsed = parser.parse(content);
            if (parsed.getResult().isEmpty()) {
                continue;
            }
            CompilationUnit unit = parsed.getResult().get();
            String pkgPrefix = unit.getPackageDeclaration()
                    .map(pkg -> pkg.getNameAsString().replace('.', '/') + "/").orElse("");
            for (TypeDeclaration<?> type : unit.getTypes()) {
                String mappedInternal = pkgPrefix + type.getNameAsString();
                String originalName = extractOriginalClassName(type).orElseGet(
                        () -> resolveOriginalByMappedName(existing, mappedInternal).orElse(null));
                if (originalName == null) {
                    continue;
                }
                String doc = type.getJavadocComment().map(MappingHarvester::cleanJavadocText)
                        .orElse("");
                String existingProvenance = existing.findClass(originalName)
                        .map(MappingSet.ClassMapping::provenance).orElse("harvested");
                builder.putClass(new MappingSet.ClassMapping(originalName, mappedInternal,
                        existingProvenance, doc));
            }
        }

        return builder.build();
    }

    /**
     * Validates each candidate entry individually against {@code model} and {@code existing},
     * accepting non-conflicting compliant entries and rejecting any entry that conflicts with an
     * existing distinct mapping or violates {@link NativeAbiGuard}.
     *
     * @param model reference bytecode model
     * @param existing existing committed mapping set
     * @param candidates candidate mapping set to merge
     * @return structured harvest result containing the merged set and any rejection reasons
     */
    public HarvestResult mergeCandidates(BytecodeModel model, MappingSet existing,
            MappingSet candidates) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(existing, "existing");
        Objects.requireNonNull(candidates, "candidates");

        MappingValidator validator = new MappingValidator(this.abiGuard);
        MappingSet current = existing;
        int accepted = 0;
        List<String> rejected = new ArrayList<>();

        for (MappingSet.ClassMapping candidate : candidates.classes().values()) {
            Optional<MappingSet.ClassMapping> prior = current.findClass(candidate.originalName());
            if (prior.isPresent() && !prior.get().mappedName().equals(candidate.mappedName())) {
                rejected.add("Class conflict for '" + candidate.originalName() + "': existing '"
                        + prior.get().mappedName() + "' vs candidate '" + candidate.mappedName()
                        + "'.");
                continue;
            }
            MappingSet.ClassMapping mergedEntry = prior.isPresent()
                    ? new MappingSet.ClassMapping(candidate.originalName(),
                            prior.get().mappedName(),
                            !candidate.provenance().isEmpty()
                                    ? candidate.provenance()
                                    : prior.get().provenance(),
                            !candidate.doc().isEmpty() ? candidate.doc() : prior.get().doc())
                    : candidate;
            if (prior.isPresent() && prior.get().equals(mergedEntry)) {
                continue;
            }
            MappingSet trial = current.toBuilder().putClass(mergedEntry).build();
            MappingValidator.Report report = validator.validate(model, MappingRepository.of(trial));
            if (!report.isValid()) {
                rejected.add("Rejected class '" + candidate.originalName() + "': "
                        + report.violations().getFirst());
                continue;
            }
            current = trial;
            accepted++;
        }

        for (MappingSet.FieldMapping candidate : candidates.fields().values()) {
            Optional<MappingSet.FieldMapping> prior = current.findField(candidate.originalOwner(),
                    candidate.originalName(), candidate.originalDescriptor());
            if (prior.isPresent() && !prior.get().mappedName().equals(candidate.mappedName())) {
                rejected.add("Field conflict for '" + candidate.key() + "': existing '"
                        + prior.get().mappedName() + "' vs candidate '" + candidate.mappedName()
                        + "'.");
                continue;
            }
            MappingSet trial = current.toBuilder().putField(candidate).build();
            MappingValidator.Report report = validator.validate(model, MappingRepository.of(trial));
            if (!report.isValid()) {
                rejected.add("Rejected field '" + candidate.key() + "': "
                        + report.violations().getFirst());
                continue;
            }
            if (prior.isEmpty() || !prior.get().equals(candidate)) {
                current = trial;
                accepted++;
            }
        }

        for (MappingSet.MethodMapping candidate : candidates.methods().values()) {
            Optional<MappingSet.MethodMapping> prior = current.findMethod(candidate.originalOwner(),
                    candidate.originalName(), candidate.originalDescriptor());
            if (prior.isPresent() && !prior.get().mappedName().equals(candidate.mappedName())) {
                rejected.add("Method conflict for '" + candidate.key() + "': existing '"
                        + prior.get().mappedName() + "' vs candidate '" + candidate.mappedName()
                        + "'.");
                continue;
            }
            MappingSet trial = current.toBuilder().putMethod(candidate).build();
            MappingValidator.Report report = validator.validate(model, MappingRepository.of(trial));
            if (!report.isValid()) {
                rejected.add("Rejected method '" + candidate.key() + "': "
                        + report.violations().getFirst());
                continue;
            }
            if (prior.isEmpty() || !prior.get().equals(candidate)) {
                current = trial;
                accepted++;
            }
        }

        return new HarvestResult(current, accepted, rejected);
    }

    /**
     * Merges a candidate YAML file into an existing committed YAML file deterministically.
     *
     * @param model reference bytecode model
     * @param committedYamlPath target committed YAML path to update
     * @param candidateYamlPath candidate YAML file path
     * @param libraryName owning component library name
     * @return structured harvest result
     * @throws IOException if reading or writing YAML files fails
     */
    public HarvestResult harvestYamlFile(BytecodeModel model, Path committedYamlPath,
            Path candidateYamlPath, String libraryName) throws IOException {
        MappingSet existing = Files.isRegularFile(committedYamlPath)
                ? MappingSet.loadYaml(committedYamlPath, libraryName)
                : MappingSet.empty(libraryName);
        MappingSet candidates = MappingSet.loadYaml(candidateYamlPath, libraryName);
        HarvestResult result = mergeCandidates(model, existing, candidates);
        if (result.acceptedEntries() > 0 || !Files.isRegularFile(committedYamlPath)) {
            result.mergedSet().writeYaml(committedYamlPath);
        }
        return result;
    }

    private static Optional<String> extractOriginalClassName(TypeDeclaration<?> type) {
        for (AnnotationExpr annotation : type.getAnnotations()) {
            if ("OriginalClass".equals(annotation.getNameAsString())
                    && annotation instanceof SingleMemberAnnotationExpr single
                    && single.getMemberValue() instanceof StringLiteralExpr literal) {
                String value = literal.asString().trim();
                int bang = value.indexOf('!');
                return Optional.of(bang >= 0 ? value.substring(bang + 1) : value);
            }
        }
        return Optional.empty();
    }

    private static Optional<String> resolveOriginalByMappedName(MappingSet existing,
            String mappedInternalName) {
        for (MappingSet.ClassMapping cm : existing.classes().values()) {
            if (cm.mappedName().equals(mappedInternalName)) {
                return Optional.of(cm.originalName());
            }
        }
        return Optional.empty();
    }

    private static String cleanJavadocText(JavadocComment comment) {
        String raw = comment.parse().getDescription().toText().trim();
        return raw.replaceAll("\\s+", " ").trim();
    }
}
