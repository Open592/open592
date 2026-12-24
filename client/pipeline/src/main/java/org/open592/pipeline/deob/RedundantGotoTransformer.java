package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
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
 * Eliminates trivial fallthrough {@code GOTO} instructions, degenerate conditional jumps whose
 * branch target is the immediately following real instruction (such as empty {@code if (...) {}}
 * guards left after counter or obstructor removal), and dead {@code POP}/{@code POP2} instructions
 * discarding strictly pure same-block expressions.
 */
public final class RedundantGotoTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.redundant-goto";

    /** Creates a new redundant-jump and dead-pop elimination transformer. */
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
        return "Removes trivial fallthrough GOTOs, degenerate conditional jumps to the next"
                + " instruction, and dead pure POP/POP2 expressions.";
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
                    classHits += cleanMethod(entry.internalName(), method);
                }
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    static int cleanMethod(String ownerInternalName, MethodNode method) {
        int removed = 0;
        boolean changed;
        do {
            changed = false;
            removeUnreferencedLabels(method);
            int gotos = removeFallthroughGotos(method);
            if (gotos > 0) {
                removed += gotos;
                changed = true;
            }
            int degenerateAndPops = removeDegenerateJumpsAndPurePops(ownerInternalName, method);
            if (degenerateAndPops > 0) {
                removed += degenerateAndPops;
                changed = true;
            }
        } while (changed);
        if (removed > 0) {
            method.tryCatchBlocks.removeIf(DeobInsnUtils::isTryCatchBodyEmpty);
        }
        removeUnreferencedLabels(method);
        return removed;
    }

    static void removeUnreferencedLabels(MethodNode method) {
        Set<LabelNode> referenced = Collections.newSetFromMap(new IdentityHashMap<>());
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof JumpInsnNode jump) {
                referenced.add(jump.label);
            } else if (insn instanceof TableSwitchInsnNode ts) {
                referenced.add(ts.dflt);
                referenced.addAll(ts.labels);
            } else if (insn instanceof LookupSwitchInsnNode ls) {
                referenced.add(ls.dflt);
                referenced.addAll(ls.labels);
            } else if (insn instanceof LineNumberNode ln) {
                referenced.add(ln.start);
            }
        }
        for (TryCatchBlockNode tc : method.tryCatchBlocks) {
            referenced.add(tc.start);
            referenced.add(tc.end);
            referenced.add(tc.handler);
        }
        if (method.localVariables != null) {
            for (LocalVariableNode lv : method.localVariables) {
                referenced.add(lv.start);
                referenced.add(lv.end);
            }
        }
        List<LabelNode> deadLabels = new ArrayList<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof LabelNode label && !referenced.contains(label)) {
                deadLabels.add(label);
            }
        }
        for (LabelNode label : deadLabels) {
            method.instructions.remove(label);
        }
    }

    private static int removeFallthroughGotos(MethodNode method) {
        int removed = 0;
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
        }
        return removed;
    }

    private static int removeDegenerateJumpsAndPurePops(String ownerInternalName,
            MethodNode method) {
        boolean hasCandidate = false;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            int op = insn.getOpcode();
            if (op == Opcodes.POP || op == Opcodes.POP2) {
                hasCandidate = true;
                break;
            }
            if (insn instanceof JumpInsnNode jump && DeobInsnUtils.isConditionalJump(op)) {
                AbstractInsnNode nextReal = DeobInsnUtils.nextReal(jump);
                AbstractInsnNode targetReal = DeobInsnUtils.nextReal(jump.label);
                if (nextReal != null && nextReal.equals(targetReal)) {
                    hasCandidate = true;
                    break;
                }
            }
        }
        if (!hasCandidate) {
            return 0;
        }

        Frame<SourceValue>[] frames;
        try {
            frames = DeobInsnUtils.analyzeSources(ownerInternalName, method);
        } catch (AnalyzerException ignored) {
            return 0;
        }

        AbstractInsnNode[] insns = method.instructions.toArray();
        IdentityHashMap<AbstractInsnNode, Integer> indexOf = new IdentityHashMap<>(insns.length);
        for (int i = 0; i < insns.length; i++) {
            indexOf.put(insns[i], i);
        }
        IdentityHashMap<AbstractInsnNode, Integer> consumers = countConsumers(insns, frames);

        for (int i = 0; i < insns.length; i++) {
            AbstractInsnNode insn = insns[i];
            if (!DeobInsnUtils.isAttached(method, insn) || i >= frames.length
                    || frames[i] == null) {
                continue;
            }
            int op = insn.getOpcode();
            Frame<SourceValue> frame = frames[i];
            int stackSize = frame.getStackSize();

            if (insn instanceof JumpInsnNode jump && DeobInsnUtils.isConditionalJump(op)) {
                AbstractInsnNode nextReal = DeobInsnUtils.nextReal(jump);
                AbstractInsnNode targetReal = DeobInsnUtils.nextReal(jump.label);
                if (nextReal == null || !nextReal.equals(targetReal)) {
                    continue;
                }
                int operands = isBinaryConditionalJump(op) ? 2 : 1;
                if (stackSize < operands) {
                    continue;
                }
                Set<AbstractInsnNode> toRemove = newIdentitySet();
                boolean allPure = true;
                for (int k = 0; k < operands; k++) {
                    SourceValue sv = frame.getStack(stackSize - operands + k);
                    if (!collectPureTreeSameBlock(sv, jump, insns, frames, indexOf, consumers,
                            toRemove)) {
                        allPure = false;
                        break;
                    }
                }
                if (allPure) {
                    for (AbstractInsnNode dead : toRemove) {
                        method.instructions.remove(dead);
                    }
                    method.instructions.remove(jump);
                } else {
                    for (int k = 0; k < operands; k++) {
                        method.instructions.insertBefore(jump, new InsnNode(Opcodes.POP));
                    }
                    method.instructions.remove(jump);
                }
                return 1;
            }

            if (op == Opcodes.POP && stackSize >= 1) {
                SourceValue sv = frame.getStack(stackSize - 1);
                Set<AbstractInsnNode> toRemove = newIdentitySet();
                if (collectPureTreeSameBlock(sv, insn, insns, frames, indexOf, consumers,
                        toRemove)) {
                    for (AbstractInsnNode dead : toRemove) {
                        method.instructions.remove(dead);
                    }
                    method.instructions.remove(insn);
                    return 1;
                }
            } else if (op == Opcodes.POP2 && stackSize >= 1) {
                SourceValue top = frame.getStack(stackSize - 1);
                Set<AbstractInsnNode> toRemove = newIdentitySet();
                if (top.getSize() == 2) {
                    if (collectPureTreeSameBlock(top, insn, insns, frames, indexOf, consumers,
                            toRemove)) {
                        for (AbstractInsnNode dead : toRemove) {
                            method.instructions.remove(dead);
                        }
                        method.instructions.remove(insn);
                        return 1;
                    }
                } else if (stackSize >= 2) {
                    SourceValue second = frame.getStack(stackSize - 2);
                    if (collectPureTreeSameBlock(second, insn, insns, frames, indexOf, consumers,
                            toRemove)
                            && collectPureTreeSameBlock(top, insn, insns, frames, indexOf,
                                    consumers, toRemove)) {
                        for (AbstractInsnNode dead : toRemove) {
                            method.instructions.remove(dead);
                        }
                        method.instructions.remove(insn);
                        return 1;
                    }
                }
            }
        }
        return 0;
    }

    private static boolean collectPureTreeSameBlock(SourceValue value, AbstractInsnNode consumer,
            AbstractInsnNode[] insns, Frame<SourceValue>[] frames,
            IdentityHashMap<AbstractInsnNode, Integer> indexOf,
            IdentityHashMap<AbstractInsnNode, Integer> consumers, Set<AbstractInsnNode> collected) {
        if (value == null || value.insns == null || value.insns.size() != 1) {
            return false;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        if (collected.contains(producer)) {
            return false;
        }
        if (consumers.getOrDefault(producer, 0) != 1) {
            return false;
        }
        int inputs = strictlyPureInputCount(producer.getOpcode());
        if (inputs < 0) {
            return false;
        }
        Integer prodIdx = indexOf.get(producer);
        Integer consIdx = indexOf.get(consumer);
        if (prodIdx == null || consIdx == null || prodIdx >= frames.length
                || frames[prodIdx] == null) {
            return false;
        }
        if (!isExclusivelyOnStack(producer, consIdx, frames)) {
            return false;
        }
        Frame<SourceValue> prodFrame = frames[prodIdx];
        if (prodFrame.getStackSize() < inputs) {
            return false;
        }
        collected.add(producer);
        for (int k = 0; k < inputs; k++) {
            SourceValue sub = prodFrame.getStack(prodFrame.getStackSize() - inputs + k);
            if (!collectPureTreeSameBlock(sub, producer, insns, frames, indexOf, consumers,
                    collected)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isExclusivelyOnStack(AbstractInsnNode producer, int consumerIdx,
            Frame<SourceValue>[] frames) {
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

    private static int strictlyPureInputCount(int op) {
        return switch (op) {
            case Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                    Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                    Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.FCONST_0, Opcodes.FCONST_1,
                    Opcodes.FCONST_2, Opcodes.DCONST_0, Opcodes.DCONST_1, Opcodes.BIPUSH,
                    Opcodes.SIPUSH, Opcodes.LDC, Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD,
                    Opcodes.DLOAD, Opcodes.ALOAD ->
                0;
            case Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG, Opcodes.I2L, Opcodes.I2F,
                    Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D, Opcodes.F2I, Opcodes.F2L,
                    Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F, Opcodes.I2B, Opcodes.I2C,
                    Opcodes.I2S ->
                1;
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.ISHL, Opcodes.ISHR,
                    Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR, Opcodes.LADD,
                    Opcodes.LSUB, Opcodes.LMUL, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR,
                    Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR, Opcodes.FADD, Opcodes.FSUB,
                    Opcodes.FMUL, Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.LCMP,
                    Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG ->
                2;
            default -> -1;
        };
    }

    private static boolean isBinaryConditionalJump(int op) {
        return switch (op) {
            case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
                    Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE ->
                true;
            default -> false;
        };
    }

    private static IdentityHashMap<AbstractInsnNode, Integer> countConsumers(
            AbstractInsnNode[] insns, Frame<SourceValue>[] frames) {
        IdentityHashMap<AbstractInsnNode, Integer> counts = new IdentityHashMap<>();
        for (int i = 0; i < insns.length; i++) {
            Frame<SourceValue> frame = i < frames.length ? frames[i] : null;
            if (frame == null) {
                continue;
            }
            int op = insns[i].getOpcode();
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
            int popped = poppedElements(insns[i]);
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

    private static Set<AbstractInsnNode> newIdentitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
