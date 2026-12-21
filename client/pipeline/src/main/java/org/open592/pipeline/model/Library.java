package org.open592.pipeline.model;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Isolated component library (such as {@code client}, {@code loader}, {@code signlink},
 * {@code unpack}, {@code unpackclass}, or {@code appletviewer}) preventing obfuscated class name
 * collisions across components.
 */
public final class Library {

    private final String name;
    private final Map<String, ClassEntry> classes = new TreeMap<>();

    /**
     * Creates an empty named component library.
     *
     * @param name unique library identifier
     */
    public Library(String name) {
        this.name = Objects.requireNonNull(name, "name").trim();
        if (this.name.isEmpty()) {
            throw new IllegalArgumentException("Library name must not be blank.");
        }
    }

    /**
     * Creates a library populated from a map of internal class names to raw classfile bytes.
     *
     * @param name unique library identifier
     * @param bytecodeByInternalName class bytes keyed by internal name
     * @return populated component library
     */
    public static Library fromBytecodeMap(String name, Map<String, byte[]> bytecodeByInternalName) {
        Objects.requireNonNull(bytecodeByInternalName, "bytecodeByInternalName");
        Library library = new Library(name);
        for (Map.Entry<String, byte[]> entry : bytecodeByInternalName.entrySet()) {
            library.putBytes(entry.getValue());
        }
        return library;
    }

    /**
     * Returns the library identifier.
     *
     * @return library name
     */
    public String name() {
        return this.name;
    }

    /**
     * Adds or replaces a parsed {@link ClassEntry} in this library.
     *
     * @param entry class entry belonging to this library
     */
    public void put(ClassEntry entry) {
        Objects.requireNonNull(entry, "entry");
        if (!this.name.equals(entry.library())) {
            throw new IllegalArgumentException("ClassEntry belongs to library '" + entry.library()
                    + "', expected '" + this.name + "'.");
        }
        this.classes.put(entry.internalName(), entry);
    }

    /**
     * Parses raw JVM bytecode and inserts the resulting {@link ClassEntry} into this library.
     *
     * @param bytecode raw JVM classfile bytes
     * @return inserted class entry
     */
    public ClassEntry putBytes(byte[] bytecode) {
        ClassEntry entry = ClassEntry.fromBytecode(this.name, bytecode);
        this.classes.put(entry.internalName(), entry);
        return entry;
    }

    /**
     * Looks up a class by internal name within this library.
     *
     * @param internalName JVM internal class name
     * @return optional matching class entry
     */
    public Optional<ClassEntry> find(String internalName) {
        Objects.requireNonNull(internalName, "internalName");
        return Optional.ofNullable(this.classes.get(internalName));
    }

    /**
     * Requires a class to exist within this library.
     *
     * @param internalName JVM internal class name
     * @return matching class entry
     */
    public ClassEntry require(String internalName) {
        return find(internalName).orElseThrow(() -> new IllegalArgumentException(
                "Missing class " + this.name + "!" + internalName));
    }

    /**
     * Reports whether this library contains a class with the given internal name.
     *
     * @param internalName JVM internal class name
     * @return {@code true} if present
     */
    public boolean contains(String internalName) {
        return this.classes.containsKey(internalName);
    }

    /**
     * Removes a class from this library by internal name.
     *
     * @param internalName JVM internal class name
     * @return removed entry, or {@code null} if absent
     */
    public ClassEntry remove(String internalName) {
        return this.classes.remove(internalName);
    }

    /**
     * Returns all class entries in deterministic sorted internal-name order.
     *
     * @return unmodifiable collection of class entries
     */
    public Collection<ClassEntry> entries() {
        return Collections.unmodifiableCollection(this.classes.values());
    }

    /**
     * Returns all internal class names in deterministic sorted order.
     *
     * @return unmodifiable set of internal class names
     */
    public Set<String> classNames() {
        return Collections.unmodifiableSet(this.classes.keySet());
    }

    /**
     * Returns the number of classes in this library.
     *
     * @return class count
     */
    public int size() {
        return this.classes.size();
    }

    /**
     * Creates an independent deep copy of this library and every contained class.
     *
     * @param classPath optional class path used during bytecode serialization
     * @return cloned library
     */
    public Library copy(ClassPath classPath) {
        Library clone = new Library(this.name);
        for (ClassEntry entry : this.classes.values()) {
            clone.put(entry.copy(classPath));
        }
        return clone;
    }
}
