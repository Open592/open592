package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Eliminates trivial {@code GOTO} instructions targeting the immediately following real instruction
 * (commonly exposed after opaque-predicate folding and basic-block reordering).
 */
public final class RedundantGotoTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.redundant-goto";

    /** Creates a new redundant-goto elimination transformer. */
    public RedundantGotoTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Removes trivial fallthrough GOTO instructions targeting the immediately following"
                + " instruction.";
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
                    classHits += removeRedundantGotos(method);
                }
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static int removeRedundantGotos(MethodNode method) {
        int removed = 0;
        boolean changed;
        do {
            changed = false;
            List<JumpInsnNode> redundant = new ArrayList<>();
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.GOTO) {
                    AbstractInsnNode nextReal = DeobInsnUtils.nextReal(jump);
                    AbstractInsnNode targetReal = DeobInsnUtils.nextReal(jump.label);
                    if (nextReal != null && nextReal.equals(targetReal)) {
                        redundant.add(jump);
                    }
                }
            }
            for (JumpInsnNode jump : redundant) {
                method.instructions.remove(jump);
                removed++;
                changed = true;
            }
        } while (changed);
        return removed;
    }
}
