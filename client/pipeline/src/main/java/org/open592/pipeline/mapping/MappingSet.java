package org.open592.pipeline.mapping;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

/**
 * Immutable, deterministically ordered set of class, field, method, and parameter mappings plus
 * provenance and Javadoc metadata for a single revision 592 component library.
 */
public final class MappingSet {

    /**
     * Class rename and documentation entry.
     *
     * @param originalName original obfuscated JVM internal class name
     * @param mappedName target JVM internal class name (may equal {@code originalName} for
     *            ABI-pinned documented classes)
     * @param provenance authentic naming provenance reference (for example
     *            {@code "nxt:libs/oldscape/rs2lib/configdecoder"})
     * @param doc Javadoc description injected onto the emitted class declaration
     */
    public record ClassMapping(String originalName, String mappedName, String provenance,
            String doc) {

        /**
         * Validates class mapping fields.
         *
         * @param originalName original internal name
         * @param mappedName target internal name
         * @param provenance provenance tag
         * @param doc Javadoc text
         */
        public ClassMapping {
            originalName = requireNonBlank(originalName, "originalName");
            mappedName = requireNonBlank(mappedName, "mappedName");
            provenance = provenance == null ? "" : provenance.trim();
            doc = doc == null ? "" : doc.trim();
        }
    }

    /**
     * Field rename, optional static-member relocation, and documentation entry.
     *
     * @param originalOwner original JVM internal owner class name
     * @param originalName original field name
     * @param originalDescriptor original JVM field descriptor
     * @param mappedName target field name
     * @param targetOwner optional target mapped internal class name when relocating a static field
     *            (empty when remaining in its original class)
     * @param provenance authentic naming provenance reference
     * @param doc Javadoc description injected onto the emitted field declaration
     */
    public record FieldMapping(String originalOwner, String originalName, String originalDescriptor,
            String mappedName, String targetOwner, String provenance, String doc) {

        /**
         * Convenience constructor for in-place field mappings without relocation.
         *
         * @param originalOwner original owner internal name
         * @param originalName original field name
         * @param originalDescriptor original JVM descriptor
         * @param mappedName target field name
         * @param provenance provenance tag
         * @param doc Javadoc text
         */
        public FieldMapping(String originalOwner, String originalName, String originalDescriptor,
                String mappedName, String provenance, String doc) {
            this(originalOwner, originalName, originalDescriptor, mappedName, "", provenance, doc);
        }

        /**
         * Validates field mapping fields.
         *
         * @param originalOwner original owner internal name
         * @param originalName original field name
         * @param originalDescriptor original JVM descriptor
         * @param mappedName target field name
         * @param targetOwner optional target mapped owner internal name
         * @param provenance provenance tag
         * @param doc Javadoc text
         */
        public FieldMapping {
            originalOwner = requireNonBlank(originalOwner, "originalOwner");
            originalName = requireNonBlank(originalName, "originalName");
            originalDescriptor = requireNonBlank(originalDescriptor, "originalDescriptor");
            mappedName = requireNonBlank(mappedName, "mappedName");
            targetOwner = targetOwner == null ? "" : targetOwner.trim();
            provenance = provenance == null ? "" : provenance.trim();
            doc = doc == null ? "" : doc.trim();
        }

        /**
         * Reports whether this static field is relocated to another class via {@code move_to}.
         *
         * @return {@code true} when {@link #targetOwner()} is non-empty
         */
        public boolean isRelocated() {
            return !this.targetOwner.isEmpty();
        }

        /**
         * Returns the final mapped owner class name after class renaming and any relocation.
         *
         * @param mappings enclosing library mapping set
         * @return effective mapped internal owner name
         */
        public String effectiveMappedOwner(MappingSet mappings) {
            if (isRelocated()) {
                return this.targetOwner;
            }
            return mappings.findClass(this.originalOwner).map(ClassMapping::mappedName)
                    .orElse(this.originalOwner);
        }

        /**
         * Returns the canonical YAML map key ({@code originalOwner.originalName originalDesc}).
         *
         * @return canonical field key
         */
        public String key() {
            return fieldKey(this.originalOwner, this.originalName, this.originalDescriptor);
        }
    }

