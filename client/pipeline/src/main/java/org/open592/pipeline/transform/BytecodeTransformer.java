package org.open592.pipeline.transform;

import org.open592.pipeline.model.BytecodeModel;

/** Deterministic Stage 3 bytecode transformer operating over a {@link BytecodeModel}. */
public interface BytecodeTransformer {

    /**
     * Returns the stable machine identifier of this transformer.
     *
     * @return transformer identifier
     */
    String id();

    /**
     * Returns a concise human-readable description of the transformation performed.
     *
     * @return transformer description
     */
    String description();

    /**
     * Applies this transformation in-place to {@code model}.
     *
     * @param model mutable multi-component bytecode model
     * @param context shared transformation context
     * @return structured transformation summary
     */
    TransformResult transform(BytecodeModel model, TransformContext context);
}
