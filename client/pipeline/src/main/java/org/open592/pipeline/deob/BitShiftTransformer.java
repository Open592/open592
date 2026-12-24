package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.OptionalLong;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Normalizes ZKM 4.5.0 obfuscated constant bit-shift counts ({@code x << 1359108752} to
 * {@code x << (1359108752 & 31)} for {@code int} shifts and {@code & 63} for {@code long} shifts),
 * eliminates resulting zero-count no-op shifts ({@code x << 0}, {@code x >> 0}, {@code x >>> 0}),
 * and strips provable integer/long algebraic identity no-ops ({@code + 0}, {@code - 0},
 * {@code | 0}, {@code ^ 0}, {@code * 1}, {@code / 1}, {@code & -1}, and double {@code -(-x)}).
 */
public final class BitShiftTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.bit-shift";

    /** Creates a new constant bit-shift and algebraic-identity normalizer. */
    public BitShiftTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Masks constant shift counts per JVMS semantics and removes zero shifts and"
                + " exact integer/long identity operations.";
    }

    /** {@inheritDoc} */
    @Override
    public TransformResult transform(BytecodeModel model, TransformContext context) {
        Objects.requireNonNull(model, "model");
        int visited = 0;
        int sitesPatched = 0;
        List<String> modified = new ArrayList<>();

        for (Library library : model.libraries()) {
            for (ClassEntry entry : library.entries()) {
                visited++;
                int classHits = 0;
                for (MethodNode method : entry.classNode().methods) {
                    if (!DeobInsnUtils.hasCode(method)) {
                        continue;
                    }
                    classHits += normalizeMethod(method);
                }
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static int normalizeMethod(MethodNode method) {
        int totalHits = 0;
        boolean changed;
        do {
            changed = false;
            List<AbstractInsnNode> snapshot = new ArrayList<>(method.instructions.size());
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                snapshot.add(insn);
            }

            for (AbstractInsnNode insn : snapshot) {
                if (!DeobInsnUtils.isAttached(method, insn)) {
                    continue;
                }
                int op = insn.getOpcode();
                int mask = shiftMask(op);
                if (mask != 0) {
                    AbstractInsnNode push = DeobInsnUtils.previousReal(insn);
                    if (push == null || DeobInsnUtils.hasLabelBetween(push, insn)) {
                        continue;
                    }
                    OptionalInt raw = DeobInsnUtils.intConstantValue(push);
                    if (raw.isEmpty()) {
                        continue;
                    }
                    int rawValue = raw.getAsInt();
                    int normalized = rawValue & mask;
                    if (normalized == 0) {
                        method.instructions.remove(push);
                        method.instructions.remove(insn);
                        totalHits++;
                        changed = true;
                    } else if (normalized != rawValue) {
                        method.instructions.set(push, DeobInsnUtils.pushIntInsn(normalized));
                        totalHits++;
                        changed = true;
                    }
                    continue;
                }

                if (tryRemoveIdentityOp(method, insn)) {
                    totalHits++;
                    changed = true;
                }
            }
        } while (changed);
        return totalHits;
    }

    private static boolean tryRemoveIdentityOp(MethodNode method, AbstractInsnNode insn) {
        AbstractInsnNode prev = DeobInsnUtils.previousReal(insn);
        if (prev == null || DeobInsnUtils.hasLabelBetween(prev, insn)) {
            return false;
        }
        int op = insn.getOpcode();
        boolean remove = switch (op) {
            case Opcodes.INEG, Opcodes.LNEG -> prev.getOpcode() == op;
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IOR, Opcodes.IXOR -> {
                OptionalInt val = DeobInsnUtils.intConstantValue(prev);
                yield val.isPresent() && val.getAsInt() == 0;
            }
            case Opcodes.IMUL, Opcodes.IDIV -> {
                OptionalInt val = DeobInsnUtils.intConstantValue(prev);
                yield val.isPresent() && val.getAsInt() == 1;
            }
            case Opcodes.IAND -> {
                OptionalInt val = DeobInsnUtils.intConstantValue(prev);
                yield val.isPresent() && val.getAsInt() == -1;
            }
            case Opcodes.LADD, Opcodes.LSUB, Opcodes.LOR, Opcodes.LXOR -> {
                OptionalLong val = DeobInsnUtils.longConstantValue(prev);
                yield val.isPresent() && val.getAsLong() == 0L;
            }
            case Opcodes.LMUL, Opcodes.LDIV -> {
                OptionalLong val = DeobInsnUtils.longConstantValue(prev);
                yield val.isPresent() && val.getAsLong() == 1L;
            }
            case Opcodes.LAND -> {
                OptionalLong val = DeobInsnUtils.longConstantValue(prev);
                yield val.isPresent() && val.getAsLong() == -1L;
            }
            default -> false;
        };
        if (remove) {
            method.instructions.remove(prev);
            method.instructions.remove(insn);
            return true;
        }
        return false;
    }

    private static int shiftMask(int opcode) {
        return switch (opcode) {
            case Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR -> 31;
            case Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR -> 63;
            default -> 0;
        };
    }
}