    /**
     * Method or constructor rename, optional static-member relocation, parameter naming, optional
     * parameter permutation, and documentation entry.
     *
     * @param originalOwner original JVM internal owner class name
     * @param originalName original method name (including {@code "<init>"} for constructors)
     * @param originalDescriptor original JVM method descriptor
     * @param mappedName target method name ({@code "<init>"} for constructors)
     * @param targetOwner optional target mapped internal class name when relocating a static method
     *            (empty when remaining in its original class)
     * @param arguments zero-based original parameter index to Java parameter name map
     * @param parameterOrder optional permutation of original parameter indices specifying target
     *            parameter order (empty when unchanged)
     * @param provenance authentic naming provenance reference
     * @param doc Javadoc description injected onto the emitted declaration
     */
    public record MethodMapping(String originalOwner, String originalName,
            String originalDescriptor, String mappedName, String targetOwner,
            Map<Integer, String> arguments, List<Integer> parameterOrder, String provenance,
            String doc) {

        /**
         * Convenience constructor for in-place method mappings without relocation or reordering.
         *
         * @param originalOwner original owner internal name
         * @param originalName original method name
         * @param originalDescriptor original JVM descriptor
         * @param mappedName target method name
         * @param arguments parameter index to name map
         * @param provenance provenance tag
         * @param doc Javadoc text
         */
        public MethodMapping(String originalOwner, String originalName, String originalDescriptor,
                String mappedName, Map<Integer, String> arguments, String provenance, String doc) {
            this(originalOwner, originalName, originalDescriptor, mappedName, "", arguments,
                    List.of(), provenance, doc);
        }

        /**
         * Convenience constructor for method mappings with optional relocation and no reordering.
         *
         * @param originalOwner original owner internal name
         * @param originalName original method name
         * @param originalDescriptor original JVM descriptor
         * @param mappedName target method name
         * @param targetOwner optional target mapped owner internal name
         * @param arguments parameter index to name map
         * @param provenance provenance tag
         * @param doc Javadoc text
         */
        public MethodMapping(String originalOwner, String originalName, String originalDescriptor,
                String mappedName, String targetOwner, Map<Integer, String> arguments,
                String provenance, String doc) {
            this(originalOwner, originalName, originalDescriptor, mappedName, targetOwner,
                    arguments, List.of(), provenance, doc);
        }

        /**
         * Validates method mapping fields and defensively copies {@code arguments} and
         * {@code parameterOrder}.
         *
         * @param originalOwner original owner internal name
         * @param originalName original method name
         * @param originalDescriptor original JVM descriptor
         * @param mappedName target method name
         * @param targetOwner optional target mapped owner internal name
         * @param arguments parameter index to name map
         * @param parameterOrder optional parameter permutation
         * @param provenance provenance tag
         * @param doc Javadoc text
         */
        public MethodMapping {
            originalOwner = requireNonBlank(originalOwner, "originalOwner");
            originalName = requireNonBlank(originalName, "originalName");
            originalDescriptor = requireNonBlank(originalDescriptor, "originalDescriptor");
            mappedName = requireNonBlank(mappedName, "mappedName");
            targetOwner = targetOwner == null ? "" : targetOwner.trim();
            Map<Integer, String> sortedArgs = new TreeMap<>();
            if (arguments != null) {
                for (Map.Entry<Integer, String> entry : arguments.entrySet()) {
                    if (entry.getKey() == null || entry.getKey() < 0) {
                        throw new IllegalArgumentException(
                                "Argument index must be non-negative: " + entry.getKey());
                    }
                    sortedArgs.put(entry.getKey(), requireNonBlank(entry.getValue(), "argument"));
                }
            }
            arguments = Collections.unmodifiableMap(sortedArgs);
            List<Integer> copiedOrder = new ArrayList<>();
            if (parameterOrder != null) {
                for (Integer idx : parameterOrder) {
                    if (idx == null || idx < 0) {
                        throw new IllegalArgumentException(
                                "Parameter order index must be non-negative: " + idx);
                    }
                    copiedOrder.add(idx);
                }
            }
            parameterOrder = List.copyOf(copiedOrder);
            provenance = provenance == null ? "" : provenance.trim();
            doc = doc == null ? "" : doc.trim();
        }

        /**
         * Reports whether this entry targets a JVM constructor ({@code <init>}).
         *
         * @return {@code true} for constructor mappings
         */
        public boolean isConstructor() {
            return "<init>".equals(this.originalName);
        }

        /**
         * Reports whether this mapping specifies a declarative parameter order permutation.
         *
         * @return {@code true} when {@link #parameterOrder()} is non-empty
         */
        public boolean hasParameterOrder() {
            return !this.parameterOrder.isEmpty();
        }

        /**
         * Reports whether this static method is relocated to another class via {@code move_to}.
         *
         * @return {@code true} when {@link #targetOwner()} is non-empty
         */
        public boolean isRelocated() {
            return !this.targetOwner.isEmpty();
        }

        /**
         * Returns the final mapped owner class name after class renaming and any relocation.
         *
         * @param mappings enclosing library mapping set
         * @return effective mapped internal owner name
         */
        public String effectiveMappedOwner(MappingSet mappings) {
            if (isRelocated()) {
                return this.targetOwner;
            }
            return mappings.findClass(this.originalOwner).map(ClassMapping::mappedName)
                    .orElse(this.originalOwner);
        }

        /**
         * Returns the canonical YAML map key ({@code originalOwner.originalName originalDesc}).
         *
         * @return canonical method key
         */
        public String key() {
            return methodKey(this.originalOwner, this.originalName, this.originalDescriptor);
        }
    }

