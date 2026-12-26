package org.open592.pipeline.deob;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.mapping.MappingRepository;
import org.open592.pipeline.mapping.MappingValidator;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Resolves two ZKM 4.5.0 bytecode-vs-Java-source name-resolution hazards while preserving exact
 * runtime semantics and all {@link NativeAbiGuard} invariants:
 * <ol>
 * <li>Renames fields whose obfuscated names shadow top-level unnamed-package classes referenced
 * statically within the same class hierarchy (eliminating JLS §6.5.2 {@code int cannot be
 * dereferenced} / {@code non-static variable cannot be referenced from a static context} errors).
 * </li>
 * <li>Disambiguates obfuscated same-name, same-arity method overloads that become ambiguous in Java
 * source when invoked with {@code null} or widening primitive literals.</li>
 * </ol>
 */
public final class ShadowingDisambiguatorTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.shadowing-disambiguator";

    private record FieldId(String owner, String name, String desc) {
    }

    private record MethodId(String owner, String name, String desc) {
    }

    private final NativeAbiGuard abiGuard = new NativeAbiGuard();

    /** Creates a new shadowing and overload disambiguator transformer. */
    public ShadowingDisambiguatorTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Disambiguates ZKM field-vs-class shadowing and ambiguous same-arity null-argument"
                + " method overloads for clean JDK 27 recompilation.";
    }

    /** {@inheritDoc} */
    @Override
    public TransformResult transform(BytecodeModel model, TransformContext context) {
        Objects.requireNonNull(model, "model");
        int visited = 0;
        int totalSites = 0;
        List<String> modified = new ArrayList<>();

        for (Library library : model.libraries()) {
            visited += library.size();
            totalSites += transformLibrary(library, modified);
        }

        return new TransformResult(ID, visited, modified.size(), totalSites, modified);
    }

    private int transformLibrary(Library library, List<String> modifiedClasses) {
        Set<String> unnamedClasses = new TreeSet<>();
        for (String name : library.classNames()) {
            if (!name.contains("/")) {
                unnamedClasses.add(name);
            }
        }
        Set<String> reflectedMembers = collectReflectedMemberStrings(library);

        Map<FieldId, String> fieldRenames = computeShadowedFieldRenames(library, unnamedClasses,
                reflectedMembers);
        Map<MethodId, String> methodRenames = computeAmbiguousOverloadRenames(library,
                reflectedMembers);

        if (fieldRenames.isEmpty() && methodRenames.isEmpty()) {
            return 0;
        }

        int totalSites = 0;
        for (ClassEntry entry : library.entries()) {
            AtomicInteger hits = new AtomicInteger();
            Remapper remapper = new DisambiguatingRemapper(library, fieldRenames, methodRenames,
                    hits);
            ClassNode remapped = new ClassNode(Opcodes.ASM9);
            entry.classNode().accept(new ClassRemapper(remapped, remapper));
            if (hits.get() > 0) {
                entry.replaceNode(remapped);
                totalSites += hits.get();
                modifiedClasses.add(entry.qualifiedId());
            }
        }
        return totalSites;
    }

    private Map<FieldId, String> computeShadowedFieldRenames(Library library,
            Set<String> unnamedClasses, Set<String> stringLiterals) {
        Set<FieldId> shadowed = new HashSet<>();

        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            Set<String> staticClassRefs = collectStaticClassRefs(node, unnamedClasses);
            if (staticClassRefs.isEmpty()) {
                continue;
            }
            String cursor = node.name;
            Set<String> visitedSupers = new HashSet<>();
            while (cursor != null && visitedSupers.add(cursor) && library.contains(cursor)) {
                ClassNode ancestor = library.require(cursor).classNode();
                for (FieldNode field : ancestor.fields) {
                    if (!staticClassRefs.contains(field.name)) {
                        continue;
                    }
                    if (isProtectedField(library.name(), ancestor.name, field, stringLiterals)) {
                        continue;
                    }
                    shadowed.add(new FieldId(ancestor.name, field.name, field.desc));
                }
                cursor = ancestor.superName;
            }
        }

        if (shadowed.isEmpty()) {
            return Map.of();
        }

        Map<String, Set<String>> usedFieldNamesByOwner = new HashMap<>();
        for (ClassEntry entry : library.entries()) {
            Set<String> names = new HashSet<>();
            String cursor = entry.internalName();
            Set<String> visited = new HashSet<>();
            while (cursor != null && visited.add(cursor) && library.contains(cursor)) {
                ClassNode ancestor = library.require(cursor).classNode();
                for (FieldNode field : ancestor.fields) {
                    names.add(field.name);
                }
                cursor = ancestor.superName;
            }
            usedFieldNamesByOwner.put(entry.internalName(), names);
        }

        Map<FieldId, String> renames = new HashMap<>();
        List<FieldId> sorted = new ArrayList<>(shadowed);
        sorted.sort((a, b) -> {
            int cmp = a.owner().compareTo(b.owner());
            if (cmp != 0) {
                return cmp;
            }
            cmp = a.name().compareTo(b.name());
            return cmp != 0 ? cmp : a.desc().compareTo(b.desc());
        });

        for (FieldId field : sorted) {
            Set<String> used = usedFieldNamesByOwner.computeIfAbsent(field.owner(),
                    ignored -> new HashSet<>());
            String candidate = "f_" + field.name();
            int suffix = 1;
            while (used.contains(candidate) || unnamedClasses.contains(candidate)) {
                candidate = "f_" + field.name() + "_" + suffix++;
            }
            used.add(candidate);
            renames.put(field, candidate);
        }
        return Collections.unmodifiableMap(renames);
    }

    private Map<MethodId, String> computeAmbiguousOverloadRenames(Library library,
            Set<String> stringLiterals) {
        Map<String, Set<String>> usedMethodNamesByOwner = new HashMap<>();
        Map<MethodId, Set<MethodId>> overridePartitions = buildOverridePartitions(library);
        Map<String, List<String>> supersByClass = new HashMap<>();
        Map<String, List<String>> subsByClass = new HashMap<>();

        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            Set<String> names = new HashSet<>();
            for (MethodNode method : node.methods) {
                names.add(method.name);
            }
            usedMethodNamesByOwner.put(entry.internalName(), names);
            List<String> supers = new ArrayList<>();
            if (node.superName != null) {
                supers.add(node.superName);
                subsByClass.computeIfAbsent(node.superName, ignored -> new ArrayList<>())
                        .add(node.name);
            }
            if (node.interfaces != null) {
                for (String iface : node.interfaces) {
                    supers.add(iface);
                    subsByClass.computeIfAbsent(iface, ignored -> new ArrayList<>()).add(node.name);
                }
            }
            supersByClass.put(node.name, supers);
        }

        Map<MethodId, String> renames = new HashMap<>();
        for (ClassEntry entry : library.entries()) {
            List<MethodId> visible = collectVisibleMethods(library, entry.internalName());
            Map<String, List<MethodId>> byNameAndArity = new TreeMap<>();
            for (MethodId method : visible) {
                if ("<init>".equals(method.name()) || "<clinit>".equals(method.name())) {
                    continue;
                }
                int arity = Type.getArgumentTypes(method.desc()).length;
                if (arity == 0) {
                    continue;
                }
                String groupKey = method.name() + "/" + arity;
                byNameAndArity.computeIfAbsent(groupKey, ignored -> new ArrayList<>()).add(method);
            }

            for (List<MethodId> group : byNameAndArity.values()) {
                if (group.size() < 2) {
                    continue;
                }
                for (int i = 0; i < group.size(); i++) {
                    for (int j = i + 1; j < group.size(); j++) {
                        MethodId m1 = group.get(i);
                        MethodId m2 = group.get(j);
                        if (m1.desc().equals(m2.desc())) {
                            continue;
                        }
                        String eff1 = renames.getOrDefault(m1, m1.name());
                        String eff2 = renames.getOrDefault(m2, m2.name());
                        if (!eff1.equals(eff2)) {
                            continue;
                        }
                        if (!areOverloadsPotentiallyAmbiguous(m1.desc(), m2.desc())) {
                            continue;
                        }
                        MethodId toRename = pickRenameCandidate(library, m1, m2, overridePartitions,
                                stringLiterals);
                        if (toRename == null) {
                            continue;
                        }
                        Set<MethodId> partition = overridePartitions.getOrDefault(toRename,
                                Set.of(toRename));
                        String newName = allocateMethodName(partition, toRename.name(),
                                usedMethodNamesByOwner, supersByClass, subsByClass);
                        for (MethodId member : partition) {
                            renames.put(member, newName);
                            usedMethodNamesByOwner
                                    .computeIfAbsent(member.owner(), ignored -> new HashSet<>())
                                    .add(newName);
                        }
                    }
                }
            }
        }
        return renames;
    }

    private MethodId pickRenameCandidate(Library library, MethodId m1, MethodId m2,
            Map<MethodId, Set<MethodId>> overridePartitions, Set<String> stringLiterals) {
        if (canRenameMethodPartition(library, m2, overridePartitions, stringLiterals)) {
            return m2;
        }
        if (canRenameMethodPartition(library, m1, overridePartitions, stringLiterals)) {
            return m1;
        }
        return null;
    }

    private boolean canRenameMethodPartition(Library library, MethodId target,
            Map<MethodId, Set<MethodId>> overridePartitions, Set<String> stringLiterals) {
        if (target.name().length() > 2
                || MappingValidator.PINNED_ENTRY_METHODS.contains(target.name())) {
            return false;
        }
        if (stringLiterals.contains(target.name())) {
            return false;
        }
        Set<MethodId> partition = overridePartitions.getOrDefault(target, Set.of(target));
        for (MethodId member : partition) {
            if (!library.contains(member.owner())) {
                return false;
            }
            if (isSharedSignLinkOwner(member.owner())) {
                return false;
            }
            ClassNode node = library.require(member.owner()).classNode();
            MethodNode methodNode = findMethod(node, member.name(), member.desc());
            if (methodNode == null) {
                continue;
            }
            if (this.abiGuard.isProtectedMethod(library.name(), member.owner(), member.name(),
                    member.desc(), methodNode.access)) {
                return false;
            }
            if (overridesExternalMethod(library, node, member.name(), member.desc())) {
                return false;
            }
        }
        return true;
    }

    private static boolean areOverloadsPotentiallyAmbiguous(String desc1, String desc2) {
        Type[] args1 = Type.getArgumentTypes(desc1);
        Type[] args2 = Type.getArgumentTypes(desc2);
        if (args1.length != args2.length) {
            return false;
        }
        for (int i = 0; i < args1.length; i++) {
            Type t1 = args1[i];
            Type t2 = args2[i];
            if (t1.equals(t2)) {
                continue;
            }
            if (isReferenceType(t1) && isReferenceType(t2)) {
                continue;
            }
            if (isNumericPrimitive(t1) && isNumericPrimitive(t2)) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean isReferenceType(Type type) {
        return type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY;
    }

    private static boolean isNumericPrimitive(Type type) {
        int sort = type.getSort();
        return sort == Type.BYTE || sort == Type.SHORT || sort == Type.CHAR || sort == Type.INT
                || sort == Type.LONG || sort == Type.FLOAT || sort == Type.DOUBLE;
    }

    private static String allocateMethodName(Set<MethodId> partition, String baseName,
            Map<String, Set<String>> usedByOwner, Map<String, List<String>> supersByClass,
            Map<String, List<String>> subsByClass) {
        Set<String> hierarchyClasses = collectHierarchyClasses(partition, supersByClass,
                subsByClass);
        int index = 1;
        while (true) {
            String candidate = baseName + "_m" + index++;
            boolean collides = false;
            for (String owner : hierarchyClasses) {
                if (usedByOwner.getOrDefault(owner, Set.of()).contains(candidate)) {
                    collides = true;
                    break;
                }
            }
            if (!collides) {
                return candidate;
            }
        }
    }

    private static Set<String> collectHierarchyClasses(Set<MethodId> partition,
            Map<String, List<String>> supersByClass, Map<String, List<String>> subsByClass) {
        Set<String> related = new HashSet<>();
        Deque<String> up = new ArrayDeque<>();
        Deque<String> down = new ArrayDeque<>();
        for (MethodId member : partition) {
            if (related.add(member.owner())) {
                up.add(member.owner());
                down.add(member.owner());
            }
        }
        Set<String> visitedUp = new HashSet<>(related);
        while (!up.isEmpty()) {
            String current = up.poll();
            for (String sup : supersByClass.getOrDefault(current, List.of())) {
                if (visitedUp.add(sup)) {
                    related.add(sup);
                    up.add(sup);
                }
            }
        }
        Set<String> visitedDown = new HashSet<>(related);
        while (!down.isEmpty()) {
            String current = down.poll();
            for (String sub : subsByClass.getOrDefault(current, List.of())) {
                if (visitedDown.add(sub)) {
                    related.add(sub);
                    down.add(sub);
                }
            }
        }
        return related;
    }

    private static List<MethodId> collectVisibleMethods(Library library, String startOwner) {
        List<MethodId> visible = new ArrayList<>();
        Set<String> seenDescriptors = new HashSet<>();
        String cursor = startOwner;
        Set<String> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor) && library.contains(cursor)) {
            ClassNode node = library.require(cursor).classNode();
            for (MethodNode method : node.methods) {
                if (!cursor.equals(startOwner) && (method.access & Opcodes.ACC_PRIVATE) != 0) {
                    continue;
                }
                String sig = method.name + method.desc;
                if (seenDescriptors.add(sig)) {
                    visible.add(new MethodId(cursor, method.name, method.desc));
                }
            }
            cursor = node.superName;
        }
        return visible;
    }

    private static Map<MethodId, Set<MethodId>> buildOverridePartitions(Library library) {
        Map<MethodId, MethodId> parent = new HashMap<>();
        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            for (MethodNode method : node.methods) {
                if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0
                        || "<init>".equals(method.name) || "<clinit>".equals(method.name)) {
                    continue;
                }
                MethodId id = new MethodId(node.name, method.name, method.desc);
                parent.putIfAbsent(id, id);
                linkAncestors(library, node, id, parent);
            }
        }
        Map<MethodId, Set<MethodId>> groups = new HashMap<>();
        for (MethodId id : parent.keySet()) {
            MethodId root = findRoot(parent, id);
            groups.computeIfAbsent(root, ignored -> new HashSet<>()).add(id);
        }
        Map<MethodId, Set<MethodId>> byMember = new HashMap<>();
        for (Set<MethodId> group : groups.values()) {
            for (MethodId member : group) {
                byMember.put(member, group);
            }
        }
        return byMember;
    }

    private static void linkAncestors(Library library, ClassNode node, MethodId child,
            Map<MethodId, MethodId> parent) {
        List<String> supers = new ArrayList<>();
        if (node.superName != null) {
            supers.add(node.superName);
        }
        if (node.interfaces != null) {
            supers.addAll(node.interfaces);
        }
        Set<String> visited = new HashSet<>();
        while (!supers.isEmpty()) {
            String sup = supers.remove(supers.size() - 1);
            if (!visited.add(sup) || !library.contains(sup)) {
                continue;
            }
            ClassNode supNode = library.require(sup).classNode();
            MethodNode supMethod = findMethod(supNode, child.name(), child.desc());
            if (supMethod != null
                    && (supMethod.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) {
                MethodId supId = new MethodId(sup, child.name(), child.desc());
                parent.putIfAbsent(supId, supId);
                MethodId r1 = findRoot(parent, child);
                MethodId r2 = findRoot(parent, supId);
                if (!r1.equals(r2)) {
                    parent.put(r2, r1);
                }
            }
            if (supNode.superName != null) {
                supers.add(supNode.superName);
            }
            if (supNode.interfaces != null) {
                supers.addAll(supNode.interfaces);
            }
        }
    }

    private static MethodId findRoot(Map<MethodId, MethodId> parent, MethodId id) {
        MethodId cursor = id;
        while (!cursor.equals(parent.get(cursor))) {
            cursor = parent.get(cursor);
        }
        return cursor;
    }

    private static boolean overridesExternalMethod(Library library, ClassNode node, String name,
            String desc) {
        List<String> queue = new ArrayList<>();
        if (node.superName != null) {
            queue.add(node.superName);
        }
        if (node.interfaces != null) {
            queue.addAll(node.interfaces);
        }
        Set<String> visited = new HashSet<>();
        while (!queue.isEmpty()) {
            String current = queue.remove(queue.size() - 1);
            if (!visited.add(current)) {
                continue;
            }
            if (library.contains(current)) {
                ClassNode sup = library.require(current).classNode();
                if (sup.superName != null) {
                    queue.add(sup.superName);
                }
                if (sup.interfaces != null) {
                    queue.addAll(sup.interfaces);
                }
            } else {
                try {
                    Class<?> loaded = Class.forName(current.replace('/', '.'), false,
                            ShadowingDisambiguatorTransformer.class.getClassLoader());
                    for (java.lang.reflect.Method m : loaded.getMethods()) {
                        if (name.equals(m.getName()) && desc.equals(Type.getMethodDescriptor(m))) {
                            return true;
                        }
                    }
                    for (java.lang.reflect.Method m : loaded.getDeclaredMethods()) {
                        if (name.equals(m.getName()) && desc.equals(Type.getMethodDescriptor(m))) {
                            return true;
                        }
                    }
                } catch (ClassNotFoundException | LinkageError ignored) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isProtectedField(String libraryName, String owner, FieldNode field,
            Set<String> stringLiterals) {
        if (this.abiGuard.isProtectedField(libraryName, owner, field.name, field.desc)) {
            return true;
        }
        if (isSharedSignLinkOwner(owner) && (field.access & Opcodes.ACC_PUBLIC) != 0) {
            return true;
        }
        return stringLiterals.contains(field.name);
    }

    private static boolean isSharedSignLinkOwner(String owner) {
        return MappingRepository.SHARED_SIGNLINK_CLASSES.contains(owner) || "SignLink".equals(owner)
                || "MonotonicClock".equals(owner) || "AudioPlayer".equals(owner)
                || "SignLinkTask".equals(owner) || "BufferedFile".equals(owner);
    }

    private static Set<String> collectStaticClassRefs(ClassNode node, Set<String> unnamedClasses) {
        Set<String> refs = new HashSet<>();
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof FieldInsnNode fieldInsn
                        && (fieldInsn.getOpcode() == Opcodes.GETSTATIC
                                || fieldInsn.getOpcode() == Opcodes.PUTSTATIC)
                        && unnamedClasses.contains(fieldInsn.owner)) {
                    refs.add(fieldInsn.owner);
                } else if (insn instanceof MethodInsnNode methodInsn
                        && methodInsn.getOpcode() == Opcodes.INVOKESTATIC
                        && unnamedClasses.contains(methodInsn.owner)) {
                    refs.add(methodInsn.owner);
                }
            }
        }
        return refs;
    }

    private static Set<String> collectReflectedMemberStrings(Library library) {
        Set<String> reflected = new HashSet<>();
        for (ClassEntry entry : library.entries()) {
            for (MethodNode method : entry.classNode().methods) {
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode call && "java/lang/Class".equals(call.owner)
                            && ("getField".equals(call.name) || "getDeclaredField".equals(call.name)
                                    || "getMethod".equals(call.name)
                                    || "getDeclaredMethod".equals(call.name))) {
                        AbstractInsnNode prev = DeobInsnUtils.previousReal(call);
                        if (prev instanceof LdcInsnNode ldc && ldc.cst instanceof String literal) {
                            reflected.add(literal);
                        }
                        AbstractInsnNode prev2 = prev != null
                                ? DeobInsnUtils.previousReal(prev)
                                : null;
                        if (prev2 instanceof LdcInsnNode ldc && ldc.cst instanceof String literal) {
                            reflected.add(literal);
                        }
                    }
                }
            }
        }
        return reflected;
    }

    private static MethodNode findMethod(ClassNode node, String name, String desc) {
        for (MethodNode method : node.methods) {
            if (name.equals(method.name) && desc.equals(method.desc)) {
                return method;
            }
        }
        return null;
    }

    private static FieldNode findField(ClassNode node, String name, String desc) {
        for (FieldNode field : node.fields) {
            if (name.equals(field.name) && desc.equals(field.desc)) {
                return field;
            }
        }
        return null;
    }

    private static final class DisambiguatingRemapper extends Remapper {

        private final Library library;
        private final Map<FieldId, String> fieldRenames;
        private final Map<MethodId, String> methodRenames;
        private final AtomicInteger hits;

        private DisambiguatingRemapper(Library library, Map<FieldId, String> fieldRenames,
                Map<MethodId, String> methodRenames, AtomicInteger hits) {
            super(Opcodes.ASM9);
            this.library = library;
            this.fieldRenames = fieldRenames;
            this.methodRenames = methodRenames;
            this.hits = hits;
        }

        @Override
        public String mapFieldName(String owner, String name, String descriptor) {
            String direct = this.fieldRenames.get(new FieldId(owner, name, descriptor));
            if (direct != null) {
                this.hits.incrementAndGet();
                return direct;
            }
            String cursor = owner;
            Set<String> visited = new HashSet<>();
            while (cursor != null && visited.add(cursor) && this.library.contains(cursor)) {
                ClassNode node = this.library.require(cursor).classNode();
                if (findField(node, name, descriptor) != null) {
                    String inherited = this.fieldRenames.get(new FieldId(cursor, name, descriptor));
                    if (inherited != null) {
                        this.hits.incrementAndGet();
                        return inherited;
                    }
                    return name;
                }
                cursor = node.superName;
            }
            return name;
        }

        @Override
        public String mapMethodName(String owner, String name, String descriptor) {
            String direct = this.methodRenames.get(new MethodId(owner, name, descriptor));
            if (direct != null) {
                this.hits.incrementAndGet();
                return direct;
            }
            String cursor = owner;
            Set<String> visited = new HashSet<>();
            while (cursor != null && visited.add(cursor) && this.library.contains(cursor)) {
                ClassNode node = this.library.require(cursor).classNode();
                if (findMethod(node, name, descriptor) != null) {
                    String inherited = this.methodRenames
                            .get(new MethodId(cursor, name, descriptor));
                    if (inherited != null) {
                        this.hits.incrementAndGet();
                        return inherited;
                    }
                    return name;
                }
                cursor = node.superName;
            }
            return name;
        }
    }
}
