package org.open592.pipeline.transform;

import java.util.List;
import java.util.Objects;
import org.open592.pipeline.model.BytecodeModel;

/**
 * Isolated class subset extracted by {@link TransformerLab} for targeted bytecode transformation,
 * verification, and decompilation experiments without mutating the full corpus model.
 *
 * @param libraryName source component library name
 * @param classNames ordered internal names of classes included in the slice
 * @param model isolated deep-copied {@link BytecodeModel} containing only the slice classes
 */
public record ClassSlice(String libraryName, List<String> classNames, BytecodeModel model) {

    /**
     * Validates slice fields and defensively copies {@code classNames}.
     *
     * @param libraryName source component library name
     * @param classNames selected internal class names
     * @param model isolated bytecode model
     */
    public ClassSlice {
        Objects.requireNonNull(libraryName, "libraryName");
        classNames = List.copyOf(Objects.requireNonNull(classNames, "classNames"));
        Objects.requireNonNull(model, "model");
    }

    /**
     * Creates a deep copy of this slice so double-run experiments remain independent.
     *
     * @return cloned class slice
     */
    public ClassSlice copy() {
        return new ClassSlice(this.libraryName, this.classNames, this.model.copy());
    }
}