    private final String library;
    private final Map<String, ClassMapping> classes;
    private final Map<String, FieldMapping> fields;
    private final Map<String, MethodMapping> methods;

    private MappingSet(String library, Map<String, ClassMapping> classes,
            Map<String, FieldMapping> fields, Map<String, MethodMapping> methods) {
        this.library = requireNonBlank(library, "library");
        this.classes = Collections.unmodifiableMap(new TreeMap<>(classes));
        this.fields = Collections.unmodifiableMap(new TreeMap<>(fields));
        this.methods = Collections.unmodifiableMap(new TreeMap<>(methods));
    }

    /**
     * Creates an empty {@link MappingSet} for {@code library}.
     *
     * @param library owning component library name
     * @return empty mapping set
     */
    public static MappingSet empty(String library) {
        return new MappingSet(library, Map.of(), Map.of(), Map.of());
    }

    /**
     * Creates a mutable {@link Builder} for {@code library}.
     *
     * @param library owning component library name
     * @return new builder
     */
    public static Builder builder(String library) {
        return new Builder(library);
    }

    /**
     * Parses a YAML mapping file using SnakeYAML {@link SafeConstructor}.
     *
     * @param yamlPath path to a YAML mapping file
     * @param fallbackLibrary library name used when {@code library} is omitted from the YAML
     * @return parsed mapping set
     * @throws IOException if reading or parsing fails
     */
    public static MappingSet loadYaml(Path yamlPath, String fallbackLibrary) throws IOException {
        Objects.requireNonNull(yamlPath, "yamlPath");
        String content = Files.readString(yamlPath, StandardCharsets.UTF_8);
        return parseYaml(content, fallbackLibrary);
    }

    /**
     * Parses YAML content into an immutable {@link MappingSet}.
     *
     * @param yamlContent UTF-8 YAML string
     * @param fallbackLibrary library name used when {@code library} is omitted
     * @return parsed mapping set
     */
    public static MappingSet parseYaml(String yamlContent, String fallbackLibrary) {
        Objects.requireNonNull(yamlContent, "yamlContent");
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);
        Yaml yaml = new Yaml(new SafeConstructor(loaderOptions));
        Object loaded = yaml.load(yamlContent);
        if (loaded == null) {
            return empty(fallbackLibrary);
        }
        if (!(loaded instanceof Map<?, ?> root)) {
            throw new IllegalArgumentException("Expected top-level YAML mapping.");
        }

        String library = stringValue(root.get("library"));
        if (library.isEmpty()) {
            library = fallbackLibrary;
        }
        Builder builder = builder(library);

