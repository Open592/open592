package org.open592.pipeline.mapping;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.ParameterNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Applies validated {@link MappingRepository} class, field, method, and parameter renames via ASM
 * {@link ClassRemapper} with full override-hierarchy propagation, SignLink ABI synchronization,
 * reflective {@code Class.forName} literal updates, targeted cross-package visibility widening, and
 * strict {@link NativeAbiGuard} validation before and after remapping.
 */
public final class MappingRemapperTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "mapping.remap";

    private final MappingRepository repository;
    private final NativeAbiGuard abiGuard;

    /**
     * Constructs a remapping transformer applying a single library's {@link MappingSet}.
     *
     * @param mappingSet library mappings to apply
     */
    public MappingRemapperTransformer(MappingSet mappingSet) {
        this(MappingRepository.of(mappingSet), new NativeAbiGuard());
    }

    /**
     * Constructs a remapping transformer applying all libraries in {@code repository}.
     *
     * @param repository multi-library mapping repository
     */
    public MappingRemapperTransformer(MappingRepository repository) {
        this(repository, new NativeAbiGuard());
    }

    /**
     * Constructs a remapping transformer with an explicit {@link NativeAbiGuard}.
     *
     * @param repository multi-library mapping repository
     * @param abiGuard JNI ABI protection guard
     */
    public MappingRemapperTransformer(MappingRepository repository, NativeAbiGuard abiGuard) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.abiGuard = Objects.requireNonNull(abiGuard, "abiGuard");
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Applies hierarchy-aware class, field, method, and parameter mappings validated"
                + " against NativeAbiGuard.";
    }

    /** {@inheritDoc} */
    @Override
    public TransformResult transform(BytecodeModel model, TransformContext context) {
        Objects.requireNonNull(model, "model");
        if (this.repository.isEmpty()) {
            return new TransformResult(ID, model.totalClassCount(), 0, 0, List.of());
        }

        NativeAbiGuard.Snapshot baseline = this.abiGuard.capture(model);
        MappingValidator validator = new MappingValidator(this.abiGuard);
        validator.validateOrThrow(model, this.repository);

        int visited = 0;
        int totalSites = 0;
        List<String> modified = new ArrayList<>();

        for (Library library : model.libraries()) {
            visited += library.size();
            MappingSet mappings = this.repository.effectiveForLibrary(library.name());
            if (mappings.isEmpty()) {
                continue;
            }
            totalSites += remapLibrary(library, mappings, this.abiGuard, modified);
        }

        this.abiGuard.verifyOrThrow(model, baseline);
        return new TransformResult(ID, visited, modified.size(), totalSites, modified);
    }

    private static int remapLibrary(Library library, MappingSet mappings, NativeAbiGuard abiGuard,
            List<String> modifiedClasses) {
        Map<String, String> classMap = new HashMap<>();
        for (MappingSet.ClassMapping cm : mappings.classes().values()) {
            if (library.contains(cm.originalName()) && !cm.originalName().equals(cm.mappedName())) {
                classMap.put(cm.originalName(), cm.mappedName());
            }
        }

        Map<String, String> fieldMap = new HashMap<>();
        List<StaticMemberRelocator.FieldRelocation> fieldRelocations = new ArrayList<>();
        int relocTempIdx = 0;
        for (MappingSet.FieldMapping fm : mappings.fields().values()) {
            if (!library.contains(fm.originalOwner())) {
                continue;
            }
            String remappedName = fm.mappedName();
            if (fm.isRelocated()) {
                String sourceMappedOwner = classMap.getOrDefault(fm.originalOwner(),
                        fm.originalOwner());
                if (!sourceMappedOwner.equals(fm.targetOwner())) {
                    ClassNode sourceNode = library.require(fm.originalOwner()).classNode();
                    boolean collidesOnSource = hasOtherFieldNamed(sourceNode, fm.originalName(),
                            fm.originalDescriptor(), fm.mappedName());
                    if (collidesOnSource) {
                        remappedName = "__open592_reloc_f_" + relocTempIdx++;
                    }
                    String mappedDesc = MappingValidator.remapDescriptor(fm.originalDescriptor(),
                            classMap);
                    fieldRelocations
                            .add(new StaticMemberRelocator.FieldRelocation(sourceMappedOwner,
                                    remappedName, mappedDesc, fm.targetOwner(), fm.mappedName()));
                }
            }
            if (!fm.originalName().equals(remappedName)) {
                fieldMap.put(fm.key(), remappedName);
            }
        }

        MethodHierarchy hierarchy = MethodHierarchy.build(library);
        Map<MethodHierarchy.MemberKey, String> virtualMethodRenames = new HashMap<>();
        Map<String, String> directMethodRenames = new HashMap<>();
        Map<MethodHierarchy.MemberKey, Map<Integer, String>> virtualParamNames = new HashMap<>();
        Map<MethodHierarchy.MemberKey, List<Integer>> virtualParamOrders = new HashMap<>();
        List<StaticMemberRelocator.MethodRelocation> methodRelocations = new ArrayList<>();
        List<ParameterRewriter.RewritePlan> pendingReorders = new ArrayList<>();
        for (MappingSet.MethodMapping mm : mappings.methods().values()) {
            if (!library.contains(mm.originalOwner())) {
                continue;
            }
            MethodNode node = MappingValidator.findMethod(
                    library.require(mm.originalOwner()).classNode(), mm.originalName(),
                    mm.originalDescriptor());
            if (node == null) {
                continue;
            }
            boolean isVirtual = (node.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                    && !"<init>".equals(mm.originalName()) && !"<clinit>".equals(mm.originalName());
            if (isVirtual && !mm.arguments().isEmpty()) {
                MethodHierarchy.MemberKey root = hierarchy.findRoot(new MethodHierarchy.MemberKey(
                        mm.originalOwner(), mm.originalName(), mm.originalDescriptor()));
                virtualParamNames.computeIfAbsent(root, ignored -> new HashMap<>())
                        .putAll(mm.arguments());
            }
            if (isVirtual && mm.hasParameterOrder()) {
                MethodHierarchy.MemberKey root = hierarchy.findRoot(new MethodHierarchy.MemberKey(
                        mm.originalOwner(), mm.originalName(), mm.originalDescriptor()));
                virtualParamOrders.put(root, mm.parameterOrder());
            }

            String remappedName = mm.mappedName();
            if (mm.isRelocated()) {
                String sourceMappedOwner = classMap.getOrDefault(mm.originalOwner(),
                        mm.originalOwner());
                if (!sourceMappedOwner.equals(mm.targetOwner())) {
                    ClassNode sourceNode = library.require(mm.originalOwner()).classNode();
                    boolean collidesOnSource = hasOtherMethodNamed(sourceNode, mm.originalName(),
                            mm.originalDescriptor(), mm.mappedName());
                    if (collidesOnSource) {
                        remappedName = "__open592_reloc_m_" + relocTempIdx++;
                    }
                    String mappedDesc = MappingValidator.remapDescriptor(mm.originalDescriptor(),
                            classMap);
                    methodRelocations
                            .add(new StaticMemberRelocator.MethodRelocation(sourceMappedOwner,
                                    remappedName, mappedDesc, mm.targetOwner(), mm.mappedName()));
                }
            }
            if (mm.hasParameterOrder() && !isVirtual) {
                String finalOwner = mm.effectiveMappedOwner(mappings);
                String mappedDesc = MappingValidator.remapDescriptor(mm.originalDescriptor(),
                        classMap);
                List<Integer> perm = mm.parameterOrder();
                String reorderedDesc = ParameterRewriter.buildNewDescriptor(mappedDesc, perm);
                if (!isIdentityOrder(perm)) {
                    pendingReorders.add(new ParameterRewriter.RewritePlan(finalOwner,
                            mm.mappedName(), mappedDesc, reorderedDesc, perm, false));
                }
            }
            if (mm.originalName().equals(remappedName)) {
                continue;
            }
            if (isVirtual) {
                MethodHierarchy.MemberKey root = hierarchy.findRoot(new MethodHierarchy.MemberKey(
                        mm.originalOwner(), mm.originalName(), mm.originalDescriptor()));
                virtualMethodRenames.put(root, remappedName);
            } else {
                directMethodRenames.put(mm.key(), remappedName);
            }
        }

        for (Map.Entry<MethodHierarchy.MemberKey, List<Integer>> orderEntry : virtualParamOrders
                .entrySet()) {
            List<Integer> perm = orderEntry.getValue();
            if (isIdentityOrder(perm)) {
                continue;
            }
            MethodHierarchy.MemberKey root = orderEntry.getKey();
            String mappedName = virtualMethodRenames.getOrDefault(root, root.name());
            String mappedDesc = MappingValidator.remapDescriptor(root.descriptor(), classMap);
            String reorderedDesc = ParameterRewriter.buildNewDescriptor(mappedDesc, perm);
            for (MethodHierarchy.MemberKey member : hierarchy.partitionOf(root)) {
                if (!library.contains(member.owner())) {
                    continue;
                }
                String mappedOwner = classMap.getOrDefault(member.owner(), member.owner());
                pendingReorders.add(new ParameterRewriter.RewritePlan(mappedOwner, mappedName,
                        mappedDesc, reorderedDesc, perm, true));
            }
        }

        Set<String> classForNameHelpers = findClassForNameHelpers(library);
        widenVerifiedCrossPackageAccess(library, classMap);
        int paramNamedHits = applyParameterNames(library, mappings, hierarchy, virtualParamNames,
                modifiedClasses);

        boolean hasRemaps = !classMap.isEmpty() || !fieldMap.isEmpty()
                || !virtualMethodRenames.isEmpty() || !directMethodRenames.isEmpty();
        if (!hasRemaps && fieldRelocations.isEmpty() && methodRelocations.isEmpty()
                && pendingReorders.isEmpty()) {
            return paramNamedHits;
        }

        int totalSites = paramNamedHits;
        if (hasRemaps) {
            List<ClassEntry> originalEntries = new ArrayList<>(library.entries());
            Map<String, ClassEntry> remappedEntries = new HashMap<>();

            for (ClassEntry entry : originalEntries) {
                AtomicInteger hits = new AtomicInteger();
                Remapper remapper = new HierarchyRemapper(library, hierarchy, classMap, fieldMap,
                        virtualMethodRenames, directMethodRenames, hits);

                ClassNode remappedNode = new ClassNode(Opcodes.ASM9);
                entry.classNode().accept(new ClassRemapper(remappedNode, remapper));
                int stringHits = remapReflectiveClassLiterals(remappedNode, classMap,
                        classForNameHelpers);
                int totalClassHits = hits.get() + stringHits;
                String newInternalName = remappedNode.name;

                if (totalClassHits > 0 || !entry.internalName().equals(newInternalName)) {
                    entry.replaceNode(remappedNode);
                    totalSites += Math.max(1, totalClassHits);
                    String qualified = library.name() + "!" + newInternalName;
                    if (!modifiedClasses.contains(qualified)) {
                        modifiedClasses.add(qualified);
                    }
                }
                remappedEntries.put(newInternalName, entry);
            }

            for (ClassEntry entry : originalEntries) {
                library.remove(entry.internalName());
            }
            for (String existingName : new ArrayList<>(library.classNames())) {
                library.remove(existingName);
            }
            for (ClassEntry remapped : remappedEntries.values()) {
                library.put(remapped);
            }
        }

        totalSites += StaticMemberRelocator.relocate(library, fieldRelocations, methodRelocations,
                abiGuard, modifiedClasses);
        totalSites += ParameterRewriter.apply(library, pendingReorders, modifiedClasses);

        return totalSites;
    }

    private static boolean hasOtherFieldNamed(ClassNode node, String originalName,
            String originalDesc, String candidateName) {
        for (FieldNode field : node.fields) {
            if (originalName.equals(field.name) && originalDesc.equals(field.desc)) {
                continue;
            }
            if (candidateName.equals(field.name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasOtherMethodNamed(ClassNode node, String originalName,
            String originalDesc, String candidateName) {
        for (MethodNode method : node.methods) {
            if (originalName.equals(method.name) && originalDesc.equals(method.desc)) {
                continue;
            }
            if (candidateName.equals(method.name) && originalDesc.equals(method.desc)) {
                return true;
            }
        }
        return false;
    }

    private static int applyParameterNames(Library library, MappingSet mappings,
            MethodHierarchy hierarchy,
            Map<MethodHierarchy.MemberKey, Map<Integer, String>> virtualParamNames,
            List<String> modifiedClasses) {
        int namedMethods = 0;
        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            int classHits = 0;
            for (MethodNode method : classNode.methods) {
                Map<Integer, String> effectiveArgs = new HashMap<>();
                boolean isVirtual = (method.access
                        & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                        && !"<init>".equals(method.name) && !"<clinit>".equals(method.name);
                if (isVirtual) {
                    MethodHierarchy.MemberKey root = hierarchy
                            .findRoot(new MethodHierarchy.MemberKey(classNode.name, method.name,
                                    method.desc));
                    Map<Integer, String> inherited = virtualParamNames.get(root);
                    if (inherited != null) {
                        effectiveArgs.putAll(inherited);
                    }
                }
                mappings.findMethod(classNode.name, method.name, method.desc)
                        .ifPresent(mm -> effectiveArgs.putAll(mm.arguments()));
                if (effectiveArgs.isEmpty()) {
                    continue;
                }
                if (attachParameterNames(classNode.name, method, effectiveArgs)) {
                    classHits++;
                }
            }
            if (classHits > 0) {
                namedMethods += classHits;
                if (!modifiedClasses.contains(entry.qualifiedId())) {
                    modifiedClasses.add(entry.qualifiedId());
                }
            }
        }
        return namedMethods;
    }

    private static boolean attachParameterNames(String ownerInternalName, MethodNode method,
            Map<Integer, String> argNames) {
        Type[] argTypes = Type.getArgumentTypes(method.desc);
        if (argTypes.length == 0) {
            return false;
        }
        boolean hasCode = (method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0
                && method.instructions.size() > 0;

        boolean hasValidArg = false;
        for (int idx : argNames.keySet()) {
            if (idx >= 0 && idx < argTypes.length) {
                hasValidArg = true;
                break;
            }
        }
        if (!hasValidArg) {
            return false;
        }

        if (!hasCode) {
            if (method.parameters == null) {
                method.parameters = new ArrayList<>(argTypes.length);
            }
            while (method.parameters.size() < argTypes.length) {
                method.parameters.add(new ParameterNode(null, 0));
            }
            for (Map.Entry<Integer, String> entry : argNames.entrySet()) {
                int idx = entry.getKey();
                if (idx >= 0 && idx < argTypes.length) {
                    method.parameters.set(idx, new ParameterNode(entry.getValue(), 0));
                }
            }
            return true;
        }

        method.parameters = null;

        LabelNode startLabel;
        if (method.instructions.getFirst() instanceof LabelNode firstLabel) {
            startLabel = firstLabel;
        } else {
            startLabel = new LabelNode();
            method.instructions.insert(startLabel);
        }
        LabelNode endLabel;
        if (method.instructions.getLast() instanceof LabelNode lastLabel) {
            endLabel = lastLabel;
        } else {
            endLabel = new LabelNode();
            method.instructions.add(endLabel);
        }

        if (method.localVariables == null) {
            method.localVariables = new ArrayList<>();
        }
        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
        Set<Integer> replacedSlots = new HashSet<>();
        if (!isStatic) {
            replacedSlots.add(0);
        }
        int[] slotByArgIdx = new int[argTypes.length];
        int slot = isStatic ? 0 : 1;
        for (int i = 0; i < argTypes.length; i++) {
            slotByArgIdx[i] = slot;
            if (argNames.containsKey(i)) {
                replacedSlots.add(slot);
            }
            slot += argTypes[i].getSize();
        }
        method.localVariables.removeIf(lv -> replacedSlots.contains(lv.index));

        if (!isStatic) {
            method.localVariables.add(new LocalVariableNode("this", "L" + ownerInternalName + ";",
                    null, startLabel, endLabel, 0));
        }
        for (int i = 0; i < argTypes.length; i++) {
            String mappedArg = argNames.get(i);
            if (mappedArg != null) {
                method.localVariables.add(new LocalVariableNode(mappedArg,
                        argTypes[i].getDescriptor(), null, startLabel, endLabel, slotByArgIdx[i]));
            }
        }
        return true;
    }

    private static boolean isIdentityOrder(List<Integer> perm) {
        for (int i = 0; i < perm.size(); i++) {
            if (perm.get(i) != i) {
                return false;
            }
        }
        return true;
    }

    private static void widenVerifiedCrossPackageAccess(Library library,
            Map<String, String> classMap) {
        if (classMap.isEmpty()) {
            return;
        }
        Set<String> classesToWiden = new HashSet<>();
        Set<String> fieldsToWiden = new HashSet<>();
        Set<String> methodsToWiden = new HashSet<>();

        for (ClassEntry entry : library.entries()) {
            String callerMapped = classMap.getOrDefault(entry.internalName(), entry.internalName());
            String callerPkg = MappingValidator.packageOf(callerMapped);
            ClassNode node = entry.classNode();

            for (String ref : MappingValidator.collectReferencedInternalTypes(node)) {
                if (!library.contains(ref)) {
                    continue;
                }
                String refPkg = MappingValidator.packageOf(classMap.getOrDefault(ref, ref));
                if (!callerPkg.equals(refPkg)) {
                    classesToWiden.add(ref);
                }
            }
            for (MethodNode method : node.methods) {
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof FieldInsnNode fieldInsn
                            && library.contains(fieldInsn.owner)) {
                        String targetPkg = MappingValidator
                                .packageOf(classMap.getOrDefault(fieldInsn.owner, fieldInsn.owner));
                        if (!callerPkg.equals(targetPkg)) {
                            fieldsToWiden.add(MappingSet.fieldKey(fieldInsn.owner, fieldInsn.name,
                                    fieldInsn.desc));
                        }
                    } else if (insn instanceof MethodInsnNode methodInsn
                            && library.contains(methodInsn.owner)) {
                        String targetPkg = MappingValidator.packageOf(
                                classMap.getOrDefault(methodInsn.owner, methodInsn.owner));
                        if (!callerPkg.equals(targetPkg)) {
                            methodsToWiden.add(MappingSet.methodKey(methodInsn.owner,
                                    methodInsn.name, methodInsn.desc));
                        }
                    }
                }
            }
        }

        for (String cls : classesToWiden) {
            ClassNode target = library.require(cls).classNode();
            if ((target.access & Opcodes.ACC_PUBLIC) == 0) {
                target.access = (target.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED))
                        | Opcodes.ACC_PUBLIC;
            }
        }
        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            for (FieldNode field : node.fields) {
                if (MappingValidator.isPackagePrivate(field.access) && fieldsToWiden
                        .contains(MappingSet.fieldKey(node.name, field.name, field.desc))) {
                    field.access |= Opcodes.ACC_PUBLIC;
                }
            }
            for (MethodNode method : node.methods) {
                if (MappingValidator.isPackagePrivate(method.access) && methodsToWiden
                        .contains(MappingSet.methodKey(node.name, method.name, method.desc))) {
                    method.access |= Opcodes.ACC_PUBLIC;
                }
            }
        }
    }

    private static Set<String> findClassForNameHelpers(Library library) {
        Set<String> helpers = new HashSet<>();
        for (ClassEntry entry : library.entries()) {
            for (MethodNode method : entry.classNode().methods) {
                if ((method.access & Opcodes.ACC_STATIC) == 0
                        || !"(Ljava/lang/String;)Ljava/lang/Class;".equals(method.desc)) {
                    continue;
                }
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode call
                            && call.getOpcode() == Opcodes.INVOKESTATIC
                            && "java/lang/Class".equals(call.owner) && "forName".equals(call.name)
                            && "(Ljava/lang/String;)Ljava/lang/Class;".equals(call.desc)) {
                        helpers.add(entry.internalName() + "." + method.name);
                        break;
                    }
                }
            }
        }
        return helpers;
    }

    private static int remapReflectiveClassLiterals(ClassNode classNode,
            Map<String, String> classMap, Set<String> classForNameHelpers) {
        if (classMap.isEmpty()) {
            return 0;
        }
        Map<String, String> reverseClassMap = new HashMap<>();
        for (Map.Entry<String, String> entry : classMap.entrySet()) {
            reverseClassMap.put(entry.getValue(), entry.getKey());
        }

        int hits = 0;
        for (MethodNode method : classNode.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (!(insn instanceof LdcInsnNode ldc) || !(ldc.cst instanceof String literal)) {
                    continue;
                }
                AbstractInsnNode next = nextReal(ldc);
                if (!(next instanceof MethodInsnNode call)
                        || call.getOpcode() != Opcodes.INVOKESTATIC
                        || !"(Ljava/lang/String;)Ljava/lang/Class;".equals(call.desc)) {
                    continue;
                }
                String origCallOwner = reverseClassMap.getOrDefault(call.owner, call.owner);
                boolean isClassForName = ("java/lang/Class".equals(call.owner)
                        && "forName".equals(call.name))
                        || classForNameHelpers.contains(origCallOwner + "." + call.name);
                if (!isClassForName) {
                    continue;
                }

                String remapped = remapBinaryClassName(literal, classMap);
                if (!literal.equals(remapped)) {
                    ldc.cst = remapped;
                    hits++;
                }
            }
        }
        return hits;
    }

    private static String remapBinaryClassName(String binaryName, Map<String, String> classMap) {
        if (binaryName.startsWith("[")) {
            int dims = 0;
            while (dims < binaryName.length() && binaryName.charAt(dims) == '[') {
                dims++;
            }
            if (dims < binaryName.length() && binaryName.charAt(dims) == 'L'
                    && binaryName.endsWith(";")) {
                String innerBinary = binaryName.substring(dims + 1, binaryName.length() - 1);
                String innerInternal = innerBinary.replace('.', '/');
                String mapped = classMap.get(innerInternal);
                if (mapped != null) {
                    return binaryName.substring(0, dims) + "L" + mapped.replace('/', '.') + ";";
                }
            }
            return binaryName;
        }
        String internal = binaryName.replace('.', '/');
        String mapped = classMap.get(internal);
        return mapped != null ? mapped.replace('/', '.') : binaryName;
    }

    private static AbstractInsnNode nextReal(AbstractInsnNode insn) {
        AbstractInsnNode cursor = insn.getNext();
        while (cursor != null && (cursor.getType() == AbstractInsnNode.LABEL
                || cursor.getType() == AbstractInsnNode.LINE
                || cursor.getType() == AbstractInsnNode.FRAME)) {
            cursor = cursor.getNext();
        }
        return cursor;
    }

    private static final class HierarchyRemapper extends Remapper {

        private final Library library;
        private final MethodHierarchy hierarchy;
        private final Map<String, String> classMap;
        private final Map<String, String> fieldMap;
        private final Map<MethodHierarchy.MemberKey, String> virtualMethodRenames;
        private final Map<String, String> directMethodRenames;
        private final AtomicInteger hits;

        private HierarchyRemapper(Library library, MethodHierarchy hierarchy,
                Map<String, String> classMap, Map<String, String> fieldMap,
                Map<MethodHierarchy.MemberKey, String> virtualMethodRenames,
                Map<String, String> directMethodRenames, AtomicInteger hits) {
            super(Opcodes.ASM9);
            this.library = library;
            this.hierarchy = hierarchy;
            this.classMap = classMap;
            this.fieldMap = fieldMap;
            this.virtualMethodRenames = virtualMethodRenames;
            this.directMethodRenames = directMethodRenames;
            this.hits = hits;
        }

        @Override
        public String map(String internalName) {
            String mapped = this.classMap.get(internalName);
            if (mapped != null) {
                this.hits.incrementAndGet();
                return mapped;
            }
            return internalName;
        }

        @Override
        public String mapFieldName(String owner, String name, String descriptor) {
            String direct = this.fieldMap.get(MappingSet.fieldKey(owner, name, descriptor));
            if (direct != null) {
                this.hits.incrementAndGet();
                return direct;
            }
            String cursor = owner;
            Set<String> visited = new HashSet<>();
            while (cursor != null && visited.add(cursor) && this.library.contains(cursor)) {
                ClassNode node = this.library.require(cursor).classNode();
                if (MappingValidator.findField(node, name, descriptor) != null) {
                    String inherited = this.fieldMap
                            .get(MappingSet.fieldKey(cursor, name, descriptor));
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
            String direct = this.directMethodRenames
                    .get(MappingSet.methodKey(owner, name, descriptor));
            if (direct != null) {
                this.hits.incrementAndGet();
                return direct;
            }
            MethodHierarchy.MemberKey root = this.hierarchy.resolveInHierarchy(owner, name,
                    descriptor);
            if (root != null) {
                String virtualMapped = this.virtualMethodRenames.get(root);
                if (virtualMapped != null) {
                    this.hits.incrementAndGet();
                    return virtualMapped;
                }
            }
            return name;
        }
    }
}
