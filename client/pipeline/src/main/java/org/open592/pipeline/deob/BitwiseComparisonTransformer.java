package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.OptionalLong;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceValue;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Simplifies ZKM 4.5.0 bitwise-complement comparison idioms across both 32-bit {@code int}
 * ({@code ~a < ~b} to {@code a > b}, {@code ~a == ~const} to {@code a == const}, {@code ~a == 0} to
 * {@code a == -1}) and 64-bit {@code long} ({@code ~a < ~b}, {@code ~a != 0L} to {@code a != -1L},
 * and widened {@code (long)(~int)} comparisons via {@code LCMP}), plus double-complement
 * cancellations ({@code ~~x} to {@code x}), using ASM {@link SourceInterpreter} dataflow proofs to
 * preserve exact two's-complement Java semantics.
 */
public final class BitwiseComparisonTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.bitwise-comparison";

    private record ComplementSite(AbstractInsnNode minusOnePush, AbstractInsnNode xorInsn) {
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
        return "Simplifies ZKM 4.5.0 int and long (~x) inverted comparisons and ~~x double"
                + " complements while preserving exact two's-complement semantics.";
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
            int doubleHits = simplifyDoubleComplements(method);
            if (doubleHits > 0) {
                totalHits += doubleHits;
                changed = true;
            }

            Frame<SourceValue>[] frames;
            try {
                frames = DeobInsnUtils.analyzeSources(ownerInternalName, method);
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
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts = countConsumers(insns,
                    frames);

            int passHits = 0;
            for (int idx = 0; idx < insns.size(); idx++) {
                AbstractInsnNode insn = insns.get(idx);
                if (!(insn instanceof JumpInsnNode jump) || !DeobInsnUtils.isAttached(method, jump)
                        || idx >= frames.length || frames[idx] == null) {
                    continue;
                }
                int op = jump.getOpcode();
                if (isIntBinaryCompare(op)) {
                    if (trySimplifyBinaryCompare(method, jump, idx, frames, indexOf,
                            consumerCounts)) {
                        passHits++;
                        break;
                    }
                } else if (isIntZeroCompare(op)) {
                    if (trySimplifyLongCompare(method, jump, idx, frames, indexOf, consumerCounts)
                            || trySimplifyZeroCompare(method, jump, idx, frames, indexOf,
                                    consumerCounts)) {
                        passHits++;
                        break;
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

    private static int simplifyDoubleComplements(MethodNode method) {
        int hits = 0;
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
            if (op != Opcodes.IXOR && op != Opcodes.LXOR) {
                continue;
            }
            AbstractInsnNode m2 = DeobInsnUtils.previousReal(insn);
            if (m2 == null || DeobInsnUtils.hasLabelBetween(m2, insn)) {
                continue;
            }
            boolean isM2 = op == Opcodes.IXOR ? isIntMinusOne(m2) : isLongMinusOne(m2);
            if (!isM2) {
                continue;
            }
            AbstractInsnNode xor1 = DeobInsnUtils.previousReal(m2);
            if (xor1 == null || xor1.getOpcode() != op || DeobInsnUtils.hasLabelBetween(xor1, m2)) {
                continue;
            }
            AbstractInsnNode m1 = DeobInsnUtils.previousReal(xor1);
            if (m1 == null || DeobInsnUtils.hasLabelBetween(m1, xor1)) {
                continue;
            }
            boolean isM1 = op == Opcodes.IXOR ? isIntMinusOne(m1) : isLongMinusOne(m1);
            if (!isM1) {
                continue;
            }
            method.instructions.remove(m1);
            method.instructions.remove(xor1);
            method.instructions.remove(m2);
            method.instructions.remove(insn);
            hits++;
        }
        return hits;
    }

    private static boolean trySimplifyBinaryCompare(MethodNode method, JumpInsnNode jump,
            int jumpIdx, Frame<SourceValue>[] frames,
            IdentityHashMap<AbstractInsnNode, Integer> indexOf,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts) {
        Frame<SourceValue> frame = frames[jumpIdx];
        int stackSize = frame.getStackSize();
        if (stackSize < 2) {
            return false;
        }
        SourceValue leftVal = frame.getStack(stackSize - 2);
        SourceValue rightVal = frame.getStack(stackSize - 1);

        ComplementSite leftComp = findSingleUseIntComplement(leftVal, jumpIdx, frames, indexOf,
                consumerCounts);
        ComplementSite rightComp = findSingleUseIntComplement(rightVal, jumpIdx, frames, indexOf,
                consumerCounts);

        if (leftComp != null && rightComp != null) {
            method.instructions.remove(leftComp.minusOnePush());
            method.instructions.remove(leftComp.xorInsn());
            method.instructions.remove(rightComp.minusOnePush());
            method.instructions.remove(rightComp.xorInsn());
            jump.setOpcode(flipBinaryCompare(jump.getOpcode()));
            return true;
        }

        if (leftComp != null) {
            AbstractInsnNode rightConst = findSingleUseIntConstPush(rightVal, jumpIdx, frames,
                    indexOf, consumerCounts);
            if (rightConst != null) {
                OptionalInt value = DeobInsnUtils.intConstantValue(rightConst);
                if (value.isPresent()) {
                    method.instructions.remove(leftComp.minusOnePush());
                    method.instructions.remove(leftComp.xorInsn());
                    method.instructions.set(rightConst,
                            DeobInsnUtils.pushIntInsn(~value.getAsInt()));
                    jump.setOpcode(flipBinaryCompare(jump.getOpcode()));
                    return true;
                }
            }
        }

        if (rightComp != null) {
            AbstractInsnNode leftConst = findSingleUseIntConstPush(leftVal, jumpIdx, frames,
                    indexOf, consumerCounts);
            if (leftConst != null) {
                OptionalInt value = DeobInsnUtils.intConstantValue(leftConst);
                if (value.isPresent()) {
                    method.instructions.set(leftConst,
                            DeobInsnUtils.pushIntInsn(~value.getAsInt()));
                    method.instructions.remove(rightComp.minusOnePush());
                    method.instructions.remove(rightComp.xorInsn());
                    jump.setOpcode(flipBinaryCompare(jump.getOpcode()));
                    return true;
                }
            }
        }

        return false;
    }

    private static boolean trySimplifyLongCompare(MethodNode method, JumpInsnNode jump, int jumpIdx,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> indexOf,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts) {
        Frame<SourceValue> jumpFrame = frames[jumpIdx];
        if (jumpFrame.getStackSize() < 1) {
            return false;
        }
        AbstractInsnNode prevReal = DeobInsnUtils.previousReal(jump);
        if (prevReal == null || prevReal.getOpcode() != Opcodes.LCMP
                || DeobInsnUtils.hasLabelBetween(prevReal, jump)) {
            return false;
        }
        Integer lcmpIdx = indexOf.get(prevReal);
        if (lcmpIdx == null || frames[lcmpIdx] == null) {
            return false;
        }
        Frame<SourceValue> lcmpFrame = frames[lcmpIdx];
        int stackSize = lcmpFrame.getStackSize();
        if (stackSize < 2) {
            return false;
        }
        SourceValue leftVal = lcmpFrame.getStack(stackSize - 2);
        SourceValue rightVal = lcmpFrame.getStack(stackSize - 1);

        ComplementSite leftComp = findSingleUseLongComplement(leftVal, lcmpIdx, frames, indexOf,
                consumerCounts);
        ComplementSite rightComp = findSingleUseLongComplement(rightVal, lcmpIdx, frames, indexOf,
                consumerCounts);

        if (leftComp != null && rightComp != null) {
            method.instructions.remove(leftComp.minusOnePush());
            method.instructions.remove(leftComp.xorInsn());
            method.instructions.remove(rightComp.minusOnePush());
            method.instructions.remove(rightComp.xorInsn());
            jump.setOpcode(flipZeroCompare(jump.getOpcode()));
            return true;
        }

        if (leftComp != null) {
            AbstractInsnNode rightConst = findSingleUseLongConstPush(rightVal, lcmpIdx, frames,
                    indexOf, consumerCounts);
            if (rightConst != null) {
                OptionalLong value = DeobInsnUtils.longConstantValue(rightConst);
                if (value.isPresent()) {
                    long inverted = ~value.getAsLong();
                    int flippedOp = flipZeroCompare(jump.getOpcode());
                    if (inverted == -1L && flippedOp == Opcodes.IFGT) {
                        inverted = 0L;
                        flippedOp = Opcodes.IFGE;
                    } else if (inverted == -1L && flippedOp == Opcodes.IFLE) {
                        inverted = 0L;
                        flippedOp = Opcodes.IFLT;
                    }
                    method.instructions.remove(leftComp.minusOnePush());
                    method.instructions.remove(leftComp.xorInsn());
                    method.instructions.set(rightConst, DeobInsnUtils.pushLongInsn(inverted));
                    jump.setOpcode(flippedOp);
                    return true;
                }
            }
        }

        if (rightComp != null) {
            AbstractInsnNode leftConst = findSingleUseLongConstPush(leftVal, lcmpIdx, frames,
                    indexOf, consumerCounts);
            if (leftConst != null) {
                OptionalLong value = DeobInsnUtils.longConstantValue(leftConst);
                if (value.isPresent()) {
                    long inverted = ~value.getAsLong();
                    int flippedOp = flipZeroCompare(jump.getOpcode());
                    if (inverted == -1L && flippedOp == Opcodes.IFLT) {
                        inverted = 0L;
                        flippedOp = Opcodes.IFLE;
                    } else if (inverted == -1L && flippedOp == Opcodes.IFGE) {
                        inverted = 0L;
                        flippedOp = Opcodes.IFGT;
                    }
                    method.instructions.set(leftConst, DeobInsnUtils.pushLongInsn(inverted));
                    method.instructions.remove(rightComp.minusOnePush());
                    method.instructions.remove(rightComp.xorInsn());
                    jump.setOpcode(flippedOp);
                    return true;
                }
            }
        }

        return false;
    }

    private static boolean trySimplifyZeroCompare(MethodNode method, JumpInsnNode jump, int jumpIdx,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> indexOf,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts) {
        Frame<SourceValue> frame = frames[jumpIdx];
        if (frame.getStackSize() < 1) {
            return false;
        }
        SourceValue topVal = frame.getStack(frame.getStackSize() - 1);
        ComplementSite comp = findSingleUseIntComplement(topVal, jumpIdx, frames, indexOf,
                consumerCounts);
        if (comp == null) {
            return false;
        }
        AbstractInsnNode prevReal = DeobInsnUtils.previousReal(jump);
        if (!comp.xorInsn().equals(prevReal)
                || DeobInsnUtils.hasLabelBetween(comp.xorInsn(), jump)) {
            return false;
        }

        int op = jump.getOpcode();
        return switch (op) {
            case Opcodes.IFEQ -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.set(comp.xorInsn(), new InsnNode(Opcodes.ICONST_M1));
                jump.setOpcode(Opcodes.IF_ICMPEQ);
                yield true;
            }
            case Opcodes.IFNE -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.set(comp.xorInsn(), new InsnNode(Opcodes.ICONST_M1));
                jump.setOpcode(Opcodes.IF_ICMPNE);
                yield true;
            }
            case Opcodes.IFLT -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.remove(comp.xorInsn());
                jump.setOpcode(Opcodes.IFGE);
                yield true;
            }
            case Opcodes.IFGE -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.remove(comp.xorInsn());
                jump.setOpcode(Opcodes.IFLT);
                yield true;
            }
            case Opcodes.IFLE -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.set(comp.xorInsn(), new InsnNode(Opcodes.ICONST_M1));
                jump.setOpcode(Opcodes.IF_ICMPGE);
                yield true;
            }
            case Opcodes.IFGT -> {
                method.instructions.remove(comp.minusOnePush());
                method.instructions.set(comp.xorInsn(), new InsnNode(Opcodes.ICONST_M1));
                jump.setOpcode(Opcodes.IF_ICMPLT);
                yield true;
            }
            default -> false;
        };
    }

    private static ComplementSite findSingleUseIntComplement(SourceValue value, int consumerIdx,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> indexOf,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts) {
        if (value == null || value.insns.size() != 1) {
            return null;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        if (producer.getOpcode() != Opcodes.IXOR) {
            return null;
        }
        Integer ixorIdx = indexOf.get(producer);
        if (ixorIdx == null || frames[ixorIdx] == null) {
            return null;
        }
        if (!isConsumedExclusivelyBy(producer, consumerIdx, frames, consumerCounts)) {
            return null;
        }

        Frame<SourceValue> ixorFrame = frames[ixorIdx];
        int top = ixorFrame.getStackSize();
        if (top < 2) {
            return null;
        }
        SourceValue opLeft = ixorFrame.getStack(top - 2);
        SourceValue opRight = ixorFrame.getStack(top - 1);

        AbstractInsnNode m1Right = findSingleUseIntConstPush(opRight, ixorIdx, frames, indexOf,
                consumerCounts);
        if (m1Right != null && isIntMinusOne(m1Right)) {
            return new ComplementSite(m1Right, producer);
        }

        AbstractInsnNode m1Left = findSingleUseIntConstPush(opLeft, ixorIdx, frames, indexOf,
                consumerCounts);
        if (m1Left != null && isIntMinusOne(m1Left)) {
            return new ComplementSite(m1Left, producer);
        }

        return null;
    }

    private static ComplementSite findSingleUseLongComplement(SourceValue value, int consumerIdx,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> indexOf,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts) {
        if (value == null || value.insns.size() != 1) {
            return null;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        Integer prodIdx = indexOf.get(producer);
        if (prodIdx == null || frames[prodIdx] == null) {
            return null;
        }
        if (!isConsumedExclusivelyBy(producer, consumerIdx, frames, consumerCounts)) {
            return null;
        }

        if (producer.getOpcode() == Opcodes.LXOR) {
            Frame<SourceValue> lxorFrame = frames[prodIdx];
            int top = lxorFrame.getStackSize();
            if (top < 2) {
                return null;
            }
            SourceValue opLeft = lxorFrame.getStack(top - 2);
            SourceValue opRight = lxorFrame.getStack(top - 1);

            AbstractInsnNode m1Right = findSingleUseLongConstPush(opRight, prodIdx, frames, indexOf,
                    consumerCounts);
            if (m1Right != null && isLongMinusOne(m1Right)) {
                return new ComplementSite(m1Right, producer);
            }

            AbstractInsnNode m1Left = findSingleUseLongConstPush(opLeft, prodIdx, frames, indexOf,
                    consumerCounts);
            if (m1Left != null && isLongMinusOne(m1Left)) {
                return new ComplementSite(m1Left, producer);
            }
            return null;
        }

        if (producer.getOpcode() == Opcodes.I2L) {
            Frame<SourceValue> i2lFrame = frames[prodIdx];
            if (i2lFrame.getStackSize() < 1) {
                return null;
            }
            SourceValue intInput = i2lFrame.getStack(i2lFrame.getStackSize() - 1);
            return findSingleUseIntComplement(intInput, prodIdx, frames, indexOf, consumerCounts);
        }

        return null;
    }

    private static AbstractInsnNode findSingleUseIntConstPush(SourceValue value, int consumerIdx,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> indexOf,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts) {
        if (value == null || value.insns.size() != 1) {
            return null;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        if (DeobInsnUtils.intConstantValue(producer).isEmpty()) {
            return null;
        }
        Integer prodIdx = indexOf.get(producer);
        if (prodIdx == null) {
            return null;
        }
        if (!isConsumedExclusivelyBy(producer, consumerIdx, frames, consumerCounts)) {
            return null;
        }
        return producer;
    }

    private static AbstractInsnNode findSingleUseLongConstPush(SourceValue value, int consumerIdx,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> indexOf,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts) {
        if (value == null || value.insns == null || value.insns.size() != 1) {
            return null;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        if (DeobInsnUtils.longConstantValue(producer).isEmpty()) {
            return null;
        }
        Integer prodIdx = indexOf.get(producer);
        if (prodIdx == null) {
            return null;
        }
        if (!isConsumedExclusivelyBy(producer, consumerIdx, frames, consumerCounts)) {
            return null;
        }
        return producer;
    }

    private static boolean isConsumedExclusivelyBy(AbstractInsnNode producer, int consumerIdx,
            Frame<SourceValue>[] frames,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts) {
        if (consumerCounts.getOrDefault(producer, 0) != 1) {
            return false;
        }
        boolean seenAtConsumer = false;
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
            if (occurrences == 1 && i == consumerIdx) {
                seenAtConsumer = true;
            }
        }
        return seenAtConsumer;
    }

    private static IdentityHashMap<AbstractInsnNode, Integer> countConsumers(
            List<AbstractInsnNode> insns, Frame<SourceValue>[] frames) {
        IdentityHashMap<AbstractInsnNode, Integer> counts = new IdentityHashMap<>();
        for (int i = 0; i < insns.size(); i++) {
            Frame<SourceValue> frame = i < frames.length ? frames[i] : null;
            if (frame == null) {
                continue;
            }
            AbstractInsnNode insn = insns.get(i);
            int op = insn.getOpcode();
            int stackSize = frame.getStackSize();
            if (op == Opcodes.POP2) {
                int consumed = (stackSize >= 1 && frame.getStack(stackSize - 1).getSize() == 2)
                        ? 1
                        : 2;
                addConsumers(frame, stackSize, consumed, counts, 1);
                continue;
            }
            if (op == Opcodes.DUP || op == Opcodes.DUP_X1 || op == Opcodes.DUP_X2
                    || op == Opcodes.DUP2 || op == Opcodes.DUP2_X1 || op == Opcodes.DUP2_X2
                    || op == Opcodes.SWAP) {
                int consumed = (op == Opcodes.DUP) ? 1 : Math.min(3, stackSize);
                addConsumers(frame, stackSize, consumed, counts, 2);
                continue;
            }
            int popped = poppedElements(insn);
            if (popped > 0) {
                addConsumers(frame, stackSize, popped, counts, 1);
            }
        }
        return counts;
    }

    private static void addConsumers(Frame<SourceValue> frame, int stackSize, int count,
            IdentityHashMap<AbstractInsnNode, Integer> counts, int weight) {
        for (int s = Math.max(0, stackSize - count); s < stackSize; s++) {
            SourceValue sv = frame.getStack(s);
            if (sv == null || sv.insns == null) {
                continue;
            }
            for (AbstractInsnNode prod : sv.insns) {
                counts.merge(prod, weight, Integer::sum);
            }
        }
    }

    private static int poppedElements(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op < 0) {
            return 0;
        }
        return switch (op) {
            case Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE, Opcodes.ASTORE,
                    Opcodes.POP, Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG,
                    Opcodes.I2L, Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D,
                    Opcodes.F2I, Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F,
                    Opcodes.I2B, Opcodes.I2C, Opcodes.I2S, Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT,
                    Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE, Opcodes.IFNULL, Opcodes.IFNONNULL,
                    Opcodes.TABLESWITCH, Opcodes.LOOKUPSWITCH, Opcodes.IRETURN, Opcodes.LRETURN,
                    Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN, Opcodes.ATHROW,
                    Opcodes.PUTSTATIC, Opcodes.GETFIELD, Opcodes.NEWARRAY, Opcodes.ANEWARRAY,
                    Opcodes.ARRAYLENGTH, Opcodes.CHECKCAST, Opcodes.INSTANCEOF,
                    Opcodes.MONITORENTER, Opcodes.MONITOREXIT ->
                1;
            case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD, Opcodes.AALOAD,
                    Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD, Opcodes.IADD, Opcodes.LADD,
                    Opcodes.FADD, Opcodes.DADD, Opcodes.ISUB, Opcodes.LSUB, Opcodes.FSUB,
                    Opcodes.DSUB, Opcodes.IMUL, Opcodes.LMUL, Opcodes.FMUL, Opcodes.DMUL,
                    Opcodes.IDIV, Opcodes.LDIV, Opcodes.FDIV, Opcodes.DDIV, Opcodes.IREM,
                    Opcodes.LREM, Opcodes.FREM, Opcodes.DREM, Opcodes.ISHL, Opcodes.LSHL,
                    Opcodes.ISHR, Opcodes.LSHR, Opcodes.IUSHR, Opcodes.LUSHR, Opcodes.IAND,
                    Opcodes.LAND, Opcodes.IOR, Opcodes.LOR, Opcodes.IXOR, Opcodes.LXOR,
                    Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG,
                    Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
                    Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE,
                    Opcodes.PUTFIELD ->
                2;
            case Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE,
                    Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE ->
                3;
            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKEINTERFACE ->
                Type.getArgumentTypes(((MethodInsnNode) insn).desc).length + 1;
            case Opcodes.INVOKESTATIC -> Type.getArgumentTypes(((MethodInsnNode) insn).desc).length;
            case Opcodes.INVOKEDYNAMIC ->
                Type.getArgumentTypes(((InvokeDynamicInsnNode) insn).desc).length;
            case Opcodes.MULTIANEWARRAY -> ((MultiANewArrayInsnNode) insn).dims;
            default -> 0;
        };
    }

    private static boolean isIntMinusOne(AbstractInsnNode insn) {
        OptionalInt value = DeobInsnUtils.intConstantValue(insn);
        return value.isPresent() && value.getAsInt() == -1;
    }

    private static boolean isLongMinusOne(AbstractInsnNode insn) {
        OptionalLong value = DeobInsnUtils.longConstantValue(insn);
        return value.isPresent() && value.getAsLong() == -1L;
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

    private static int flipZeroCompare(int opcode) {
        return switch (opcode) {
            case Opcodes.IFEQ -> Opcodes.IFEQ;
            case Opcodes.IFNE -> Opcodes.IFNE;
            case Opcodes.IFLT -> Opcodes.IFGT;
            case Opcodes.IFLE -> Opcodes.IFGE;
            case Opcodes.IFGT -> Opcodes.IFLT;
            case Opcodes.IFGE -> Opcodes.IFLE;
            default -> opcode;
        };
    }
}
