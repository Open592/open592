package org.open592.pipeline.mapping;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.lang.model.SourceVersion;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;

/**
 * Validates {@link MappingRepository} and {@link MappingSet} definitions against a
 * {@link BytecodeModel} and {@link NativeAbiGuard} before bytecode remapping, rejecting any rename
 * touching protected JNI symbols, native descriptor types, pinned entry points, invalid Java
 * identifiers, conflicting method override hierarchies, SignLink ABI desynchronizations, or illegal
 * named-to-unnamed package references.
 */
public final class MappingValidator {

    /** Top-level entry-point classes whose binary names must remain pinned. */
    public static final Set<String> PINNED_ENTRY_CLASSES = Set.of("client", "loader", "unpack",
            "unpackclass", "jagexappletviewer");

    /** Entry-point and JVM lifecycle method names whose names must never be renamed. */
    public static final Set<String> PINNED_ENTRY_METHODS = Set.of("<init>", "<clinit>",
            "providesignlink", "init", "start", "stop", "destroy", "main", "run", "paint", "update",
            "finalize", "toString", "equals", "hashCode", "clone", "compareTo");

    /**
     * Structured validation report produced by {@link #validate(BytecodeModel, MappingRepository)}.
     *
     * @param violations blocking mapping errors (empty when valid)
     * @param crossPackageWideningTargets targeted classes and members requiring visibility widening
     *            when moved across named packages
     */
    public record Report(List<String> violations, List<String> crossPackageWideningTargets) {

        /**
         * Defensively copies report lists.
         *
         * @param violations blocking violations
         * @param crossPackageWideningTargets targeted cross-package widening notes
         */
        public Report {
            violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
            crossPackageWideningTargets = List.copyOf(Objects
                    .requireNonNull(crossPackageWideningTargets, "crossPackageWideningTargets"));
        }

        /**
         * Reports whether validation succeeded with zero blocking violations.
         *
         * @return {@code true} when {@link #violations()} is empty
         */
        public boolean isValid() {
            return this.violations.isEmpty();
        }
    }

    private final NativeAbiGuard abiGuard;

    /** Creates a mapping validator backed by a default {@link NativeAbiGuard}. */
    public MappingValidator() {
        this(new NativeAbiGuard());
    }

    /**
     * Creates a mapping validator using an explicit {@link NativeAbiGuard}.
     *
     * @param abiGuard JNI ABI protection guard
     */
    public MappingValidator(NativeAbiGuard abiGuard) {
        this.abiGuard = Objects.requireNonNull(abiGuard, "abiGuard");
    }

    /**
     * Validates all library mapping sets in {@code repository} against {@code model}.
     *
     * @param model target multi-component bytecode model
     * @param repository mapping repository to validate
     * @return structured validation report
     */
    public Report validate(BytecodeModel model, MappingRepository repository) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(repository, "repository");

        List<String> violations = new ArrayList<>();
        List<String> wideningTargets = new ArrayList<>();

        validateSignLinkSynchronization(repository, violations);

        for (Library library : model.libraries()) {
            MappingSet mappings = repository.effectiveForLibrary(library.name());
            if (mappings.isEmpty()) {
                continue;
            }
            validateLibrary(model, library, mappings, violations, wideningTargets);
        }

