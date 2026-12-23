package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Reverses Jagex/ZKM expression-operand and class-member reordering obfuscations without changing
 * observable semantics or evaluation order:
 * <ol>
 * <li>Normalizes double-negation subtractions ({@code a - (-b) -> a + b}) and negative-constant
 * additions/subtractions ({@code a + (-C) -> a - C}, {@code a - (-C) -> a + C}).</li>
 * <li>Moves pure integer constants from the left-hand side to the right-hand side of commutative
 * integer operations ({@code IADD}, {@code IMUL}, {@code IAND}, {@code IOR}, {@code IXOR}) and
 * integer comparison jumps ({@code IF_ICMP*}).</li>
 * <li>Normalizes reversed loop-bound comparisons where a pure field/array-length read appears on
 * the left of an {@code ILOAD} local ({@code arr.length > i -> i < arr.length}).</li>
 * <li>Groups static fields before instance fields (preserving relative order within each group so
 * {@code <clinit>} initialization order is unchanged) and orders {@code <clinit>} and {@code
 * <init>} constructors before methods.</li>
 * </ol>
 */
public final class ExpressionOrderTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.expression-order";

    private static final int MAX_METHOD_PASSES = 6;

    /** Creates a new expression and member order normalization transformer. */
    public ExpressionOrderTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Normalizes swapped arithmetic/comparison operands, double negations, and class"
                + " member ordering.";
    }

    /** {@inheritDoc} */
    @Override
    public TransformResult transform(BytecodeModel model, TransformContext context) {
        Objects.requireNonNull(model, "model");
        int visited = 0;
        int totalSites = 0;
        List<String> modified = new ArrayList<>();

        for (Library library : model.libraries()) {
            for (ClassEntry entry : library.entries()) {
                visited++;
                ClassNode classNode = entry.classNode();
                int classHits = 0;
                for (MethodNode method : classNode.methods) {
                    if (!DeobInsnUtils.hasCode(method)) {
                        continue;
                    }
                    classHits += normalizeMethod(method);
                }
                classHits += normalizeMemberOrder(classNode);
                if (classHits > 0) {
                    totalSites += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), totalSites, modified);
    }

    private static int normalizeMethod(MethodNode method) {
        int total = 0;
        for (int pass = 0; pass < MAX_METHOD_PASSES; pass++) {
            int passHits = 0;
            passHits += normalizeCommutativeConstLhs(method);
            passHits += normalizeNegationAndNegativeConsts(method);
            passHits += normalizeComparisons(method);
            total += passHits;
            if (passHits == 0) {
                break;
            }
        }
        return total;
    }

    private static int normalizeNegationAndNegativeConsts(MethodNode method) {
        int hits = 0;
        List<AbstractInsnNode> snapshot = snapshot(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!isAttached(method, insn)) {
                continue;
            }
            int op = insn.getOpcode();
            if (op == Opcodes.ISUB || op == Opcodes.LSUB || op == Opcodes.IADD
                    || op == Opcodes.LADD) {
                AbstractInsnNode prev = DeobInsnUtils.previousReal(insn);
                int expectedNeg = (op == Opcodes.ISUB || op == Opcodes.IADD)
                        ? Opcodes.INEG
                        : Opcodes.LNEG;
                if (prev != null && prev.getOpcode() == expectedNeg
                        && !DeobInsnUtils.hasLabelBetween(prev, insn)) {
                    int replacementOp = switch (op) {
                        case Opcodes.ISUB -> Opcodes.IADD;
                        case Opcodes.LSUB -> Opcodes.LADD;
                        case Opcodes.IADD -> Opcodes.ISUB;
                        default -> Opcodes.LSUB;
                    };
                    method.instructions.remove(prev);
                    method.instructions.set(insn, new InsnNode(replacementOp));
                    hits++;
                    continue;
                }
            }
            if (op == Opcodes.IADD || op == Opcodes.ISUB) {
                AbstractInsnNode prev = DeobInsnUtils.previousReal(insn);
                if (prev != null && !DeobInsnUtils.hasLabelBetween(prev, insn)) {
                    OptionalInt valOpt = DeobInsnUtils.intConstantValue(prev);
                    if (valOpt.isPresent()) {
                        int val = valOpt.getAsInt();
                        if (val < 0 && val != Integer.MIN_VALUE) {
                            method.instructions.set(prev, DeobInsnUtils.pushIntInsn(-val));
                            method.instructions.set(insn,
                                    new InsnNode(op == Opcodes.IADD ? Opcodes.ISUB : Opcodes.IADD));
                            hits++;
                        }
                    }
                }
            }
        }
        return hits;
    }

    private static int normalizeCommutativeConstLhs(MethodNode method) {
        int hits = 0;
        List<AbstractInsnNode> snapshot = snapshot(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!isAttached(method, insn)) {
                continue;
            }
            int op = insn.getOpcode();
            if (op != Opcodes.IADD && op != Opcodes.IMUL && op != Opcodes.IAND && op != Opcodes.IOR
                    && op != Opcodes.IXOR) {
                continue;
            }
            List<AbstractInsnNode> rhs = sliceSingleValueBackwards(insn.getPrevious());
            if (rhs == null || rhs.isEmpty()) {
                continue;
            }
            if (rhs.size() == 1 && DeobInsnUtils.intConstantValue(rhs.get(0)).isPresent()) {
                continue;
            }
            AbstractInsnNode rhsFirst = rhs.get(0);
            AbstractInsnNode lhsConst = DeobInsnUtils.previousReal(rhsFirst);
            if (lhsConst == null || DeobInsnUtils.hasLabelBetween(lhsConst, rhsFirst)) {
                continue;
            }
            if (DeobInsnUtils.intConstantValue(lhsConst).isEmpty()) {
                continue;
            }
            method.instructions.remove(lhsConst);
            method.instructions.insertBefore(insn, lhsConst);
            hits++;
        }
        return hits;
    }

    private static int normalizeComparisons(MethodNode method) {
        int hits = 0;
        List<AbstractInsnNode> snapshot = snapshot(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!isAttached(method, insn) || !(insn instanceof JumpInsnNode jump)) {
                continue;
            }
            int flipped = flipIcmpOpcode(jump.getOpcode());
            if (flipped < 0) {
                continue;
            }

            List<AbstractInsnNode> rhs = sliceSingleValueBackwards(jump.getPrevious());
            if (rhs == null || rhs.isEmpty()) {
                continue;
            }
            AbstractInsnNode rhsFirst = rhs.get(0);
            AbstractInsnNode beforeRhs = DeobInsnUtils.previousReal(rhsFirst);
            if (beforeRhs == null || DeobInsnUtils.hasLabelBetween(beforeRhs, rhsFirst)) {
                continue;
            }

            if (!(rhs.size() == 1 && DeobInsnUtils.intConstantValue(rhs.get(0)).isPresent())
                    && DeobInsnUtils.intConstantValue(beforeRhs).isPresent()) {
                method.instructions.remove(beforeRhs);
                method.instructions.insertBefore(jump, beforeRhs);
                jump.setOpcode(flipped);
                hits++;
                continue;
            }

            if (rhs.size() == 1 && rhs.get(0) instanceof VarInsnNode rhsLoad
                    && rhsLoad.getOpcode() == Opcodes.ILOAD) {
                List<AbstractInsnNode> lhs = sliceSingleValueBackwards(rhsFirst.getPrevious());
                if (lhs != null && isPureHeapOrLengthBoundRead(lhs)) {
                    AbstractInsnNode lhsFirst = lhs.get(0);
                    if (!DeobInsnUtils.hasLabelBetween(lhsFirst, rhsLoad)) {
                        method.instructions.remove(rhsLoad);
                        method.instructions.insertBefore(lhsFirst, rhsLoad);
                        jump.setOpcode(flipped);
                        hits++;
                    }
                }
            }
        }
        return hits;
    }

    private static boolean isPureHeapOrLengthBoundRead(List<AbstractInsnNode> slice) {
        if (slice.isEmpty()) {
            return false;
        }
        int lastOp = slice.get(slice.size() - 1).getOpcode();
        if (lastOp != Opcodes.ARRAYLENGTH && lastOp != Opcodes.GETFIELD
                && lastOp != Opcodes.GETSTATIC) {
            return false;
        }
        for (AbstractInsnNode insn : slice) {
            int op = insn.getOpcode();
            switch (op) {
                case Opcodes.ALOAD, Opcodes.ILOAD, Opcodes.GETFIELD, Opcodes.GETSTATIC,
                        Opcodes.ARRAYLENGTH, Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                        Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                        Opcodes.BIPUSH, Opcodes.SIPUSH, Opcodes.LDC ->
                    {
                    }
                default -> {
                    return false;
                }
            }
        }
        return true;
    }

    private static int normalizeMemberOrder(ClassNode classNode) {
        int changes = 0;

        if (classNode.fields.size() > 1) {
            List<FieldNode> staticFields = new ArrayList<>();
            List<FieldNode> instanceFields = new ArrayList<>();
            for (FieldNode field : classNode.fields) {
                if ((field.access & Opcodes.ACC_STATIC) != 0) {
                    staticFields.add(field);
                } else {
                    instanceFields.add(field);
                }
            }
            List<FieldNode> orderedFields = new ArrayList<>(classNode.fields.size());
            orderedFields.addAll(staticFields);
            orderedFields.addAll(instanceFields);
            if (!orderedFields.equals(classNode.fields)) {
                classNode.fields.clear();
                classNode.fields.addAll(orderedFields);
                changes++;
            }
        }

        if (classNode.methods.size() > 1) {
            List<MethodNode> clinits = new ArrayList<>();
            List<MethodNode> ctors = new ArrayList<>();
            List<MethodNode> regularMethods = new ArrayList<>();
            for (MethodNode method : classNode.methods) {
                if ("<clinit>".equals(method.name)) {
                    clinits.add(method);
                } else if ("<init>".equals(method.name)) {
                    ctors.add(method);
                } else {
                    regularMethods.add(method);
                }
            }
            List<MethodNode> orderedMethods = new ArrayList<>(classNode.methods.size());
            orderedMethods.addAll(clinits);
            orderedMethods.addAll(ctors);
            orderedMethods.addAll(regularMethods);
            if (!orderedMethods.equals(classNode.methods)) {
                classNode.methods.clear();
                classNode.methods.addAll(orderedMethods);
                changes++;
            }
        }

        return changes;
    }

    private static List<AbstractInsnNode> sliceSingleValueBackwards(AbstractInsnNode start) {
        List<AbstractInsnNode> rev = new ArrayList<>();
        AbstractInsnNode cursor = start;
        int needed = 1;
        while (needed > 0) {
            while (cursor != null && (cursor.getType() == AbstractInsnNode.LINE
                    || cursor.getType() == AbstractInsnNode.FRAME)) {
                cursor = cursor.getPrevious();
            }
            if (cursor == null || cursor instanceof LabelNode) {
                return null;
            }
            int op = cursor.getOpcode();
            if (isUnsupportedSliceOp(op)) {
                return null;
            }
            int pops = poppedElements(cursor);
            int pushes = pushedElements(cursor);
            if (pops < 0 || pushes < 0) {
                return null;
            }
            rev.add(cursor);
            needed = needed - pushes + pops;
            cursor = cursor.getPrevious();
        }
        if (needed != 0) {
            return null;
        }
        List<AbstractInsnNode> forward = new ArrayList<>(rev.size());
        for (int i = rev.size() - 1; i >= 0; i--) {
            forward.add(rev.get(i));
        }
        return forward;
    }

    private static int flipIcmpOpcode(int op) {
        return switch (op) {
            case Opcodes.IF_ICMPEQ -> Opcodes.IF_ICMPEQ;
            case Opcodes.IF_ICMPNE -> Opcodes.IF_ICMPNE;
            case Opcodes.IF_ICMPLT -> Opcodes.IF_ICMPGT;
            case Opcodes.IF_ICMPGE -> Opcodes.IF_ICMPLE;
            case Opcodes.IF_ICMPGT -> Opcodes.IF_ICMPLT;
            case Opcodes.IF_ICMPLE -> Opcodes.IF_ICMPGE;
            default -> -1;
        };
    }

    private static boolean isUnsupportedSliceOp(int op) {
        return switch (op) {
            case Opcodes.DUP, Opcodes.DUP_X1, Opcodes.DUP_X2, Opcodes.DUP2, Opcodes.DUP2_X1,
                    Opcodes.DUP2_X2, Opcodes.SWAP, Opcodes.POP, Opcodes.POP2, Opcodes.GOTO,
                    Opcodes.JSR, Opcodes.RET, Opcodes.TABLESWITCH, Opcodes.LOOKUPSWITCH,
                    Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT,
                    Opcodes.IFLE, Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT,
                    Opcodes.IF_ICMPGE, Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ,
                    Opcodes.IF_ACMPNE, Opcodes.IFNULL, Opcodes.IFNONNULL, Opcodes.IRETURN,
                    Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN,
                    Opcodes.RETURN, Opcodes.ATHROW, Opcodes.MONITORENTER, Opcodes.MONITOREXIT,
                    Opcodes.IINC, Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE,
                    Opcodes.ASTORE, Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE,
                    Opcodes.DASTORE, Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE,
                    Opcodes.SASTORE, Opcodes.PUTFIELD, Opcodes.PUTSTATIC ->
                true;
            default -> false;
        };
    }

    private static int poppedElements(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op < 0) {
            return 0;
        }
        return switch (op) {
            case Opcodes.NOP, Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0,
                    Opcodes.ICONST_1, Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4,
                    Opcodes.ICONST_5, Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.FCONST_0,
                    Opcodes.FCONST_1, Opcodes.FCONST_2, Opcodes.DCONST_0, Opcodes.DCONST_1,
                    Opcodes.BIPUSH, Opcodes.SIPUSH, Opcodes.LDC, Opcodes.ILOAD, Opcodes.LLOAD,
                    Opcodes.FLOAD, Opcodes.DLOAD, Opcodes.ALOAD, Opcodes.GETSTATIC, Opcodes.NEW ->
                0;
            case Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG, Opcodes.I2L, Opcodes.I2F,
                    Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D, Opcodes.F2I, Opcodes.F2L,
                    Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F, Opcodes.I2B, Opcodes.I2C,
                    Opcodes.I2S, Opcodes.GETFIELD, Opcodes.NEWARRAY, Opcodes.ANEWARRAY,
                    Opcodes.ARRAYLENGTH, Opcodes.CHECKCAST, Opcodes.INSTANCEOF ->
                1;
            case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD, Opcodes.AALOAD,
                    Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD, Opcodes.IADD, Opcodes.LADD,
                    Opcodes.FADD, Opcodes.DADD, Opcodes.ISUB, Opcodes.LSUB, Opcodes.FSUB,
                    Opcodes.DSUB, Opcodes.IMUL, Opcodes.LMUL, Opcodes.FMUL, Opcodes.DMUL,
                    Opcodes.IDIV, Opcodes.LDIV, Opcodes.FDIV, Opcodes.DDIV, Opcodes.IREM,
                    Opcodes.LREM, Opcodes.FREM, Opcodes.DREM, Opcodes.ISHL, Opcodes.LSHL,
                    Opcodes.ISHR, Opcodes.LSHR, Opcodes.IUSHR, Opcodes.LUSHR, Opcodes.IAND,
                    Opcodes.LAND, Opcodes.IOR, Opcodes.LOR, Opcodes.IXOR, Opcodes.LXOR,
                    Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG ->
                2;
            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKEINTERFACE ->
                Type.getArgumentTypes(((MethodInsnNode) insn).desc).length + 1;
            case Opcodes.INVOKESTATIC -> Type.getArgumentTypes(((MethodInsnNode) insn).desc).length;
            case Opcodes.INVOKEDYNAMIC ->
                Type.getArgumentTypes(((InvokeDynamicInsnNode) insn).desc).length;
            case Opcodes.MULTIANEWARRAY -> ((MultiANewArrayInsnNode) insn).dims;
            default -> -1;
        };
    }

    private static int pushedElements(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op < 0) {
            return 0;
        }
        return switch (op) {
            case Opcodes.NOP -> 0;
            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKESTATIC,
                    Opcodes.INVOKEINTERFACE ->
                Type.getReturnType(((MethodInsnNode) insn).desc).getSort() == Type.VOID ? 0 : 1;
            case Opcodes.INVOKEDYNAMIC ->
                Type.getReturnType(((InvokeDynamicInsnNode) insn).desc).getSort() == Type.VOID
                        ? 0
                        : 1;
            default -> 1;
        };
    }

    private static List<AbstractInsnNode> snapshot(MethodNode method) {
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
