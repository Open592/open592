package org.open592.pipeline.model;

import java.util.Objects;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

/**
 * Isolated class representation pairing an ASM {@link ClassNode} with its owning component library
 * ({@code library!internalName}).
 */
public final class ClassEntry {

    private static final int JAVA_6_MAJOR_VERSION = 50;

    private final String library;
    private ClassNode classNode;

    /**
     * Constructs a class entry wrapping an existing ASM {@link ClassNode}.
     *
     * @param library owning component library name (for example {@code "client"} or
     *            {@code "loader"})
     * @param classNode parsed ASM class tree
     */
    public ClassEntry(String library, ClassNode classNode) {
        this.library = Objects.requireNonNull(library, "library");
        this.classNode = Objects.requireNonNull(classNode, "classNode");
    }

    /**
     * Parses raw JVM bytecode into a {@link ClassEntry} scoped to {@code library}.
     *
     * @param library owning component library name
     * @param bytecode raw JVM classfile bytes
     * @return parsed class entry
     */
    public static ClassEntry fromBytecode(String library, byte[] bytecode) {
        Objects.requireNonNull(library, "library");
        Objects.requireNonNull(bytecode, "bytecode");
        ClassNode node = new ClassNode(Opcodes.ASM9);
        ClassReader reader = new ClassReader(bytecode);
        reader.accept(node, 0);
        return new ClassEntry(library, node);
    }

    /**
     * Returns the owning component library name.
     *
     * @return library name
     */
    public String library() {
        return this.library;
    }

    /**
     * Returns the JVM internal class name (for example {@code "o"} or {@code "jaggl/OpenGL"}).
     *
     * @return internal class name
     */
    public String internalName() {
        return this.classNode.name;
    }

    /**
     * Returns the component-qualified identifier in {@code library!internalName} format.
     *
     * @return qualified class identifier
     */
    public String qualifiedId() {
        return this.library + "!" + this.classNode.name;
    }

    /**
     * Returns the mutable ASM {@link ClassNode} representing this class.
     *
     * @return ASM class node
     */
    public ClassNode classNode() {
        return this.classNode;
    }

    /**
     * Replaces the underlying ASM {@link ClassNode} after a tree or remapping transform.
     *
     * @param updatedNode replacement class node
     */
    public void replaceNode(ClassNode updatedNode) {
        this.classNode = Objects.requireNonNull(updatedNode, "updatedNode");
    }

    /**
     * Serializes the current {@link ClassNode} back into JVM classfile bytes, computing max stack
     * and locals (plus stack map frames for class major version 50+).
     *
     * @param classPath class path used to resolve common supertypes when computing frames, may be
     *            {@code null}
     * @return serialized JVM classfile bytes
     */
    public byte[] toBytecode(ClassPath classPath) {
        int majorVersion = this.classNode.version & 0xFFFF;
        int flags = majorVersion >= JAVA_6_MAJOR_VERSION
                ? (ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES)
                : ClassWriter.COMPUTE_MAXS;
        ClassWriter writer = new ClassPathAwareWriter(flags, classPath);
        this.classNode.accept(writer);
        return writer.toByteArray();
    }

    /**
     * Creates an independent deep copy of this entry via bytecode round-tripping.
     *
     * @param classPath optional class path for serialization
     * @return cloned class entry
     */
    public ClassEntry copy(ClassPath classPath) {
        return fromBytecode(this.library, toBytecode(classPath));
    }

    private static final class ClassPathAwareWriter extends ClassWriter {

        private final ClassPath classPath;

        private ClassPathAwareWriter(int flags, ClassPath classPath) {
            super(flags);
            this.classPath = classPath;
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            if (this.classPath != null) {
                return this.classPath.findCommonSuperClass(type1, type2);
            }
            try {
                return super.getCommonSuperClass(type1, type2);
            } catch (RuntimeException ignored) {
                return "java/lang/Object";
            }
        }
    }
}