        Object rawClasses = root.get("classes");
        if (rawClasses instanceof Map<?, ?> classMap) {
            for (Map.Entry<?, ?> entry : classMap.entrySet()) {
                String originalName = String.valueOf(entry.getKey()).trim();
                if (!(entry.getValue() instanceof Map<?, ?> details)) {
                    throw new IllegalArgumentException(
                            "Expected mapping object for class: " + originalName);
                }
                String mappedName = stringValue(details.get("name"));
                if (mappedName.isEmpty()) {
                    mappedName = originalName;
                }
                builder.putClass(new ClassMapping(originalName, mappedName,
                        stringValue(details.get("provenance")), stringValue(details.get("doc"))));
            }
        }

        Object rawFields = root.get("fields");
        if (rawFields instanceof Map<?, ?> fieldMap) {
            for (Map.Entry<?, ?> entry : fieldMap.entrySet()) {
                String key = String.valueOf(entry.getKey()).trim();
                String[] parsed = parseMemberKey(key);
                if (!(entry.getValue() instanceof Map<?, ?> details)) {
                    throw new IllegalArgumentException("Expected mapping object for field: " + key);
                }
                String mappedName = stringValue(details.get("name"));
                if (mappedName.isEmpty()) {
                    mappedName = parsed[1];
                }
                builder.putField(new FieldMapping(parsed[0], parsed[1], parsed[2], mappedName,
                        stringValue(details.get("move_to")), stringValue(details.get("provenance")),
                        stringValue(details.get("doc"))));
            }
        }

        Object rawMethods = root.get("methods");
        if (rawMethods instanceof Map<?, ?> methodMap) {
            for (Map.Entry<?, ?> entry : methodMap.entrySet()) {
                String key = String.valueOf(entry.getKey()).trim();
                String[] parsed = parseMemberKey(key);
                if (!(entry.getValue() instanceof Map<?, ?> details)) {
                    throw new IllegalArgumentException(
                            "Expected mapping object for method: " + key);
                }
                String mappedName = stringValue(details.get("name"));
                if (mappedName.isEmpty()) {
                    mappedName = parsed[1];
                }
                Map<Integer, String> args = new TreeMap<>();
                Object rawArgs = details.get("arguments");
                if (rawArgs instanceof Map<?, ?> argMap) {
                    for (Map.Entry<?, ?> argEntry : argMap.entrySet()) {
                        int index = Integer.parseInt(String.valueOf(argEntry.getKey()).trim());
                        args.put(index, String.valueOf(argEntry.getValue()).trim());
                    }
                }
                List<Integer> paramOrder = new ArrayList<>();
                Object rawOrder = details.get("param_order");
                if (rawOrder != null) {
                    if (!(rawOrder instanceof List<?> orderList)) {
                        throw new IllegalArgumentException(
                                "Expected list for param_order on method: " + key);
                    }
                    for (Object item : orderList) {
                        paramOrder.add(Integer.parseInt(String.valueOf(item).trim()));
                    }
                }
                builder.putMethod(new MethodMapping(parsed[0], parsed[1], parsed[2], mappedName,
                        stringValue(details.get("move_to")), args, paramOrder,
                        stringValue(details.get("provenance")), stringValue(details.get("doc"))));
            }
        }

