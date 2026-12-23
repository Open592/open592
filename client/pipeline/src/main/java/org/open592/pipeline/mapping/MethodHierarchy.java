package org.open592.pipeline.mapping;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;

/**
 * Disjoint-set override hierarchy over non-static, non-private methods in a {@link Library},
 * linking overrides across internal superclasses, interfaces, and external/JDK supertypes.
 */
public final class MethodHierarchy {

    /**
     * Method identity key within an override hierarchy partition.
     *
     * @param owner declaring class internal name
     * @param name method name
     * @param descriptor JVM method descriptor
     */
    public record MemberKey(String owner, String name, String descriptor) {
    }

    private final Map<MemberKey, MemberKey> parent = new HashMap<>();
    private final Map<String, List<String>> directSupers = new HashMap<>();

    private MethodHierarchy() {
    }

    /**
     * Builds the virtual method override hierarchy for {@code library}.
     *
     * @param library component library
     * @return constructed override hierarchy
     */
    public static MethodHierarchy build(Library library) {
        MethodHierarchy hierarchy = new MethodHierarchy();

        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            List<String> supers = new ArrayList<>();
            if (node.superName != null) {
                supers.add(node.superName);
            }
            if (node.interfaces != null) {
                supers.addAll(node.interfaces);
            }
            hierarchy.directSupers.put(node.name, supers);
        }

        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            for (MethodNode method : node.methods) {
                if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0
                        || "<init>".equals(method.name) || "<clinit>".equals(method.name)) {
                    continue;
                }
                MemberKey declared = new MemberKey(node.name, method.name, method.desc);
                hierarchy.ensure(declared);
                hierarchy.linkWithAncestors(library, node.name, method.name, method.desc, declared);
            }
        }

        return hierarchy;
    }

    /**
     * Finds the canonical root representative for {@code key}'s override partition.
     *
     * @param key member key
     * @return partition root
     */
    public MemberKey findRoot(MemberKey key) {
        MemberKey existing = this.parent.get(key);
        if (existing == null) {
            return key;
        }
        MemberKey cursor = key;
        while (!cursor.equals(this.parent.get(cursor))) {
            cursor = this.parent.get(cursor);
        }
        MemberKey compress = key;
        while (!compress.equals(cursor)) {
            MemberKey next = this.parent.get(compress);
            this.parent.put(compress, cursor);
            compress = next;
        }
        return cursor;
    }

    /**
     * Returns all members sharing {@code key}'s override partition.
     *
     * @param key member key
     * @return unmodifiable partition members
     */
    public Set<MemberKey> partitionOf(MemberKey key) {
        MemberKey root = findRoot(key);
        Set<MemberKey> members = new HashSet<>();
        for (MemberKey candidate : this.parent.keySet()) {
            if (findRoot(candidate).equals(root)) {
                members.add(candidate);
            }
        }
        if (members.isEmpty()) {
            members.add(key);
        }
        return Collections.unmodifiableSet(members);
    }

    /**
     * Resolves a virtual call targeting {@code owner.name(descriptor)} to its partition root.
     *
     * @param owner call receiver owner internal name
     * @param name method name
     * @param descriptor method descriptor
     * @return partition root, or {@code null} when not declared in {@code library}
     */
    public MemberKey resolveInHierarchy(String owner, String name, String descriptor) {
        MemberKey direct = new MemberKey(owner, name, descriptor);
        if (this.parent.containsKey(direct)) {
            return findRoot(direct);
        }
        Deque<String> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        queue.add(owner);
        visited.add(owner);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            MemberKey candidate = new MemberKey(current, name, descriptor);
            if (this.parent.containsKey(candidate)) {
                return findRoot(candidate);
            }
            for (String sup : this.directSupers.getOrDefault(current, List.of())) {
                if (visited.add(sup)) {
                    queue.add(sup);
                }
            }
        }
        return null;
    }

    private void linkWithAncestors(Library library, String startOwner, String name,
            String descriptor, MemberKey childKey) {
        Deque<String> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        for (String sup : this.directSupers.getOrDefault(startOwner, List.of())) {
            if (visited.add(sup)) {
                queue.add(sup);
            }
        }
        while (!queue.isEmpty()) {
            String ancestor = queue.poll();
            if (library.contains(ancestor)) {
                ClassNode ancestorNode = library.require(ancestor).classNode();
                MethodNode match = MappingValidator.findMethod(ancestorNode, name, descriptor);
                if (match != null
                        && (match.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) {
                    union(childKey, new MemberKey(ancestor, name, descriptor));
                }
                for (String nextSup : this.directSupers.getOrDefault(ancestor, List.of())) {
                    if (visited.add(nextSup)) {
                        queue.add(nextSup);
                    }
                }
            } else {
                if (externalClassDeclaresMethod(ancestor, name, descriptor)) {
                    union(childKey, new MemberKey(ancestor, name, descriptor));
                }
                for (String nextSup : externalSupers(ancestor)) {
                    if (visited.add(nextSup)) {
                        queue.add(nextSup);
                    }
                }
            }
        }
    }

    private void ensure(MemberKey key) {
        this.parent.putIfAbsent(key, key);
    }

    private void union(MemberKey a, MemberKey b) {
        ensure(a);
        ensure(b);
        MemberKey rootA = findRoot(a);
        MemberKey rootB = findRoot(b);
        if (!rootA.equals(rootB)) {
            this.parent.put(rootB, rootA);
        }
    }

    private static boolean externalClassDeclaresMethod(String internalName, String name,
            String descriptor) {
        try {
            Class<?> loaded = Class.forName(internalName.replace('/', '.'), false,
                    MethodHierarchy.class.getClassLoader());
            for (Method method : loaded.getDeclaredMethods()) {
                if (name.equals(method.getName())
                        && descriptor.equals(Type.getMethodDescriptor(method))) {
                    return true;
                }
            }
            return false;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    private static List<String> externalSupers(String internalName) {
        try {
            Class<?> loaded = Class.forName(internalName.replace('/', '.'), false,
                    MethodHierarchy.class.getClassLoader());
            List<String> supers = new ArrayList<>();
            if (loaded.getSuperclass() != null) {
                supers.add(loaded.getSuperclass().getName().replace('.', '/'));
            }
            for (Class<?> iface : loaded.getInterfaces()) {
                supers.add(iface.getName().replace('.', '/'));
            }
            return List.copyOf(supers);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return List.of();
        }
    }
}
