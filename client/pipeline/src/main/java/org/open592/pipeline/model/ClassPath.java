package org.open592.pipeline.model;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Ordered multi-component class path providing component-isolated lookup ({@code library!name}) and
 * common-superclass resolution for ASM frame computation.
 */
public final class ClassPath {

    private static final String JAVA_LANG_OBJECT = "java/lang/Object";

    private final Map<String, Library> libraries = new LinkedHashMap<>();

    /** Creates an empty class path. */
    public ClassPath() {
    }

    /**
     * Registers or replaces a component library on this class path.
     *
     * @param library component library to register
     */
    public void addLibrary(Library library) {
        Objects.requireNonNull(library, "library");
        this.libraries.put(library.name(), library);
    }

    /**
     * Looks up a registered component library by name.
     *
     * @param name library identifier
     * @return optional matching library
     */
    public Optional<Library> findLibrary(String name) {
        Objects.requireNonNull(name, "name");
        return Optional.ofNullable(this.libraries.get(name));
    }

    /**
     * Requires a registered component library to exist.
     *
     * @param name library identifier
     * @return matching library
     */
    public Library requireLibrary(String name) {
        return findLibrary(name)
                .orElseThrow(() -> new IllegalArgumentException("Unknown library: " + name));
    }

    /**
     * Returns all registered component libraries in deterministic registration order.
     *
     * @return unmodifiable collection of libraries
     */
    public Collection<Library> libraries() {
        return Collections.unmodifiableCollection(this.libraries.values());
    }

    /**
     * Looks up a class by component-qualified identifier ({@code library!internalName}).
     *
     * @param qualifiedId identifier in {@code library!internalName} format
     * @return optional matching class entry
     */
    public Optional<ClassEntry> findQualified(String qualifiedId) {
        Objects.requireNonNull(qualifiedId, "qualifiedId");
        int bang = qualifiedId.indexOf('!');
        if (bang <= 0 || bang == qualifiedId.length() - 1) {
            throw new IllegalArgumentException(
                    "Expected qualified class ID in library!name form: " + qualifiedId);
        }
        String libraryName = qualifiedId.substring(0, bang);
        String internalName = qualifiedId.substring(bang + 1);
        return findLibrary(libraryName).flatMap(lib -> lib.find(internalName));
    }

    /**
     * Searches registered libraries in order for the first class matching {@code internalName}.
     *
     * @param internalName JVM internal class name
     * @return optional matching class entry
     */
    public Optional<ClassEntry> findAny(String internalName) {
        Objects.requireNonNull(internalName, "internalName");
        for (Library library : this.libraries.values()) {
            Optional<ClassEntry> found = library.find(internalName);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    /**
     * Resolves the nearest common superclass of two JVM internal type names across loaded libraries
     * and the host JDK/runtime classpath.
     *
     * @param type1 first JVM internal type name
     * @param type2 second JVM internal type name
     * @return common superclass internal name, defaulting to {@code "java/lang/Object"}
     */
    public String findCommonSuperClass(String type1, String type2) {
        if (type1.equals(type2)) {
            return type1;
        }
        Set<String> ancestors1 = collectSuperChain(type1);
        String cursor = type2;
        Set<String> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            if (ancestors1.contains(cursor)) {
                return cursor;
            }
            cursor = resolveSuperName(cursor);
        }
        return JAVA_LANG_OBJECT;
    }

    private Set<String> collectSuperChain(String startType) {
        Set<String> ancestors = new HashSet<>();
        String cursor = startType;
        while (cursor != null && ancestors.add(cursor)) {
            cursor = resolveSuperName(cursor);
        }
        ancestors.add(JAVA_LANG_OBJECT);
        return ancestors;
    }

    private String resolveSuperName(String internalName) {
        if (JAVA_LANG_OBJECT.equals(internalName)) {
            return null;
        }
        Optional<ClassEntry> entry = findAny(internalName);
        if (entry.isPresent()) {
            return entry.get().classNode().superName;
        }
        try {
            Class<?> loaded = Class.forName(internalName.replace('/', '.'), false,
                    ClassPath.class.getClassLoader());
            Class<?> superClass = loaded.getSuperclass();
            return superClass != null ? superClass.getName().replace('.', '/') : JAVA_LANG_OBJECT;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return JAVA_LANG_OBJECT;
        }
    }
}
