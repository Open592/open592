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
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Removes provably write-only ZKM call-counter static {@code int} fields whose sole references
 * across a component library are self-increments ({@code counter++}) and optional zero resets
 * ({@code counter = 0}), skipping any ABI-protected or reflectively referenced field.
 */
public final class CounterFieldTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.counter-field";

    private record FieldKey(String owner, String name, String desc) {
    }

    private static final Set<String> SHARED_ABI_OWNERS = Set.of("client", "loader", "et", "of",
            "qn", "qt", "rp");

    private final NativeAbiGuard abiGuard = new NativeAbiGuard();

    /** Creates a new write-only counter field cleaner. */
    public CounterFieldTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Removes provably write-only static int call-counter fields and their increments.";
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
        Set<String> stringLiterals = collectStrings(library);
        Set<FieldKey> eligibleFields = new HashSet<>();
        Map<FieldKey, Integer> totalRefs = new HashMap<>();
        Map<FieldKey, Integer> incrementCounts = new HashMap<>();
        Map<FieldKey, Integer> resetCounts = new HashMap<>();

        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            for (FieldNode field : classNode.fields) {
                if ((field.access & Opcodes.ACC_STATIC) == 0
                        || (field.access & Opcodes.ACC_FINAL) != 0
                        || (field.access & Opcodes.ACC_VOLATILE) != 0) {
                    continue;
                }
                if (!"I".equals(field.desc)) {
                    continue;
                }
                if ((field.access & Opcodes.ACC_PUBLIC) != 0
                        && SHARED_ABI_OWNERS.contains(classNode.name)) {
                    continue;
                }
                if (this.abiGuard.isProtectedField(library.name(), classNode.name, field.name,
                        field.desc)) {
                    continue;
                }
                if (stringLiterals.contains(field.name)) {
                    continue;
                }
                eligibleFields.add(new FieldKey(classNode.name, field.name, field.desc));
            }
        }

        for (ClassEntry entry : library.entries()) {
            for (MethodNode method : entry.classNode().methods) {
                if (!DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                scanMethod(method, totalRefs, incrementCounts, resetCounts);
            }
        }

        Set<FieldKey> deadCounters = new HashSet<>();
        for (FieldKey field : eligibleFields) {
            int refs = totalRefs.getOrDefault(field, 0);
            int incs = incrementCounts.getOrDefault(field, 0);
            int resets = resetCounts.getOrDefault(field, 0);
            if (incs > 0 && refs == (incs * 2) + resets) {
                deadCounters.add(field);
            }
        }

        if (deadCounters.isEmpty()) {
            return 0;
        }

        int sitesPatched = 0;
        Set<String> modified = new LinkedHashSet<>();

        for (ClassEntry entry : library.entries()) {
            int classHits = 0;
            for (MethodNode method : entry.classNode().methods) {
                if (!DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                classHits += removeCounterOps(method, deadCounters);
            }
            if (classHits > 0) {
                sitesPatched += classHits;
                modified.add(entry.qualifiedId());
            }
        }

        for (FieldKey counter : deadCounters) {
            library.find(counter.owner()).ifPresent(ownerEntry -> {
                boolean removed = ownerEntry.classNode().fields
                        .removeIf(field -> counter.name().equals(field.name)
                                && counter.desc().equals(field.desc));
                if (removed) {
                    modified.add(ownerEntry.qualifiedId());
                }
            });
        }

        modifiedClasses.addAll(modified);
        return sitesPatched;
    }

    private static void scanMethod(MethodNode method, Map<FieldKey, Integer> totalRefs,
            Map<FieldKey, Integer> incrementCounts, Map<FieldKey, Integer> resetCounts) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof FieldInsnNode fieldInsn) {
                FieldKey key = new FieldKey(fieldInsn.owner, fieldInsn.name, fieldInsn.desc);
                totalRefs.merge(key, 1, Integer::sum);

                if (fieldInsn.getOpcode() == Opcodes.GETSTATIC && "I".equals(fieldInsn.desc)) {
                    FieldInsnNode matchedPut = matchIncrementTail(fieldInsn);
                    if (matchedPut != null) {
                        incrementCounts.merge(key, 1, Integer::sum);
                    }
                } else if (fieldInsn.getOpcode() == Opcodes.PUTSTATIC
                        && "I".equals(fieldInsn.desc)) {
                    AbstractInsnNode prev = DeobInsnUtils.previousReal(fieldInsn);
                    if (prev != null && prev.getOpcode() == Opcodes.ICONST_0
                            && !DeobInsnUtils.hasLabelBetween(prev, fieldInsn)) {
                        resetCounts.merge(key, 1, Integer::sum);
                    }
                }
            }
        }
    }

    private static int removeCounterOps(MethodNode method, Set<FieldKey> deadCounters) {
        int hits = 0;
        List<AbstractInsnNode> snapshot = new ArrayList<>(method.instructions.size());
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            snapshot.add(insn);
        }

        for (AbstractInsnNode insn : snapshot) {
            if (insn.getPrevious() == null && insn.getNext() == null
                    && !insn.equals(method.instructions.getFirst())) {
                continue;
            }
            if (insn instanceof FieldInsnNode get && get.getOpcode() == Opcodes.GETSTATIC) {
                FieldKey key = new FieldKey(get.owner, get.name, get.desc);
                if (!deadCounters.contains(key)) {
                    continue;
                }
                FieldInsnNode put = matchIncrementTail(get);
                if (put != null) {
                    AbstractInsnNode one = DeobInsnUtils.nextReal(get);
                    AbstractInsnNode add = DeobInsnUtils.nextReal(one);
                    method.instructions.remove(get);
                    method.instructions.remove(one);
                    method.instructions.remove(add);
                    method.instructions.remove(put);
                    hits++;
                }
            } else if (insn instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC) {
                FieldKey key = new FieldKey(put.owner, put.name, put.desc);
                if (!deadCounters.contains(key)) {
                    continue;
                }
                AbstractInsnNode prev = DeobInsnUtils.previousReal(put);
                if (prev != null && prev.getOpcode() == Opcodes.ICONST_0
                        && !DeobInsnUtils.hasLabelBetween(prev, put)) {
                    method.instructions.remove(prev);
                    method.instructions.remove(put);
                    hits++;
                }
            }
        }
        return hits;
    }

    private static FieldInsnNode matchIncrementTail(FieldInsnNode get) {
        AbstractInsnNode one = DeobInsnUtils.nextReal(get);
        if (one == null || one.getOpcode() != Opcodes.ICONST_1
                || DeobInsnUtils.hasLabelBetween(get, one)) {
            return null;
        }
        AbstractInsnNode add = DeobInsnUtils.nextReal(one);
        if (add == null || add.getOpcode() != Opcodes.IADD
                || DeobInsnUtils.hasLabelBetween(one, add)) {
            return null;
        }
        AbstractInsnNode putNode = DeobInsnUtils.nextReal(add);
        if (!(putNode instanceof FieldInsnNode put) || put.getOpcode() != Opcodes.PUTSTATIC
                || DeobInsnUtils.hasLabelBetween(add, put)) {
            return null;
        }
        if (get.owner.equals(put.owner) && get.name.equals(put.name) && get.desc.equals(put.desc)) {
            return put;
        }
        return null;
    }

    private static Set<String> collectStrings(Library library) {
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
}
