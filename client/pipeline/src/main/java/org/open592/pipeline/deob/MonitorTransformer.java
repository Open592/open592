package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Normalizes Java 1.3 {@code synchronized} monitor bytecode produced after {@code JSR}/{@code RET}
 * inlining so Vineflower reconstructs structured {@code synchronized} blocks cleanly without
 * protected-range splitting inconsistencies.
 */
public final class MonitorTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.monitor";

    private record MonitorSubroutine(VarInsnNode astore, VarInsnNode aload,
            AbstractInsnNode monitorExit, JumpInsnNode returnJump) {
    }

    /** Creates a new monitor normalization transformer. */
    public MonitorTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Inlines post-JSR MONITOREXIT subroutines, extends synchronized try ranges, and"
                + " normalizes ASTORE/ALOAD/MONITORENTER patterns.";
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
                    classHits += inlineSubroutines(method);
                    classHits += extendTryRanges(method);
                    classHits += normalizeMonitorEnter(method);
                }
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static int inlineSubroutines(MethodNode method) {
        Map<AbstractInsnNode, MonitorSubroutine> subroutines = new HashMap<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (!(insn instanceof VarInsnNode astore) || astore.getOpcode() != Opcodes.ASTORE) {
                continue;
            }
            AbstractInsnNode n1 = DeobInsnUtils.nextReal(astore);
            if (!(n1 instanceof VarInsnNode aload) || aload.getOpcode() != Opcodes.ALOAD) {
                continue;
            }
            AbstractInsnNode n2 = DeobInsnUtils.nextReal(aload);
            if (n2 == null || n2.getOpcode() != Opcodes.MONITOREXIT) {
                continue;
            }
            AbstractInsnNode n3 = DeobInsnUtils.nextReal(n2);
            if (!(n3 instanceof JumpInsnNode retJump) || retJump.getOpcode() != Opcodes.GOTO) {
                continue;
            }
            subroutines.put(astore, new MonitorSubroutine(astore, aload, n2, retJump));
        }
        if (subroutines.isEmpty()) {
            return 0;
        }

        int inlined = 0;
        List<AbstractInsnNode> snapshot = new ArrayList<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            snapshot.add(insn);
        }

        for (AbstractInsnNode insn : snapshot) {
            if (insn.getOpcode() != Opcodes.ACONST_NULL) {
                continue;
            }
            AbstractInsnNode next = DeobInsnUtils.nextReal(insn);
            if (!(next instanceof JumpInsnNode gotoSub) || gotoSub.getOpcode() != Opcodes.GOTO
                    || DeobInsnUtils.hasLabelBetween(insn, gotoSub)) {
                continue;
            }
            AbstractInsnNode targetReal = DeobInsnUtils.nextReal(gotoSub.label);
            MonitorSubroutine sub = subroutines.get(targetReal);
            if (sub == null) {
                continue;
            }
            AbstractInsnNode returnTarget = DeobInsnUtils.nextReal(sub.returnJump().label);
            AbstractInsnNode afterCall = DeobInsnUtils.nextReal(gotoSub);
            if (returnTarget == null || !returnTarget.equals(afterCall)) {
                continue;
            }
            method.instructions.set(insn, new VarInsnNode(Opcodes.ALOAD, sub.aload().var));
            method.instructions.set(gotoSub, new InsnNode(Opcodes.MONITOREXIT));
            inlined++;
        }
        return inlined;
    }

    private static int extendTryRanges(MethodNode method) {
        int extended = 0;
        for (TryCatchBlockNode block : method.tryCatchBlocks) {
            if (block.type != null) {
                continue;
            }
            AbstractInsnNode monitorEnter = DeobInsnUtils.previousReal(block.start);
            if (monitorEnter == null || monitorEnter.getOpcode() != Opcodes.MONITORENTER) {
                continue;
            }
            AbstractInsnNode aload = DeobInsnUtils.nextReal(block.end);
            if (!(aload instanceof VarInsnNode) || aload.getOpcode() != Opcodes.ALOAD) {
                continue;
            }
            AbstractInsnNode monitorExit = DeobInsnUtils.nextReal(aload);
            if (monitorExit == null || monitorExit.getOpcode() != Opcodes.MONITOREXIT) {
                continue;
            }
            AbstractInsnNode afterExit = DeobInsnUtils.nextReal(monitorExit);
            if (afterExit == null) {
                continue;
            }
            LabelNode newEnd = new LabelNode();
            method.instructions.insertBefore(afterExit, newEnd);
            block.end = newEnd;
            extended++;
        }
        return extended;
    }

    private static int normalizeMonitorEnter(MethodNode method) {
        int replaced = 0;
        List<AbstractInsnNode> snapshot = new ArrayList<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            snapshot.add(insn);
        }

        for (AbstractInsnNode insn : snapshot) {
            if (!(insn instanceof VarInsnNode astore) || astore.getOpcode() != Opcodes.ASTORE) {
                continue;
            }
            AbstractInsnNode next = DeobInsnUtils.nextReal(astore);
            if (!(next instanceof VarInsnNode aload) || aload.getOpcode() != Opcodes.ALOAD
                    || aload.var != astore.var || DeobInsnUtils.hasLabelBetween(astore, aload)) {
                continue;
            }
            AbstractInsnNode enter = DeobInsnUtils.nextReal(aload);
            if (enter == null || enter.getOpcode() != Opcodes.MONITORENTER
                    || DeobInsnUtils.hasLabelBetween(aload, enter)) {
                continue;
            }
            method.instructions.insertBefore(astore, new InsnNode(Opcodes.DUP));
            method.instructions.remove(aload);
            replaced++;
        }
        return replaced;
    }
}