        return builder.build();
    }

    /**
     * Formats this mapping set as deterministic, sorted, diff-friendly UTF-8 YAML with LF endings.
     *
     * @return deterministic YAML string
     */
    public String toYaml() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("library", this.library);

        Map<String, Object> classSection = new LinkedHashMap<>();
        for (ClassMapping mapping : this.classes.values()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", mapping.mappedName());
            if (!mapping.provenance().isEmpty()) {
                entry.put("provenance", mapping.provenance());
            }
            if (!mapping.doc().isEmpty()) {
                entry.put("doc", mapping.doc());
            }
            classSection.put(mapping.originalName(), entry);
        }
        root.put("classes", classSection);

        Map<String, Object> fieldSection = new LinkedHashMap<>();
        for (FieldMapping mapping : this.fields.values()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", mapping.mappedName());
            if (mapping.isRelocated()) {
                entry.put("move_to", mapping.targetOwner());
            }
            if (!mapping.provenance().isEmpty()) {
                entry.put("provenance", mapping.provenance());
            }
            if (!mapping.doc().isEmpty()) {
                entry.put("doc", mapping.doc());
            }
            fieldSection.put(mapping.key(), entry);
        }
        root.put("fields", fieldSection);

        Map<String, Object> methodSection = new LinkedHashMap<>();
        for (MethodMapping mapping : this.methods.values()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            if (!mapping.isConstructor() || !"<init>".equals(mapping.mappedName())) {
                entry.put("name", mapping.mappedName());
            }
            if (mapping.isRelocated()) {
                entry.put("move_to", mapping.targetOwner());
            }
            if (mapping.hasParameterOrder()) {
                entry.put("param_order", new ArrayList<>(mapping.parameterOrder()));
            }
            if (!mapping.arguments().isEmpty()) {
                entry.put("arguments", new LinkedHashMap<>(mapping.arguments()));
            }
            if (!mapping.provenance().isEmpty()) {
                entry.put("provenance", mapping.provenance());
            }
            if (!mapping.doc().isEmpty()) {
                entry.put("doc", mapping.doc());
            }
            methodSection.put(mapping.key(), entry);
        }
        root.put("methods", methodSection);

        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setIndent(2);
        options.setWidth(120);
        options.setLineBreak(DumperOptions.LineBreak.UNIX);
        Representer representer = new Representer(options);
        Yaml yaml = new Yaml(representer, options);
        return yaml.dump(root);
    }

    /**
     * Writes this mapping set deterministically to {@code yamlPath}.
     *
     * @param yamlPath output YAML path
     * @throws IOException if writing fails
     */
    public void writeYaml(Path yamlPath) throws IOException {
        Objects.requireNonNull(yamlPath, "yamlPath");
        Path normalized = yamlPath.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(normalized, toYaml(), StandardCharsets.UTF_8);
    }

    /**
     * Returns the owning library name.
     *
     * @return library name
     */
    public String library() {
        return this.library;
    }

    /**
     * Returns all class mappings keyed by original internal name.
     *
     * @return sorted unmodifiable map of class mappings
     */
    public Map<String, ClassMapping> classes() {
        return this.classes;
    }

    /**
     * Returns all field mappings keyed by {@code owner.name descriptor}.
     *
     * @return sorted unmodifiable map of field mappings
     */
    public Map<String, FieldMapping> fields() {
        return this.fields;
    }

    /**
     * Returns all method mappings keyed by {@code owner.name descriptor}.
     *
     * @return sorted unmodifiable map of method mappings
     */
    public Map<String, MethodMapping> methods() {
        return this.methods;
    }

    /**
     * Reports whether this mapping set has no class, field, or method entries.
     *
     * @return {@code true} when empty
     */
    public boolean isEmpty() {
        return this.classes.isEmpty() && this.fields.isEmpty() && this.methods.isEmpty();
    }

    /**
     * Looks up a class mapping by original internal name.
     *
     * @param originalName original internal name
     * @return optional class mapping
     */
    public Optional<ClassMapping> findClass(String originalName) {
        return Optional.ofNullable(this.classes.get(originalName));
    }

    /**
     * Looks up a field mapping by original owner, name, and descriptor.
     *
     * @param owner original owner internal name
     * @param name original field name
     * @param descriptor original field descriptor
     * @return optional field mapping
     */
    public Optional<FieldMapping> findField(String owner, String name, String descriptor) {
        return Optional.ofNullable(this.fields.get(fieldKey(owner, name, descriptor)));
    }

    /**
     * Looks up a method mapping by original owner, name, and descriptor.
     *
     * @param owner original owner internal name
     * @param name original method name
     * @param descriptor original method descriptor
     * @return optional method mapping
     */
    public Optional<MethodMapping> findMethod(String owner, String name, String descriptor) {
        return Optional.ofNullable(this.methods.get(methodKey(owner, name, descriptor)));
    }

    /**
     * Creates a merged {@link MappingSet} combining this set with non-null overrides from
     * {@code overlay}.
     *
     * @param overlay additional or updated mapping entries
     * @return merged immutable mapping set
     */
    public MappingSet merge(MappingSet overlay) {
        Objects.requireNonNull(overlay, "overlay");
        Builder builder = toBuilder();
        for (ClassMapping mapping : overlay.classes.values()) {
            builder.putClass(mapping);
        }
        for (FieldMapping mapping : overlay.fields.values()) {
            builder.putField(mapping);
        }
        for (MethodMapping mapping : overlay.methods.values()) {
            builder.putMethod(mapping);
        }
        return builder.build();
    }

    /**
     * Creates a mutable {@link Builder} initialized with all entries in this mapping set.
     *
     * @return pre-populated builder
     */
    public Builder toBuilder() {
        Builder builder = builder(this.library);
        for (ClassMapping mapping : this.classes.values()) {
            builder.putClass(mapping);
        }
        for (FieldMapping mapping : this.fields.values()) {
            builder.putField(mapping);
        }
        for (MethodMapping mapping : this.methods.values()) {
            builder.putMethod(mapping);
        }
        return builder;
    }

    /**
     * Formats the canonical field key {@code owner.name descriptor}.
     *
     * @param owner original owner internal name
     * @param name original field name
     * @param descriptor original field descriptor
     * @return canonical key
     */
    public static String fieldKey(String owner, String name, String descriptor) {
        return owner + "." + name + " " + descriptor;
    }

    /**
     * Formats the canonical method key {@code owner.name descriptor}.
     *
     * @param owner original owner internal name
     * @param name original method name
     * @param descriptor original method descriptor
     * @return canonical key
     */
    public static String methodKey(String owner, String name, String descriptor) {
        return owner + "." + name + " " + descriptor;
    }

    /** Fluent builder for {@link MappingSet}. */
    public static final class Builder {

        private final String library;
        private final Map<String, ClassMapping> classes = new TreeMap<>();
        private final Map<String, FieldMapping> fields = new TreeMap<>();
        private final Map<String, MethodMapping> methods = new TreeMap<>();

        private Builder(String library) {
            this.library = requireNonBlank(library, "library");
        }

        /**
         * Adds or replaces a class mapping entry.
         *
         * @param mapping class mapping
         * @return this builder
         */
        public Builder putClass(ClassMapping mapping) {
            Objects.requireNonNull(mapping, "mapping");
            this.classes.put(mapping.originalName(), mapping);
            return this;
        }

        /**
         * Convenience overload adding a class rename entry.
         *
         * @param originalName original internal name
         * @param mappedName target internal name
         * @param provenance provenance reference
         * @param doc Javadoc comment
         * @return this builder
         */
        public Builder putClass(String originalName, String mappedName, String provenance,
                String doc) {
            return putClass(new ClassMapping(originalName, mappedName, provenance, doc));
        }

        /**
         * Adds or replaces a field mapping entry.
         *
         * @param mapping field mapping
         * @return this builder
         */
        public Builder putField(FieldMapping mapping) {
            Objects.requireNonNull(mapping, "mapping");
            this.fields.put(mapping.key(), mapping);
            return this;
        }

        /**
         * Adds or replaces a method mapping entry.
         *
         * @param mapping method mapping
         * @return this builder
         */
        public Builder putMethod(MethodMapping mapping) {
            Objects.requireNonNull(mapping, "mapping");
            this.methods.put(mapping.key(), mapping);
            return this;
        }

        /**
         * Builds an immutable {@link MappingSet}.
         *
         * @return immutable mapping set
         */
        public MappingSet build() {
            return new MappingSet(this.library, this.classes, this.fields, this.methods);
        }
    }

    private static String[] parseMemberKey(String key) {
        int space = key.indexOf(' ');
        if (space <= 0 || space == key.length() - 1) {
            throw new IllegalArgumentException(
                    "Expected member key 'owner.name descriptor': " + key);
        }
        String ownerAndName = key.substring(0, space);
        String descriptor = key.substring(space + 1).trim();
        int dot = ownerAndName.lastIndexOf('.');
        if (dot <= 0 || dot == ownerAndName.length() - 1) {
            throw new IllegalArgumentException("Expected owner.name in member key: " + key);
        }
        return new String[]{ownerAndName.substring(0, dot), ownerAndName.substring(dot + 1),
                descriptor};
    }

    private static String stringValue(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    private static String requireNonBlank(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must not be blank.");
        }
        return trimmed;
    }
}
