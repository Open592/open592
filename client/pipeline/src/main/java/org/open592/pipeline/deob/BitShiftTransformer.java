package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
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
 * which is strictly equivalent under the JVM specification.
 */
public final class BitShiftTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.bit-shift";

    /** Creates a new constant bit-shift normalizer. */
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
        return "Masks constant shift counts with & 31 (int) or & 63 (long) per JVMS semantics.";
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
        int hits = 0;
        List<AbstractInsnNode> snapshot = new ArrayList<>(method.instructions.size());
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            snapshot.add(insn);
        }

        for (AbstractInsnNode insn : snapshot) {
            int mask = shiftMask(insn.getOpcode());
            if (mask == 0) {
                continue;
            }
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
            if (normalized != rawValue) {
                method.instructions.set(push, DeobInsnUtils.pushIntInsn(normalized));
                hits++;
            }
        }
        return hits;
    }

    private static int shiftMask(int opcode) {
        return switch (opcode) {
            case Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR -> 31;
            case Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR -> 63;
            default -> 0;
        };
    }
}
