package org.open592.pipeline.decompile;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;

/**
 * Immutable Vineflower 1.12.0 decompilation options tailored to revision 592 (2010) Java bytecode.
 */
public final class DecompileOptions {

    private final Map<String, Object> preferences;
    private final Set<String> includedClasses;

    private DecompileOptions(Builder builder) {
        this.preferences = Collections.unmodifiableMap(new LinkedHashMap<>(builder.preferences));
        this.includedClasses = Collections
                .unmodifiableSet(new LinkedHashSet<>(builder.includedClasses));
    }

    /**
     * Returns a builder preconfigured with pinned 2010-bytecode Vineflower defaults
     * ({@code decompile-generics=0}, {@code synthetic-not-set=1}, {@code ascii-strings=1},
     * {@code dump-bytecode-on-error=1}, Unix LF line endings, single-thread determinism).
     *
     * @return preconfigured options builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns the default revision 592 decompilation options.
     *
     * @return default decompilation options
     */
    public static DecompileOptions defaults() {
        return builder().build();
    }

    /**
     * Returns the immutable Vineflower preference map passed directly to {@code Fernflower}.
     *
     * @return Vineflower preferences map
     */
    public Map<String, Object> toVineflowerPreferences() {
        return this.preferences;
    }

    /**
     * Returns the optional allowlist of internal class names to decompile (empty means all classes
     * in the target library).
     *
     * @return immutable set of internal class names
     */
    public Set<String> includedClasses() {
        return this.includedClasses;
    }

    /** Fluent builder for {@link DecompileOptions}. */
    public static final class Builder {

        private final Map<String, Object> preferences = new LinkedHashMap<>();
        private final Set<String> includedClasses = new LinkedHashSet<>();

        private Builder() {
            this.preferences.put(IFernflowerPreferences.DECOMPILE_GENERIC_SIGNATURES, "0");
            this.preferences.put(IFernflowerPreferences.SYNTHETIC_NOT_SET, "1");
            this.preferences.put(IFernflowerPreferences.REMOVE_SYNTHETIC, "0");
            this.preferences.put(IFernflowerPreferences.REMOVE_BRIDGE, "1");
            this.preferences.put(IFernflowerPreferences.ASCII_STRING_CHARACTERS, "1");
            this.preferences.put(IFernflowerPreferences.DUMP_BYTECODE_ON_ERROR, "1");
            this.preferences.put(IFernflowerPreferences.NEW_LINE_SEPARATOR, "1");
            this.preferences.put(IFernflowerPreferences.INDENT_STRING, "    ");
            this.preferences.put(IFernflowerPreferences.THREADS, "1");
            this.preferences.put(IFernflowerPreferences.LOG_LEVEL, "WARN");
            this.preferences.put(IFernflowerPreferences.INCLUDE_JAVA_RUNTIME, "current");
        }

        /**
         * Restricts decompilation to a specific subset of internal class names (such as
         * {@code "o"}, {@code "hn"}, {@code "fd"}).
         *
         * @param internalNames internal class names to include
         * @return this builder
         */
        public Builder includeClasses(Set<String> internalNames) {
            Objects.requireNonNull(internalNames, "internalNames");
            this.includedClasses.addAll(internalNames);
            return this;
        }

        /**
         * Configures the Vineflower worker thread count ({@code 1} maximizes deterministic
         * ordering).
         *
         * @param threadCount positive worker thread count
         * @return this builder
         */
        public Builder threads(int threadCount) {
            if (threadCount <= 0) {
                throw new IllegalArgumentException("threadCount must be positive.");
            }
            this.preferences.put(IFernflowerPreferences.THREADS, Integer.toString(threadCount));
            return this;
        }

        /**
         * Overrides an individual Vineflower preference key.
         *
         * @param key Vineflower option key
         * @param value option value
         * @return this builder
         */
        public Builder preference(String key, Object value) {
            this.preferences.put(Objects.requireNonNull(key, "key"),
                    Objects.requireNonNull(value, "value"));
            return this;
        }

        /**
         * Builds the immutable {@link DecompileOptions}.
         *
         * @return configured decompile options
         */
        public DecompileOptions build() {
            return new DecompileOptions(this);
        }
    }
}