        return new Report(violations, wideningTargets);
    }

    /**
     * Validates {@code repository} against {@code model} and throws
     * {@link MappingValidationException} if any blocking violation is found.
     *
     * @param model target bytecode model
     * @param repository mapping repository to validate
     * @return passing validation report
     * @throws MappingValidationException when one or more violations exist
     */
    public Report validateOrThrow(BytecodeModel model, MappingRepository repository) {
        Report report = validate(model, repository);
        if (!report.isValid()) {
            throw new MappingValidationException(report.violations());
        }
        return report;
    }

    private void validateSignLinkSynchronization(MappingRepository repository,
            List<String> violations) {
        Optional<MappingSet> clientOpt = repository.find(BytecodeModel.LIB_CLIENT);
        Optional<MappingSet> signlinkOpt = repository.find(BytecodeModel.LIB_SIGNLINK);
        if (clientOpt.isEmpty() || signlinkOpt.isEmpty()) {
            return;
        }
        MappingSet clientSet = clientOpt.get();
        MappingSet signlinkSet = signlinkOpt.get();
        for (String sharedClass : MappingRepository.SHARED_SIGNLINK_CLASSES) {
            Optional<MappingSet.ClassMapping> cMap = clientSet.findClass(sharedClass);
            Optional<MappingSet.ClassMapping> sMap = signlinkSet.findClass(sharedClass);
            if (cMap.isPresent() && sMap.isPresent()
                    && !cMap.get().mappedName().equals(sMap.get().mappedName())) {
                violations.add("SignLink ABI class '" + sharedClass + "' maps to '"
                        + cMap.get().mappedName() + "' in client.yaml but '"
                        + sMap.get().mappedName() + "' in signlink.yaml.");
            }
        }
    }

    private void validateLibrary(BytecodeModel model, Library library, MappingSet mappings,
            List<String> violations, List<String> wideningTargets) {
        String libName = library.name();
        Set<String> nativeDescriptorTypes = this.abiGuard.collectNativeDescriptorTypes(model,
                libName);

        Map<String, String> targetToOriginalClass = new TreeMap<>();
        Map<String, String> effectiveClassNames = new HashMap<>();
        for (ClassEntry entry : library.entries()) {
            effectiveClassNames.put(entry.internalName(), entry.internalName());
        }

        for (MappingSet.ClassMapping mapping : mappings.classes().values()) {
            String original = mapping.originalName();
            String mapped = mapping.mappedName();

            if (!library.contains(original)) {
                if (BytecodeModel.LIB_LOADER.equals(libName)
                        || BytecodeModel.LIB_SIGNLINK.equals(libName)) {
                    continue;
                }
                violations.add(libName + "!" + original + ": mapped class does not exist.");
                continue;
            }

            if (!isValidInternalClassName(mapped)) {
                violations.add(libName + "!" + original + ": invalid Java internal class name '"
                        + mapped + "'.");
                continue;
            }

            boolean isRename = !original.equals(mapped);
            if (isRename) {
                if (this.abiGuard.isProtectedClass(libName, original)) {
                    violations.add(libName + "!" + original
                            + ": protected JNI class cannot be renamed to '" + mapped + "'.");
                }
                if (nativeDescriptorTypes.contains(original)) {
                    violations.add(libName + "!" + original
                            + ": class referenced in native method descriptor cannot be renamed to '"
                            + mapped + "'.");
                }
                if (PINNED_ENTRY_CLASSES.contains(original)) {
                    violations.add(libName + "!" + original
                            + ": pinned entry-point class cannot be renamed to '" + mapped + "'.");
                }
            }

            String existingOwner = targetToOriginalClass.putIfAbsent(mapped, original);
            if (existingOwner != null && !existingOwner.equals(original)) {
                violations.add(libName + ": duplicate class target '" + mapped + "' for '"
                        + existingOwner + "' and '" + original + "'.");
            }
            effectiveClassNames.put(original, mapped);
        }

        for (ClassEntry entry : library.entries()) {
            String orig = entry.internalName();
            if (!mappings.classes().containsKey(orig)) {
                String collided = targetToOriginalClass.get(orig);
                if (collided != null && !collided.equals(orig)) {
                    violations.add(libName + ": renamed class '" + collided + "' collides with"
                            + " existing unmapped class '" + orig + "'.");
                }
            }
        }

        validateFields(library, mappings, effectiveClassNames, violations);
        validateMethods(library, mappings, effectiveClassNames, violations);
        validatePackageMoves(library, effectiveClassNames, violations, wideningTargets);
    }

    private void validateFields(Library library, MappingSet mappings,
            Map<String, String> effectiveClassNames, List<String> violations) {
        String libName = library.name();
        Map<String, String> mappedToOriginalClass = invertClassMap(effectiveClassNames);
        Map<String, Set<String>> targetFieldsByOwner = new HashMap<>();

        for (MappingSet.FieldMapping mapping : mappings.fields().values()) {
            Optional<ClassEntry> ownerOpt = library.find(mapping.originalOwner());
            if (ownerOpt.isEmpty()) {
                if (BytecodeModel.LIB_LOADER.equals(libName)
                        || BytecodeModel.LIB_SIGNLINK.equals(libName)) {
                    continue;
                }
                violations.add(libName + "!" + mapping.key() + ": field owner does not exist.");
                continue;
            }
            FieldNode field = findField(ownerOpt.get().classNode(), mapping.originalName(),
                    mapping.originalDescriptor());
            if (field == null) {
                if (BytecodeModel.LIB_LOADER.equals(libName)
                        || BytecodeModel.LIB_SIGNLINK.equals(libName)) {
                    continue;
                }
                violations.add(libName + "!" + mapping.key() + ": field does not exist.");
                continue;
            }
            if (!isValidJavaIdentifier(mapping.mappedName())) {
                violations.add(libName + "!" + mapping.key() + ": invalid Java field identifier '"
                        + mapping.mappedName() + "'.");
                continue;
            }
            boolean isRename = !mapping.originalName().equals(mapping.mappedName());
            if ((isRename || mapping.isRelocated())
                    && this.abiGuard.isProtectedField(libName, mapping.originalOwner(),
                            mapping.originalName(), mapping.originalDescriptor())) {
                violations.add(libName + "!" + mapping.key()
                        + ": protected JNI handle field cannot be renamed or relocated.");
            }

            String effectiveOwner = mapping.effectiveMappedOwner(mappings);
            if (mapping.isRelocated()) {
                if ((field.access & Opcodes.ACC_STATIC) == 0) {
                    violations.add(libName + "!" + mapping.key()
                            + ": only static fields may specify move_to.");
                    continue;
                }
                if (MappingRepository.SHARED_SIGNLINK_CLASSES.contains(mapping.originalOwner())) {
                    violations.add(libName + "!" + mapping.key()
                            + ": shared SignLink ABI field cannot be relocated.");
                    continue;
                }
                if (!validateRelocationTarget(libName, mapping.key(), mapping.targetOwner(),
                        effectiveClassNames, mappedToOriginalClass, violations)) {
                    continue;
                }
                if (!StaticMemberRelocator.canExtractClinitInitializer(ownerOpt.get().classNode(),
                        field)) {
                    violations.add(libName + "!" + mapping.key()
                            + ": field <clinit> initializer is not a supported self-contained"
                            + " static initializer for move_to.");
                    continue;
                }
            }

            Set<String> seenNames = targetFieldsByOwner.computeIfAbsent(effectiveOwner,
                    ignored -> new HashSet<>());
            if (!seenNames.add(mapping.mappedName())) {
                violations.add(libName + "!" + effectiveOwner + ": duplicate target field name '"
                        + mapping.mappedName() + "'.");
            }
        }

        for (MappingSet.FieldMapping mapping : mappings.fields().values()) {
            if (!mapping.isRelocated()) {
                continue;
            }
            String origTarget = mappedToOriginalClass.get(mapping.targetOwner());
            if (origTarget == null || !library.contains(origTarget)) {
                continue;
            }
            ClassNode targetClass = library.require(origTarget).classNode();
            for (FieldNode existing : targetClass.fields) {
                Optional<MappingSet.FieldMapping> existingMap = mappings.findField(origTarget,
                        existing.name, existing.desc);
                if (existingMap.isPresent()) {
                    continue;
                }
                if (mapping.mappedName().equals(existing.name)) {
                    violations.add(libName + "!" + mapping.key() + ": relocated field name '"
                            + mapping.mappedName() + "' collides with existing unmapped field on '"
                            + mapping.targetOwner() + "'.");
                }
            }
        }
    }

    private void validateMethods(Library library, MappingSet mappings,
            Map<String, String> effectiveClassNames, List<String> violations) {
        String libName = library.name();
        Map<String, String> mappedToOriginalClass = invertClassMap(effectiveClassNames);
        Set<String> reflectedClasses = collectReflectiveClassLiterals(library);
        MethodHierarchy hierarchy = MethodHierarchy.build(library);
        Map<MethodHierarchy.MemberKey, String> partitionTargetName = new HashMap<>();
        Map<MethodHierarchy.MemberKey, Map<Integer, String>> partitionParamNames = new HashMap<>();
        Map<MethodHierarchy.MemberKey, List<Integer>> partitionParamOrders = new HashMap<>();
        Map<String, Set<String>> targetMethodsByOwner = new HashMap<>();

        for (MappingSet.MethodMapping mapping : mappings.methods().values()) {
            Optional<ClassEntry> ownerOpt = library.find(mapping.originalOwner());
            if (ownerOpt.isEmpty()) {
                if (BytecodeModel.LIB_LOADER.equals(libName)
                        || BytecodeModel.LIB_SIGNLINK.equals(libName)) {
                    continue;
                }
                violations.add(libName + "!" + mapping.key() + ": method owner does not exist.");
                continue;
            }
            MethodNode method = findMethod(ownerOpt.get().classNode(), mapping.originalName(),
                    mapping.originalDescriptor());
            if (method == null) {
                if (BytecodeModel.LIB_LOADER.equals(libName)
                        || BytecodeModel.LIB_SIGNLINK.equals(libName)) {
                    continue;
                }
                violations.add(libName + "!" + mapping.key() + ": method does not exist.");
                continue;
            }

            if (!isValidJavaIdentifier(mapping.mappedName())
                    && !"<init>".equals(mapping.originalName())
                    && !"<clinit>".equals(mapping.originalName())) {
                violations.add(libName + "!" + mapping.key() + ": invalid Java method identifier '"
                        + mapping.mappedName() + "'.");
                continue;
            }

            int argCount = Type.getArgumentTypes(mapping.originalDescriptor()).length;
            Set<String> seenArgNames = new HashSet<>();
            for (Map.Entry<Integer, String> arg : mapping.arguments().entrySet()) {
                if (arg.getKey() < 0 || arg.getKey() >= argCount) {
                    violations.add(libName + "!" + mapping.key() + ": argument index "
                            + arg.getKey() + " out of bounds for " + argCount + " argument(s).");
                } else if (!isValidJavaIdentifier(arg.getValue())) {
                    violations.add(libName + "!" + mapping.key() + ": invalid Java parameter name '"
                            + arg.getValue() + "'.");
                } else if (!seenArgNames.add(arg.getValue())) {
                    violations.add(libName + "!" + mapping.key() + ": duplicate parameter name '"
                            + arg.getValue() + "'.");
                }
            }

            boolean isVirtual = (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                    && !"<init>".equals(mapping.originalName())
                    && !"<clinit>".equals(mapping.originalName());

            if (isVirtual && !mapping.arguments().isEmpty()) {
                MethodHierarchy.MemberKey key = new MethodHierarchy.MemberKey(
                        mapping.originalOwner(), mapping.originalName(),
                        mapping.originalDescriptor());
                MethodHierarchy.MemberKey root = hierarchy.findRoot(key);
                Map<Integer, String> priorArgs = partitionParamNames.computeIfAbsent(root,
                        ignored -> new HashMap<>());
                for (Map.Entry<Integer, String> arg : mapping.arguments().entrySet()) {
                    String existing = priorArgs.putIfAbsent(arg.getKey(), arg.getValue());
                    if (existing != null && !existing.equals(arg.getValue())) {
                        violations.add(libName + "!" + mapping.key()
                                + ": conflicting override parameter name at index " + arg.getKey()
                                + " ('" + existing + "' vs '" + arg.getValue() + "').");
                    }
                }
            }

            if (mapping.hasParameterOrder()) {
                validateParameterOrder(libName, library, hierarchy, reflectedClasses, mapping,
                        method, argCount, isVirtual, partitionParamOrders, violations);
            }

            if (mapping.isRelocated()) {
                if ((method.access & Opcodes.ACC_STATIC) == 0) {
                    violations.add(libName + "!" + mapping.key()
                            + ": only static methods may specify move_to.");
                    continue;
                }
                if ((method.access & (Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) != 0) {
                    violations.add(libName + "!" + mapping.key()
                            + ": native or abstract methods cannot be relocated.");
                    continue;
                }
                if (PINNED_ENTRY_METHODS.contains(mapping.originalName())) {
                    violations.add(libName + "!" + mapping.key()
                            + ": pinned entry/lifecycle method cannot be relocated.");
                    continue;
                }
                if (this.abiGuard.isProtectedMethod(libName, mapping.originalOwner(),
                        mapping.originalName(), mapping.originalDescriptor(), method.access)) {
                    violations.add(libName + "!" + mapping.key()
                            + ": protected JNI/callback method cannot be relocated.");
                    continue;
                }
                if (MappingRepository.SHARED_SIGNLINK_CLASSES.contains(mapping.originalOwner())) {
                    violations.add(libName + "!" + mapping.key()
                            + ": shared SignLink ABI method cannot be relocated.");
                    continue;
                }
                if (!validateRelocationTarget(libName, mapping.key(), mapping.targetOwner(),
                        effectiveClassNames, mappedToOriginalClass, violations)) {
                    continue;
                }
                String reorderedOrigDesc = mapping.hasParameterOrder()
                        && isValidPermutation(mapping.parameterOrder(), argCount)
                                ? permuteDescriptor(mapping.originalDescriptor(),
                                        mapping.parameterOrder())
                                : mapping.originalDescriptor();
                String targetSig = mapping.mappedName()
                        + remapDescriptor(reorderedOrigDesc, effectiveClassNames);
                Set<String> seen = targetMethodsByOwner.computeIfAbsent(mapping.targetOwner(),
                        ignored -> new HashSet<>());
                if (!seen.add(targetSig)) {
                    violations.add(libName + "!" + mapping.targetOwner()
                            + ": duplicate relocated method signature '" + targetSig + "'.");
                    continue;
                }
            }

            boolean isRename = !mapping.originalName().equals(mapping.mappedName());
            if (!isRename) {
                continue;
            }

            if (PINNED_ENTRY_METHODS.contains(mapping.originalName())) {
                violations.add(libName + "!" + mapping.key()
                        + ": pinned entry/lifecycle method cannot be renamed.");
                continue;
            }
            if (this.abiGuard.isProtectedMethod(libName, mapping.originalOwner(),
                    mapping.originalName(), mapping.originalDescriptor(), method.access)) {
                violations.add(libName + "!" + mapping.key()
                        + ": protected JNI/callback method cannot be renamed.");
                continue;
            }

            if (isVirtual) {
                MethodHierarchy.MemberKey key = new MethodHierarchy.MemberKey(
                        mapping.originalOwner(), mapping.originalName(),
                        mapping.originalDescriptor());
                MethodHierarchy.MemberKey root = hierarchy.findRoot(key);
                Set<MethodHierarchy.MemberKey> members = hierarchy.partitionOf(key);
                for (MethodHierarchy.MemberKey member : members) {
                    if (!library.contains(member.owner())) {
                        violations.add(libName + "!" + mapping.key()
                                + ": cannot rename method overriding external/JDK method "
                                + member.owner() + "." + member.name() + member.descriptor() + ".");
                        break;
                    }
                    ClassNode memberClass = library.require(member.owner()).classNode();
                    MethodNode memberMethod = findMethod(memberClass, member.name(),
                            member.descriptor());
                    if (memberMethod != null
                            && this.abiGuard.isProtectedMethod(libName, member.owner(),
                                    member.name(), member.descriptor(), memberMethod.access)) {
                        violations.add(libName + "!" + mapping.key()
                                + ": cannot rename method in hierarchy containing protected method "
                                + member.owner() + "." + member.name() + member.descriptor() + ".");
                        break;
                    }
                }
                String priorTarget = partitionTargetName.putIfAbsent(root, mapping.mappedName());
                if (priorTarget != null && !priorTarget.equals(mapping.mappedName())) {
                    violations.add(libName + "!" + mapping.key()
                            + ": conflicting override rename targets '" + priorTarget + "' and '"
                            + mapping.mappedName() + "'.");
                }
            }
        }

        validateReorderedMethodCollisions(libName, library, mappings, effectiveClassNames,
                hierarchy, partitionTargetName, partitionParamOrders, violations);
    }

    private void validateParameterOrder(String libName, Library library, MethodHierarchy hierarchy,
            Set<String> reflectedClasses, MappingSet.MethodMapping mapping, MethodNode method,
            int argCount, boolean isVirtual,
            Map<MethodHierarchy.MemberKey, List<Integer>> partitionParamOrders,
            List<String> violations) {
        if (!isValidPermutation(mapping.parameterOrder(), argCount)) {
            violations
                    .add(libName + "!" + mapping.key() + ": param_order " + mapping.parameterOrder()
                            + " must be a permutation of 0.." + (argCount - 1) + ".");
            return;
        }
        if ((method.access & Opcodes.ACC_NATIVE) != 0) {
            violations.add(
                    libName + "!" + mapping.key() + ": native methods cannot specify param_order.");
            return;
        }
        if ("<clinit>".equals(mapping.originalName())) {
            violations
                    .add(libName + "!" + mapping.key() + ": <clinit> cannot specify param_order.");
            return;
        }
        if ("<init>".equals(mapping.originalName())) {
            if (PINNED_ENTRY_CLASSES.contains(mapping.originalOwner())
                    || MappingRepository.SHARED_SIGNLINK_CLASSES.contains(mapping.originalOwner())
                    || this.abiGuard.isProtectedClass(libName, mapping.originalOwner())
                    || reflectedClasses.contains(mapping.originalOwner())) {
                violations.add(libName + "!" + mapping.key()
                        + ": constructor on pinned, JNI, SignLink ABI, or reflectively loaded"
                        + " class cannot specify param_order.");
                return;
            }
        } else if (PINNED_ENTRY_METHODS.contains(mapping.originalName())) {
            violations.add(libName + "!" + mapping.key()
                    + ": pinned entry/lifecycle method cannot specify param_order.");
            return;
        }
        if (this.abiGuard.isProtectedMethod(libName, mapping.originalOwner(),
                mapping.originalName(), mapping.originalDescriptor(), method.access)) {
            violations.add(libName + "!" + mapping.key()
                    + ": protected JNI/callback method cannot specify param_order.");
            return;
        }
        if (MappingRepository.SHARED_SIGNLINK_CLASSES.contains(mapping.originalOwner())) {
            violations.add(libName + "!" + mapping.key()
                    + ": shared SignLink ABI method cannot specify param_order.");
            return;
        }
        if (isVirtual) {
            MethodHierarchy.MemberKey key = new MethodHierarchy.MemberKey(mapping.originalOwner(),
                    mapping.originalName(), mapping.originalDescriptor());
            MethodHierarchy.MemberKey root = hierarchy.findRoot(key);
            for (MethodHierarchy.MemberKey member : hierarchy.partitionOf(key)) {
                if (!library.contains(member.owner())) {
                    violations.add(libName + "!" + mapping.key()
                            + ": cannot reorder parameters on method overriding external/JDK"
                            + " method " + member.owner() + "." + member.name()
                            + member.descriptor() + ".");
                    return;
                }
                if (MappingRepository.SHARED_SIGNLINK_CLASSES.contains(member.owner())) {
                    violations.add(libName + "!" + mapping.key()
                            + ": cannot reorder parameters in hierarchy containing SignLink ABI"
                            + " class '" + member.owner() + "'.");
                    return;
                }
                ClassNode memberClass = library.require(member.owner()).classNode();
                MethodNode memberMethod = findMethod(memberClass, member.name(),
                        member.descriptor());
                if (memberMethod != null && ((memberMethod.access & Opcodes.ACC_NATIVE) != 0
                        || this.abiGuard.isProtectedMethod(libName, member.owner(), member.name(),
                                member.descriptor(), memberMethod.access))) {
                    violations.add(libName + "!" + mapping.key()
                            + ": cannot reorder parameters in hierarchy containing native or"
                            + " protected method " + member.owner() + "." + member.name()
                            + member.descriptor() + ".");
                    return;
                }
            }
            List<Integer> priorOrder = partitionParamOrders.putIfAbsent(root,
                    mapping.parameterOrder());
            if (priorOrder != null && !priorOrder.equals(mapping.parameterOrder())) {
                violations.add(libName + "!" + mapping.key() + ": conflicting override param_order "
                        + priorOrder + " vs " + mapping.parameterOrder() + ".");
            }
        }
    }

    private static void validateReorderedMethodCollisions(String libName, Library library,
            MappingSet mappings, Map<String, String> effectiveClassNames, MethodHierarchy hierarchy,
            Map<MethodHierarchy.MemberKey, String> partitionTargetName,
            Map<MethodHierarchy.MemberKey, List<Integer>> partitionParamOrders,
            List<String> violations) {
        Map<String, Set<String>> signaturesByMappedOwner = new HashMap<>();
        boolean anyReordered = false;
        for (MappingSet.MethodMapping mm : mappings.methods().values()) {
            if (mm.hasParameterOrder()) {
                anyReordered = true;
                break;
            }
        }
        if (!anyReordered) {
            return;
        }
        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            for (MethodNode method : node.methods) {
                Optional<MappingSet.MethodMapping> directOpt = mappings.findMethod(node.name,
                        method.name, method.desc);
                String mappedOwner = directOpt.map(m -> m.effectiveMappedOwner(mappings))
                        .orElseGet(() -> effectiveClassNames.getOrDefault(node.name, node.name));
                boolean isVirtual = (method.access
                        & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                        && !"<init>".equals(method.name) && !"<clinit>".equals(method.name);
                String mappedName = method.name;
                List<Integer> order = List.of();
                if (isVirtual) {
                    MethodHierarchy.MemberKey root = hierarchy.findRoot(
                            new MethodHierarchy.MemberKey(node.name, method.name, method.desc));
                    mappedName = partitionTargetName.getOrDefault(root, method.name);
                    order = partitionParamOrders.getOrDefault(root, List.of());
                } else if (directOpt.isPresent()) {
                    mappedName = directOpt.get().mappedName();
                    order = directOpt.get().parameterOrder();
                }
                int argCount = Type.getArgumentTypes(method.desc).length;
                String reorderedOrigDesc = !order.isEmpty() && isValidPermutation(order, argCount)
                        ? permuteDescriptor(method.desc, order)
                        : method.desc;
                String finalSig = mappedName + parameterDescriptor(
                        remapDescriptor(reorderedOrigDesc, effectiveClassNames));
                Set<String> seen = signaturesByMappedOwner.computeIfAbsent(mappedOwner,
                        ignored -> new HashSet<>());
                if (!seen.add(finalSig)) {
                    violations.add(libName + "!" + mappedOwner
                            + ": parameter reordering causes duplicate method signature '"
                            + finalSig + "'.");
                }
            }
        }
    }

    static boolean isValidPermutation(List<Integer> order, int argCount) {
        if (order.size() != argCount) {
            return false;
        }
        boolean[] seen = new boolean[argCount];
        for (int idx : order) {
            if (idx < 0 || idx >= argCount || seen[idx]) {
                return false;
            }
            seen[idx] = true;
        }
        return true;
    }

    static String permuteDescriptor(String methodDescriptor, List<Integer> order) {
        Type[] args = Type.getArgumentTypes(methodDescriptor);
        Type ret = Type.getReturnType(methodDescriptor);
        Type[] reordered = new Type[order.size()];
        for (int i = 0; i < order.size(); i++) {
            reordered[i] = args[order.get(i)];
        }
        return Type.getMethodDescriptor(ret, reordered);
    }

    private static Set<String> collectReflectiveClassLiterals(Library library) {
        Set<String> reflected = new HashSet<>();
        for (ClassEntry entry : library.entries()) {
            for (MethodNode method : entry.classNode().methods) {
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String literal) {
                        String internal = literal.replace('.', '/');
                        if (library.contains(internal)) {
                            reflected.add(internal);
                        }
                    }
                }
            }
        }
        return reflected;
    }

    private static void validatePackageMoves(Library library,
            Map<String, String> effectiveClassNames, List<String> violations,
            List<String> wideningTargets) {
        for (ClassEntry entry : library.entries()) {
            String ownerOriginal = entry.internalName();
            String ownerMapped = effectiveClassNames.getOrDefault(ownerOriginal, ownerOriginal);
            String ownerPackage = packageOf(ownerMapped);
            ClassNode classNode = entry.classNode();

            Set<String> referencedTypes = collectReferencedInternalTypes(classNode);
            for (String refOriginal : referencedTypes) {
                if (!library.contains(refOriginal)) {
                    continue;
                }
                String refMapped = effectiveClassNames.getOrDefault(refOriginal, refOriginal);
                String refPackage = packageOf(refMapped);
                if (!ownerPackage.isEmpty() && refPackage.isEmpty()) {
                    violations.add(library.name() + "!" + ownerOriginal + " (mapped to '"
                            + ownerMapped + "') references unnamed-package class '" + refOriginal
                            + "' (mapped to '" + refMapped
                            + "'), which cannot be imported from a named package in Java.");
                } else if (!ownerPackage.equals(refPackage)) {
                    ClassNode refNode = library.require(refOriginal).classNode();
                    if ((refNode.access & Opcodes.ACC_PUBLIC) == 0) {
                        wideningTargets.add(library.name() + "!" + refOriginal + " -> public");
                    }
                }
            }

            for (MethodNode method : classNode.methods) {
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof FieldInsnNode fieldInsn
                            && library.contains(fieldInsn.owner)) {
                        String targetPackage = packageOf(
                                effectiveClassNames.getOrDefault(fieldInsn.owner, fieldInsn.owner));
                        if (!ownerPackage.equals(targetPackage)) {
                            FieldNode targetField = findField(
                                    library.require(fieldInsn.owner).classNode(), fieldInsn.name,
                                    fieldInsn.desc);
                            if (targetField != null && isPackagePrivate(targetField.access)) {
                                wideningTargets.add(library.name() + "!" + fieldInsn.owner + "."
                                        + fieldInsn.name + " " + fieldInsn.desc + " -> public");
                            }
                        }
                    } else if (insn instanceof MethodInsnNode methodInsn
                            && library.contains(methodInsn.owner)) {
                        String targetPackage = packageOf(effectiveClassNames
                                .getOrDefault(methodInsn.owner, methodInsn.owner));
                        if (!ownerPackage.equals(targetPackage)) {
                            MethodNode targetMethod = findMethod(
                                    library.require(methodInsn.owner).classNode(), methodInsn.name,
                                    methodInsn.desc);
                            if (targetMethod != null && isPackagePrivate(targetMethod.access)) {
                                wideningTargets.add(library.name() + "!" + methodInsn.owner + "."
                                        + methodInsn.name + " " + methodInsn.desc + " -> public");
                            }
                        }
                    }
                }
            }
        }
    }

    static Set<String> collectReferencedInternalTypes(ClassNode classNode) {
        Set<String> types = new TreeSet<>();
        if (classNode.superName != null) {
            types.add(classNode.superName);
        }
        if (classNode.interfaces != null) {
            types.addAll(classNode.interfaces);
        }
        for (FieldNode field : classNode.fields) {
            addTypeReferences(Type.getType(field.desc), types);
        }
        for (MethodNode method : classNode.methods) {
            addTypeReferences(Type.getReturnType(method.desc), types);
            for (Type arg : Type.getArgumentTypes(method.desc)) {
                addTypeReferences(arg, types);
            }
            for (TryCatchBlockNode tc : method.tryCatchBlocks) {
                if (tc.type != null) {
                    types.add(tc.type);
                }
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof TypeInsnNode typeInsn) {
                    addDescriptorOrInternal(typeInsn.desc, types);
                } else if (insn instanceof FieldInsnNode fieldInsn) {
                    addDescriptorOrInternal(fieldInsn.owner, types);
                    addTypeReferences(Type.getType(fieldInsn.desc), types);
                } else if (insn instanceof MethodInsnNode methodInsn) {
                    addDescriptorOrInternal(methodInsn.owner, types);
                    addTypeReferences(Type.getReturnType(methodInsn.desc), types);
                    for (Type arg : Type.getArgumentTypes(methodInsn.desc)) {
                        addTypeReferences(arg, types);
                    }
                } else if (insn instanceof MultiANewArrayInsnNode multi) {
                    addTypeReferences(Type.getType(multi.desc), types);
                } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Type type) {
                    addTypeReferences(type, types);
                }
            }
        }
        return Collections.unmodifiableSet(types);
    }

    private static void addDescriptorOrInternal(String raw, Set<String> out) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        if (raw.charAt(0) == '[' || raw.charAt(0) == 'L') {
            addTypeReferences(Type.getType(raw), out);
        } else {
            out.add(raw);
        }
    }

    private static void addTypeReferences(Type type, Set<String> out) {
        Type cursor = type;
        while (cursor.getSort() == Type.ARRAY) {
            cursor = cursor.getElementType();
        }
        if (cursor.getSort() == Type.OBJECT) {
            out.add(cursor.getInternalName());
        }
    }

    static String packageOf(String internalName) {
        int slash = internalName.lastIndexOf('/');
        return slash < 0 ? "" : internalName.substring(0, slash);
    }

    static boolean isPackagePrivate(int access) {
        return (access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE)) == 0;
    }

    static boolean isValidInternalClassName(String internalName) {
        if (internalName == null || internalName.isEmpty() || internalName.startsWith("/")
                || internalName.endsWith("/")) {
            return false;
        }
        String[] segments = internalName.split("/", -1);
        for (String segment : segments) {
            if (!isValidJavaIdentifier(segment)) {
                return false;
            }
        }
        return true;
    }

    static boolean isValidJavaIdentifier(String identifier) {
        return identifier != null && SourceVersion.isIdentifier(identifier)
                && !SourceVersion.isKeyword(identifier);
    }

    static FieldNode findField(ClassNode node, String name, String desc) {
        for (FieldNode field : node.fields) {
            if (name.equals(field.name) && desc.equals(field.desc)) {
                return field;
            }
        }
        return null;
    }

    static MethodNode findMethod(ClassNode node, String name, String desc) {
        for (MethodNode method : node.methods) {
            if (name.equals(method.name) && desc.equals(method.desc)) {
                return method;
            }
        }
        return null;
    }

    private boolean validateRelocationTarget(String libName, String memberKey, String targetOwner,
            Map<String, String> effectiveClassNames, Map<String, String> mappedToOriginalClass,
            List<String> violations) {
        if (!isValidInternalClassName(targetOwner)) {
            violations.add(libName + "!" + memberKey + ": invalid move_to class name '"
                    + targetOwner + "'.");
            return false;
        }
        if (!packageOf(targetOwner).isEmpty()) {
            violations.add(libName + "!" + memberKey
                    + ": move_to target class must reside in the unnamed package (found '"
                    + targetOwner + "').");
            return false;
        }
        String renamedFromTarget = effectiveClassNames.get(targetOwner);
        if (renamedFromTarget != null && !renamedFromTarget.equals(targetOwner)) {
            violations.add(libName + "!" + memberKey + ": move_to target '" + targetOwner
                    + "' is an original name mapped to '" + renamedFromTarget
                    + "'; use the mapped target class name instead.");
            return false;
        }
        String origTarget = mappedToOriginalClass.getOrDefault(targetOwner, targetOwner);
        if (this.abiGuard.isProtectedClass(libName, origTarget)) {
            violations.add(libName + "!" + memberKey + ": cannot relocate members into protected"
                    + " JNI class '" + targetOwner + "'.");
            return false;
        }
        if (MappingRepository.SHARED_SIGNLINK_CLASSES.contains(origTarget)) {
            violations.add(libName + "!" + memberKey + ": cannot relocate members into shared"
                    + " SignLink ABI class '" + targetOwner + "'.");
            return false;
        }
        return true;
    }

    private static Map<String, String> invertClassMap(Map<String, String> effectiveClassNames) {
        Map<String, String> inverted = new HashMap<>();
        for (Map.Entry<String, String> entry : effectiveClassNames.entrySet()) {
            inverted.put(entry.getValue(), entry.getKey());
        }
        return inverted;
    }

    static String parameterDescriptor(String methodDescriptor) {
        int closeParen = methodDescriptor.indexOf(')');
        return closeParen >= 0 ? methodDescriptor.substring(0, closeParen + 1) : methodDescriptor;
    }

    static String remapDescriptor(String descriptor, Map<String, String> classMap) {
        Type type = Type.getType(descriptor);
        if (type.getSort() == Type.METHOD) {
            StringBuilder builder = new StringBuilder("(");
            for (Type arg : type.getArgumentTypes()) {
                builder.append(remapTypeDescriptor(arg, classMap));
            }
            builder.append(')').append(remapTypeDescriptor(type.getReturnType(), classMap));
            return builder.toString();
        }
        return remapTypeDescriptor(type, classMap);
    }

    private static String remapTypeDescriptor(Type type, Map<String, String> classMap) {
        if (type.getSort() == Type.ARRAY) {
            return "[".repeat(type.getDimensions())
                    + remapTypeDescriptor(type.getElementType(), classMap);
        }
        if (type.getSort() == Type.OBJECT) {
            String internal = type.getInternalName();
            String mapped = classMap.getOrDefault(internal, internal);
            return "L" + mapped + ";";
        }
        return type.getDescriptor();
    }
}
