package org.open592.pipeline.transform;

import java.util.List;
import java.util.Objects;

/**
 * Structured telemetry summary emitted by a single {@link BytecodeTransformer} pass.
 *
 * @param transformerId unique stable identifier of the transformer
 * @param classesVisited total classes inspected across all libraries
 * @param classesModified count of classes mutated by this transformer
 * @param sitesPatched count of discrete bytecode sites rewritten
 * @param modifiedClasses deterministic list of modified {@code library!internalName} identifiers
 */
public record TransformResult(String transformerId, int classesVisited, int classesModified,
        int sitesPatched, List<String> modifiedClasses) {

    /**
     * Validates fields and defensively copies {@code modifiedClasses}.
     *
     * @param transformerId unique transformer identifier
     * @param classesVisited total classes inspected
     * @param classesModified modified class count
     * @param sitesPatched patched site count
     * @param modifiedClasses modified qualified class identifiers
     */
    public TransformResult {
        Objects.requireNonNull(transformerId, "transformerId");
        modifiedClasses = modifiedClasses == null ? List.of() : List.copyOf(modifiedClasses);
    }
}
