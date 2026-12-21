package org.open592.pipeline.mapping;

import java.util.List;
import java.util.Objects;

/**
 * Unchecked exception thrown when a {@link MappingRepository} or {@link MappingSet} violates
 * {@code NativeAbiGuard} constraints, entry-point pins, Java identifier rules, or package-move
 * visibility closures.
 */
public final class MappingValidationException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final List<String> violations;

    /**
     * Constructs an exception holding all detected mapping validation errors.
     *
     * @param violations non-empty list of violation descriptions
     */
    public MappingValidationException(List<String> violations) {
        super(formatMessage(violations));
        this.violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
    }

    /**
     * Returns the immutable list of detected mapping violations.
     *
     * @return violation descriptions
     */
    public List<String> violations() {
        return this.violations;
    }

    private static String formatMessage(List<String> violations) {
        StringBuilder builder = new StringBuilder();
        builder.append("Mapping validation failed with ").append(violations.size())
                .append(" violation(s):");
        int limit = Math.min(violations.size(), 15);
        for (int index = 0; index < limit; index++) {
            builder.append("\n  - ").append(violations.get(index));
        }
        return builder.toString();
    }
}
