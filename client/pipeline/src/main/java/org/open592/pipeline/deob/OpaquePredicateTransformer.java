package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Removes provably-zero ZKM 4.5.0 flow obstructor fields and folds their opaque predicate branches
 * ({@code if (obstructor == 0)} to {@code goto} and {@code if (obstructor != 0)} to fallthrough),
 * restoring reducible control flow without altering runtime semantics.
 */
public final class OpaquePredicateTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.opaque-predicate";

    private record FieldKey(String owner, String name, String desc) {
    }

    private record ObstructorInit(MethodNode method, FieldKey targetField, FieldKey guardField,
            List<AbstractInsnNode> bodyToRemove, FieldInsnNode putStaticInsn) {
    }

    private final NativeAbiGuard abiGuard = new NativeAbiGuard();

    /** Creates a new opaque predicate deobfuscation transformer. */
    public OpaquePredicateTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Removes provably-zero ZKM 4.5.0 flow obstructors and folds opaque predicate jumps.";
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
        Set<String> reflectiveStrings = collectStringLiterals(library);
        Map<FieldKey, List<FieldInsnNode>> allPuts = new HashMap<>();
        Map<FieldKey, FieldNode> staticZeroCandidates = new HashMap<>();
        List<ObstructorInit> candidateInits = new ArrayList<>();

        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            for (FieldNode field : classNode.fields) {
                if ((field.access & Opcodes.ACC_STATIC) == 0
                        || (field.access & Opcodes.ACC_FINAL) != 0) {
                    continue;
                }
                if (!"I".equals(field.desc) && !"Z".equals(field.desc)) {
                    continue;
                }
                if (this.abiGuard.isProtectedField(library.name(), classNode.name, field.name,
                        field.desc)) {
                    continue;
                }
                if (field.value instanceof Integer intVal && intVal != 0) {
                    continue;
                }
                if (reflectiveStrings.contains(field.name)) {
                    continue;
                }
                staticZeroCandidates.put(new FieldKey(classNode.name, field.name, field.desc),
                        field);
            }

            for (MethodNode method : classNode.methods) {
                if (!DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof FieldInsnNode fieldInsn
                            && fieldInsn.getOpcode() == Opcodes.PUTSTATIC) {
                        FieldKey key = new FieldKey(fieldInsn.owner, fieldInsn.name,
                                fieldInsn.desc);
                        allPuts.computeIfAbsent(key, ignored -> new ArrayList<>()).add(fieldInsn);
                    }
                }
                findObstructorInitializers(method, candidateInits);
            }
        }

        Set<FieldKey> initTargets = new HashSet<>();
        Map<FieldKey, Set<FieldInsnNode>> matchedPutNodesByField = new HashMap<>();
        Map<FieldKey, Set<FieldKey>> guardDependencies = new HashMap<>();
        for (ObstructorInit init : candidateInits) {
            if (!staticZeroCandidates.containsKey(init.targetField())) {
                continue;
            }
            if (init.guardField() != null && !staticZeroCandidates.containsKey(init.guardField())) {
                continue;
            }
            initTargets.add(init.targetField());
            matchedPutNodesByField.computeIfAbsent(init.targetField(), ignored -> new HashSet<>())
                    .add(init.putStaticInsn());
            if (init.guardField() != null) {
                guardDependencies.computeIfAbsent(init.targetField(), ignored -> new HashSet<>())
                        .add(init.guardField());
            }
        }

        Set<FieldKey> candidateSet = new HashSet<>(initTargets);
        for (Set<FieldKey> guards : guardDependencies.values()) {
            candidateSet.addAll(guards);
        }

        boolean pruned = true;
        while (pruned) {
            pruned = false;
            Set<FieldKey> nextInvalid = new HashSet<>();
            for (FieldKey field : candidateSet) {
                if (!staticZeroCandidates.containsKey(field)) {
                    nextInvalid.add(field);
                    continue;
                }
                List<FieldInsnNode> puts = allPuts.getOrDefault(field, List.of());
                Set<FieldInsnNode> matchedPuts = matchedPutNodesByField.getOrDefault(field,
                        Set.of());
                for (FieldInsnNode put : puts) {
                    if (matchedPuts.contains(put)) {
                        continue;
                    }
                    AbstractInsnNode prev = DeobInsnUtils.previousReal(put);
                    if (prev == null || prev.getOpcode() != Opcodes.ICONST_0
                            || DeobInsnUtils.hasLabelBetween(prev, put)) {
                        nextInvalid.add(field);
                        break;
                    }
                }
                for (FieldKey guard : guardDependencies.getOrDefault(field, Set.of())) {
                    if (!candidateSet.contains(guard)) {
                        nextInvalid.add(field);
                        break;
                    }
                }
            }
            if (!nextInvalid.isEmpty()) {
                candidateSet.removeAll(nextInvalid);
                pruned = true;
            }
        }

        if (candidateSet.isEmpty()) {
            return 0;
        }

        int totalSites = 0;
        Set<String> modifiedSet = new LinkedHashSet<>();

        for (ObstructorInit init : candidateInits) {
            if (!candidateSet.contains(init.targetField())) {
                continue;
            }
            for (AbstractInsnNode insn : init.bodyToRemove()) {
                if (insn.getPrevious() != null || insn.getNext() != null
                        || insn.equals(init.method().instructions.getFirst())) {
                    init.method().instructions.remove(insn);
                }
            }
            totalSites++;
        }

        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            int classHits = 0;
            for (MethodNode method : classNode.methods) {
                if (!DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                classHits += rewriteMethod(method, candidateSet);
            }
            if (classHits > 0) {
                totalSites += classHits;
                modifiedSet.add(entry.qualifiedId());
            }
        }

        Set<FieldKey> stillReferenced = new HashSet<>();
        for (ClassEntry entry : library.entries()) {
            for (MethodNode method : entry.classNode().methods) {
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof FieldInsnNode fieldInsn) {
                        FieldKey key = new FieldKey(fieldInsn.owner, fieldInsn.name,
                                fieldInsn.desc);
                        if (candidateSet.contains(key)) {
                            stillReferenced.add(key);
                        }
                    }
                }
            }
        }

        for (FieldKey obstructor : candidateSet) {
            if (stillReferenced.contains(obstructor)) {
                continue;
            }
            library.find(obstructor.owner()).ifPresent(ownerEntry -> {
                boolean removed = ownerEntry.classNode().fields
                        .removeIf(field -> obstructor.name().equals(field.name)
                                && obstructor.desc().equals(field.desc));
                if (removed) {
                    modifiedSet.add(ownerEntry.qualifiedId());
                }
            });
        }

        modifiedClasses.addAll(modifiedSet);
        return totalSites;
    }

    private static int rewriteMethod(MethodNode method, Set<FieldKey> obstructors) {
        int hits = 0;
        Set<Integer> zeroLocals = findObstructorLocals(method, obstructors);

        List<AbstractInsnNode> snapshot = snapshotInstructions(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!isAttached(method, insn)) {
                continue;
            }
            if (isObstructorLoad(insn, obstructors, zeroLocals)) {
                AbstractInsnNode next = DeobInsnUtils.nextReal(insn);
                if (next instanceof JumpInsnNode jump && !DeobInsnUtils.hasLabelBetween(insn, jump)
                        && (jump.getOpcode() == Opcodes.IFEQ || jump.getOpcode() == Opcodes.IFNE)) {
                    if (jump.getOpcode() == Opcodes.IFEQ) {
                        method.instructions.remove(insn);
                        jump.setOpcode(Opcodes.GOTO);
                    } else {
                        method.instructions.remove(insn);
                        method.instructions.remove(jump);
                    }
                    hits++;
                }
            }
        }

        for (AbstractInsnNode insn : snapshotInstructions(method)) {
            if (!isAttached(method, insn)) {
                continue;
            }
            if (insn instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC
                    && obstructors.contains(new FieldKey(put.owner, put.name, put.desc))) {
                AbstractInsnNode prev = DeobInsnUtils.previousReal(put);
                if (prev != null && prev.getOpcode() == Opcodes.ICONST_0
                        && !DeobInsnUtils.hasLabelBetween(prev, put)) {
                    method.instructions.remove(prev);
                    method.instructions.remove(put);
                    hits++;
                }
            }
        }

        Set<Integer> stillLoadedLocals = new HashSet<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof VarInsnNode varInsn && varInsn.getOpcode() == Opcodes.ILOAD) {
                stillLoadedLocals.add(varInsn.var);
            }
        }

        for (AbstractInsnNode insn : snapshotInstructions(method)) {
            if (!isAttached(method, insn)) {
                continue;
            }
            if (insn instanceof FieldInsnNode get && get.getOpcode() == Opcodes.GETSTATIC
                    && obstructors.contains(new FieldKey(get.owner, get.name, get.desc))) {
                AbstractInsnNode next = DeobInsnUtils.nextReal(get);
                if (next instanceof VarInsnNode store && store.getOpcode() == Opcodes.ISTORE
                        && zeroLocals.contains(store.var) && !stillLoadedLocals.contains(store.var)
                        && !DeobInsnUtils.hasLabelBetween(get, store)) {
                    method.instructions.remove(get);
                    method.instructions.remove(store);
                    hits++;
                }
            }
        }

        return hits;
    }

    private static Set<Integer> findObstructorLocals(MethodNode method, Set<FieldKey> obstructors) {
        int paramSlots = computeParameterSlots(method);
        Set<Integer> candidates = new HashSet<>();
        Set<Integer> disqualified = new HashSet<>();

        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof VarInsnNode varInsn) {
                int op = varInsn.getOpcode();
                if (op == Opcodes.ISTORE) {
                    AbstractInsnNode prev = DeobInsnUtils.previousReal(varInsn);
                    if (varInsn.var >= paramSlots && prev instanceof FieldInsnNode get
                            && get.getOpcode() == Opcodes.GETSTATIC
                            && obstructors.contains(new FieldKey(get.owner, get.name, get.desc))
                            && !DeobInsnUtils.hasLabelBetween(get, varInsn)) {
                        candidates.add(varInsn.var);
                    } else {
                        disqualified.add(varInsn.var);
                    }
                } else if (op == Opcodes.LSTORE || op == Opcodes.FSTORE || op == Opcodes.DSTORE
                        || op == Opcodes.ASTORE) {
                    disqualified.add(varInsn.var);
                }
            } else if (insn instanceof IincInsnNode iinc) {
                disqualified.add(iinc.var);
            }
        }
        candidates.removeAll(disqualified);
        return candidates;
    }

    private static void findObstructorInitializers(MethodNode method,
            List<ObstructorInit> results) {
        Map<Integer, FieldKey> localFieldMap = collectSingleStaticIntStores(method);

        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            FieldKey guardField = extractGuardField(insn, localFieldMap);
            if (guardField == null) {
                continue;
            }
            AbstractInsnNode ifEq = DeobInsnUtils.nextReal(insn);
            if (!(ifEq instanceof JumpInsnNode jump) || jump.getOpcode() != Opcodes.IFEQ) {
                continue;
            }

            AbstractInsnNode n1 = DeobInsnUtils.nextReal(jump);
            if (n1 == null) {
                continue;
            }

            if (tryMatchIntIncrementInit(method, guardField, n1, results)) {
                continue;
            }
            tryMatchBooleanToggleInit(method, guardField, n1, localFieldMap, results);
        }
    }

    private static boolean tryMatchIntIncrementInit(MethodNode method, FieldKey guardField,
            AbstractInsnNode start, List<ObstructorInit> results) {
        List<AbstractInsnNode> body = new ArrayList<>();
        AbstractInsnNode cursor = start;
        if (cursor instanceof FieldInsnNode get && get.getOpcode() == Opcodes.GETSTATIC) {
            AbstractInsnNode store = DeobInsnUtils.nextReal(get);
            if (store instanceof VarInsnNode istore && istore.getOpcode() == Opcodes.ISTORE) {
                body.add(get);
                body.add(istore);
                cursor = DeobInsnUtils.nextReal(istore);
            }
        }
        if (!(cursor instanceof IincInsnNode iinc)) {
            return false;
        }
        body.add(iinc);
        AbstractInsnNode load = DeobInsnUtils.nextReal(iinc);
        if (!(load instanceof VarInsnNode iload) || iload.getOpcode() != Opcodes.ILOAD
                || iload.var != iinc.var) {
            return false;
        }
        body.add(iload);
        AbstractInsnNode putNode = DeobInsnUtils.nextReal(iload);
        if (!(putNode instanceof FieldInsnNode put) || put.getOpcode() != Opcodes.PUTSTATIC) {
            return false;
        }
        body.add(put);
        results.add(new ObstructorInit(method, new FieldKey(put.owner, put.name, put.desc),
                guardField, body, put));
        return true;
    }

    private static boolean tryMatchBooleanToggleInit(MethodNode method, FieldKey guardField,
            AbstractInsnNode start, Map<Integer, FieldKey> localFieldMap,
            List<ObstructorInit> results) {
        if (extractGuardField(start, localFieldMap) == null
                && !(start instanceof VarInsnNode varLoad && varLoad.getOpcode() == Opcodes.ILOAD)
                && !(start instanceof FieldInsnNode get && get.getOpcode() == Opcodes.GETSTATIC)) {
            return false;
        }
        AbstractInsnNode innerJump = DeobInsnUtils.nextReal(start);
        if (!(innerJump instanceof JumpInsnNode innerIfEq)
                || innerIfEq.getOpcode() != Opcodes.IFEQ) {
            return false;
        }
        AbstractInsnNode c1 = DeobInsnUtils.nextReal(innerIfEq);
        if (c1 == null || DeobInsnUtils.intConstantValue(c1).isEmpty()) {
            return false;
        }
        AbstractInsnNode gotoInsn = DeobInsnUtils.nextReal(c1);
        if (!(gotoInsn instanceof JumpInsnNode g) || g.getOpcode() != Opcodes.GOTO) {
            return false;
        }
        AbstractInsnNode c2 = DeobInsnUtils.nextReal(g);
        if (c2 == null || DeobInsnUtils.intConstantValue(c2).isEmpty()) {
            return false;
        }
        AbstractInsnNode putNode = DeobInsnUtils.nextReal(c2);
        if (!(putNode instanceof FieldInsnNode put) || put.getOpcode() != Opcodes.PUTSTATIC) {
            return false;
        }
        List<AbstractInsnNode> body = List.of(start, innerIfEq, c1, g, c2, put);
        results.add(new ObstructorInit(method, new FieldKey(put.owner, put.name, put.desc),
                guardField, body, put));
        return true;
    }

    private static Map<Integer, FieldKey> collectSingleStaticIntStores(MethodNode method) {
        Map<Integer, FieldKey> result = new HashMap<>();
        Set<Integer> ambiguous = new HashSet<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof VarInsnNode store && store.getOpcode() == Opcodes.ISTORE) {
                AbstractInsnNode prev = DeobInsnUtils.previousReal(store);
                if (prev instanceof FieldInsnNode get && get.getOpcode() == Opcodes.GETSTATIC
                        && ("I".equals(get.desc) || "Z".equals(get.desc))) {
                    FieldKey key = new FieldKey(get.owner, get.name, get.desc);
                    FieldKey existing = result.putIfAbsent(store.var, key);
                    if (existing != null && !existing.equals(key)) {
                        ambiguous.add(store.var);
                    }
                } else {
                    ambiguous.add(store.var);
                }
            } else if (insn instanceof IincInsnNode iinc) {
                ambiguous.add(iinc.var);
            }
        }
        for (Integer slot : ambiguous) {
            result.remove(slot);
        }
        return result;
    }

    private static FieldKey extractGuardField(AbstractInsnNode insn,
            Map<Integer, FieldKey> localFieldMap) {
        if (insn instanceof FieldInsnNode get && get.getOpcode() == Opcodes.GETSTATIC
                && ("I".equals(get.desc) || "Z".equals(get.desc))) {
            return new FieldKey(get.owner, get.name, get.desc);
        }
        if (insn instanceof VarInsnNode load && load.getOpcode() == Opcodes.ILOAD) {
            return localFieldMap.get(load.var);
        }
        return null;
    }

    private static boolean isObstructorLoad(AbstractInsnNode insn, Set<FieldKey> obstructors,
            Set<Integer> zeroLocals) {
        if (insn instanceof FieldInsnNode get && get.getOpcode() == Opcodes.GETSTATIC) {
            return obstructors.contains(new FieldKey(get.owner, get.name, get.desc));
        }
        return insn instanceof VarInsnNode load && load.getOpcode() == Opcodes.ILOAD
                && zeroLocals.contains(load.var);
    }

    private static int computeParameterSlots(MethodNode method) {
        int slots = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type argType : Type.getArgumentTypes(method.desc)) {
            slots += argType.getSize();
        }
        return slots;
    }

    private static Set<String> collectStringLiterals(Library library) {
        Set<String> strings = new HashSet<>();
        for (ClassEntry entry : library.entries()) {
            for (MethodNode method : entry.classNode().methods) {
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String literal) {
                        strings.add(literal);
                    }
                }
            }
        }
        return strings;
    }

    private static List<AbstractInsnNode> snapshotInstructions(MethodNode method) {
        List<AbstractInsnNode> list = new ArrayList<>(method.instructions.size());
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            list.add(insn);
        }
        return list;
    }

    private static boolean isAttached(MethodNode method, AbstractInsnNode insn) {
        return insn.getPrevious() != null || insn.getNext() != null
                || insn.equals(method.instructions.getFirst());
    }
}
