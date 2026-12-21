package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Simplifies ZKM 4.5.0 bitwise-complement comparison idioms ({@code (a ^ -1) < (b ^ -1)} to
 * {@code a > b}, {@code (a ^ -1) == ~const} to {@code a == const}, and {@code (a ^ -1) == 0} to
 * {@code a == -1}) using ASM {@link SourceInterpreter} dataflow proofs to preserve exact 32-bit
 * signed Java semantics.
 */
public final class BitwiseComparisonTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.bitwise-comparison";

    private record ComplementSite(AbstractInsnNode minusOnePush, AbstractInsnNode ixorInsn) {
    }

    /** Creates a new bitwise-comparison simplification transformer. */
    public BitwiseComparisonTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Simplifies ZKM 4.5.0 (x ^ -1) inverted integer comparisons while preserving exact"
                + " 32-bit two's-complement semantics.";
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
                    classHits += simplifyMethod(entry.internalName(), method);
                }
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static int simplifyMethod(String ownerInternalName, MethodNode method) {
        int totalHits = 0;
        boolean changed;
        do {
            changed = false;
            Frame<SourceValue>[] frames;
            try {
                Analyzer<SourceValue> analyzer = new Analyzer<>(new SourceInterpreter());
                frames = analyzer.analyze(ownerInternalName, method);
            } catch (AnalyzerException exception) {
                return totalHits;
            }

            List<AbstractInsnNode> insns = new ArrayList<>(method.instructions.size());
            IdentityHashMap<AbstractInsnNode, Integer> indexOf = new IdentityHashMap<>();
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                indexOf.put(insn, insns.size());
                insns.add(insn);
            }

            int passHits = 0;
            for (int idx = 0; idx < insns.size(); idx++) {
                AbstractInsnNode insn = insns.get(idx);
                if (!(insn instanceof JumpInsnNode jump) || idx >= frames.length
                        || frames[idx] == null) {
                    continue;
                }
                int op = jump.getOpcode();
                if (isIntBinaryCompare(op)) {
                    if (trySimplifyBinaryCompare(method, jump, idx, frames, indexOf)) {
                        passHits++;
                    }
                } else if (isIntZeroCompare(op)) {
                    if (trySimplifyZeroCompare(method, jump, idx, frames, indexOf)) {
                        passHits++;
                    }
                }
            }
            if (passHits > 0) {
                totalHits += passHits;
                changed = true;
            }
        } while (changed);
        return totalHits;
    }

    private static boolean trySimplifyBinaryCompare(MethodNode method, JumpInsnNode jump,
            int jumpIdx, Frame<SourceValue>[] frames,
            IdentityHashMap<AbstractInsnNode, Integer> indexOf) {
        Frame<SourceValue> frame = frames[jumpIdx];
        int stackSize = frame.getStackSize();
        if (stackSize < 2) {
            return false;
        }
        SourceValue leftVal = frame.getStack(stackSize - 2);
        SourceValue rightVal = frame.getStack(stackSize - 1);

        ComplementSite leftComp = findSingleUseComplement(leftVal, jumpIdx, frames, indexOf);
        ComplementSite rightComp = findSingleUseComplement(rightVal, jumpIdx, frames, indexOf);

        if (leftComp != null && rightComp != null) {
            method.instructions.remove(leftComp.minusOnePush());
            method.instructions.remove(leftComp.ixorInsn());
            method.instructions.remove(rightComp.minusOnePush());
            method.instructions.remove(rightComp.ixorInsn());
            jump.setOpcode(flipBinaryCompare(jump.getOpcode()));
            return true;
        }

        if (leftComp != null) {
            AbstractInsnNode rightConst = findSingleUseConstPush(rightVal, jumpIdx, frames,
                    indexOf);
            if (rightConst != null) {
                OptionalInt value = DeobInsnUtils.intConstantValue(rightConst);
                if (value.isPresent()) {
                    method.instructions.remove(leftComp.minusOnePush());
                    method.instructions.remove(leftComp.ixorInsn());
                    method.instructions.set(rightConst,
                            DeobInsnUtils.pushIntInsn(~value.getAsInt()));
                    jump.setOpcode(flipBinaryCompare(jump.getOpcode()));
                    return true;
                }
            }
        }

        if (rightComp != null) {
            AbstractInsnNode leftConst = findSingleUseConstPush(leftVal, jumpIdx, frames, indexOf);
            if (leftConst != null) {
                OptionalInt value = DeobInsnUtils.intConstantValue(leftConst);
                if (value.isPresent()) {
                    method.instructions.set(leftConst,
                            DeobInsnUtils.pushIntInsn(~value.getAsInt()));
                    method.instructions.remove(rightComp.minusOnePush());
                    method.instructions.remove(rightComp.ixorInsn());
                    jump.setOpcode(flipBinaryCompare(jump.getOpcode()));
                    return true;
                }
            }
        }

        return false;
    }

    private static boolean trySimplifyZeroCompare(MethodNode method, JumpInsnNode jump, int jumpIdx,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> indexOf) {
        Frame<SourceValue> frame = frames[jumpIdx];
        if (frame.getStackSize() < 1) {
            return false;
        }
        SourceValue topVal = frame.getStack(frame.getStackSize() - 1);
        ComplementSite comp = findSingleUseComplement(topVal, jumpIdx, frames, indexOf);
        if (comp == null) {
            return false;
        }
        AbstractInsnNode prevReal = DeobInsnUtils.previousReal(jump);
        if (!comp.ixorInsn().equals(prevReal)
                || DeobInsnUtils.hasLabelBetween(comp.ixorInsn(), jump)) {
            return false;
        }

        int op = jump.getOpcode();
        return switch (op) {
            case Opcodes.IFEQ -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.set(comp.ixorInsn(), new InsnNode(Opcodes.ICONST_M1));
                jump.setOpcode(Opcodes.IF_ICMPEQ);
                yield true;
            }
            case Opcodes.IFNE -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.set(comp.ixorInsn(), new InsnNode(Opcodes.ICONST_M1));
                jump.setOpcode(Opcodes.IF_ICMPNE);
                yield true;
            }
            case Opcodes.IFLT -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.remove(comp.ixorInsn());
                jump.setOpcode(Opcodes.IFGE);
                yield true;
            }
            case Opcodes.IFGE -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.remove(comp.ixorInsn());
                jump.setOpcode(Opcodes.IFLT);
                yield true;
            }
            case Opcodes.IFLE -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.set(comp.ixorInsn(), new InsnNode(Opcodes.ICONST_M1));
                jump.setOpcode(Opcodes.IF_ICMPGE);
                yield true;
            }
            case Opcodes.IFGT -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.set(comp.ixorInsn(), new InsnNode(Opcodes.ICONST_M1));
                jump.setOpcode(Opcodes.IF_ICMPLT);
                yield true;
            }
            default -> false;
        };
    }

    private static ComplementSite findSingleUseComplement(SourceValue value, int consumerIdx,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> indexOf) {
        if (value == null || value.insns.size() != 1) {
            return null;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        if (producer.getOpcode() != Opcodes.IXOR) {
            return null;
        }
        Integer ixorIdx = indexOf.get(producer);
        if (ixorIdx == null || ixorIdx >= consumerIdx || frames[ixorIdx] == null) {
            return null;
        }
        if (!isConsumedExclusivelyBy(producer, ixorIdx, consumerIdx, frames)) {
            return null;
        }

        Frame<SourceValue> ixorFrame = frames[ixorIdx];
        int top = ixorFrame.getStackSize();
        if (top < 2) {
            return null;
        }
        SourceValue opLeft = ixorFrame.getStack(top - 2);
        SourceValue opRight = ixorFrame.getStack(top - 1);

        AbstractInsnNode m1Right = findSingleUseConstPush(opRight, ixorIdx, frames, indexOf);
        if (m1Right != null && isMinusOne(m1Right)
                && !DeobInsnUtils.hasLabelBetween(m1Right, producer)) {
            return new ComplementSite(m1Right, producer);
        }

        AbstractInsnNode m1Left = findSingleUseConstPush(opLeft, ixorIdx, frames, indexOf);
        if (m1Left != null && isMinusOne(m1Left)
                && !DeobInsnUtils.hasLabelBetween(m1Left, producer)) {
            return new ComplementSite(m1Left, producer);
        }

        return null;
    }

    private static AbstractInsnNode findSingleUseConstPush(SourceValue value, int consumerIdx,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> indexOf) {
        if (value == null || value.insns.size() != 1) {
            return null;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        if (DeobInsnUtils.intConstantValue(producer).isEmpty()) {
            return null;
        }
        Integer prodIdx = indexOf.get(producer);
        if (prodIdx == null || prodIdx >= consumerIdx) {
            return null;
        }
        if (!isConsumedExclusivelyBy(producer, prodIdx, consumerIdx, frames)) {
            return null;
        }
        return producer;
    }

    private static boolean isConsumedExclusivelyBy(AbstractInsnNode producer, int prodIdx,
            int consumerIdx, Frame<SourceValue>[] frames) {
        for (int i = 0; i < frames.length; i++) {
            Frame<SourceValue> frame = frames[i];
            if (frame == null) {
                continue;
            }
            for (int local = 0; local < frame.getLocals(); local++) {
                if (frame.getLocal(local).insns.contains(producer)) {
                    return false;
                }
            }
            int occurrences = 0;
            for (int slot = 0; slot < frame.getStackSize(); slot++) {
                SourceValue slotVal = frame.getStack(slot);
                if (slotVal.insns.contains(producer)) {
                    occurrences++;
                    if (slotVal.insns.size() != 1) {
                        return false;
                    }
                }
            }
            if (occurrences > 1) {
                return false;
            }
            if (occurrences == 1 && (i <= prodIdx || i > consumerIdx)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isMinusOne(AbstractInsnNode insn) {
        OptionalInt value = DeobInsnUtils.intConstantValue(insn);
        return value.isPresent() && value.getAsInt() == -1;
    }

    private static boolean isIntBinaryCompare(int opcode) {
        return switch (opcode) {
            case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPLE,
                    Opcodes.IF_ICMPGT, Opcodes.IF_ICMPGE ->
                true;
            default -> false;
        };
    }

    private static boolean isIntZeroCompare(int opcode) {
        return switch (opcode) {
            case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFLE, Opcodes.IFGT,
                    Opcodes.IFGE ->
                true;
            default -> false;
        };
    }

    private static int flipBinaryCompare(int opcode) {
        return switch (opcode) {
            case Opcodes.IF_ICMPEQ -> Opcodes.IF_ICMPEQ;
            case Opcodes.IF_ICMPNE -> Opcodes.IF_ICMPNE;
            case Opcodes.IF_ICMPLT -> Opcodes.IF_ICMPGT;
            case Opcodes.IF_ICMPLE -> Opcodes.IF_ICMPGE;
            case Opcodes.IF_ICMPGT -> Opcodes.IF_ICMPLT;
            case Opcodes.IF_ICMPGE -> Opcodes.IF_ICMPLE;
            default -> opcode;
        };
    }
}
