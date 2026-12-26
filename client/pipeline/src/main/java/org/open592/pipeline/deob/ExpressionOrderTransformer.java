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
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.open592.pipeline.mapping.ParameterRewriter;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Reverses Jagex/ZKM expression-operand, ternary-branch, and class-member reordering obfuscations
 * without changing observable semantics or evaluation order:
 * <ol>
 * <li>Normalizes double-negation subtractions ({@code a - (-b) -> a + b}), negative-RHS additions
 * ({@code a + (-b) -> a - b}), negative-LHS additions ({@code (-a) + b -> b - a} when operands
 * safely commute), and negative-constant additions/subtractions across {@code int}, {@code long},
 * {@code float}, and {@code double} ({@code a - -500L -> a + 500L}).</li>
 * <li>Moves pure {@code int} and {@code long} constants from the left-hand side to the right-hand
 * side of commutative operations ({@code +}, {@code *}, {@code &}, {@code |}, {@code ^}) and
 * comparisons ({@code IF_ICMP*}, {@code LCMP}, and {@code null == x -> x == null}).</li>
 * <li>Normalizes reversed loop-bound comparisons where a pure field/array-length read appears on
 * the left of an {@code ILOAD} local ({@code arr.length > i -> i < arr.length}).</li>
 * <li>Normalizes inverted boolean/equality ternaries ({@code !flag ? 0 : 1 -> flag ? 1 : 0}).</li>
 * <li>Groups static fields before instance fields (preserving relative order within each group so
 * {@code <clinit>} initialization order is unchanged) and orders {@code <clinit>} and {@code
 * <init>} constructors before methods.</li>
 * </ol>
 */
public final class ExpressionOrderTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.expression-order";

    private static final int MAX_METHOD_PASSES = 8;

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
        return "Normalizes swapped arithmetic/comparison operands, negated additions, inverted"
                + " ternaries, and class member ordering.";
    }

    /** {@inheritDoc} */
    @Override
    public TransformResult transform(BytecodeModel model, TransformContext context) {
        Objects.requireNonNull(model, "model");
        int visited = 0;
        int totalSites = 0;
        List<String> modified = new ArrayList<>();

        for (Library library : model.libraries()) {
            totalSites += ParameterRewriter.collapsePureSpillSwaps(library, modified);
            for (ClassEntry entry : library.entries()) {
                visited++;
                ClassNode classNode = entry.classNode();
                int classHits = 0;
                for (MethodNode method : classNode.methods) {
                    if (!DeobInsnUtils.hasCode(method)) {
                        continue;
                    }
                    classHits += normalizeMethod(classNode.name, method);
                }
                classHits += normalizeMemberOrder(classNode);
                if (classHits > 0) {
                    totalSites += classHits;
                    if (!modified.contains(entry.qualifiedId())) {
                        modified.add(entry.qualifiedId());
                    }
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), totalSites, modified);
    }

    private static int normalizeMethod(String ownerName, MethodNode method) {
        RedundantGotoTransformer.removeUnreferencedLabels(method);
        int total = 0;
        for (int pass = 0; pass < MAX_METHOD_PASSES; pass++) {
            int passHits = 0;
            passHits += normalizeCommutativeConstLhs(method);
            passHits += normalizeNegationAndNegativeConsts(method);
            passHits += normalizeNegatedMulInAddSub(method);
            passHits += normalizeNestedNegatedAddSub(method);
            passHits += normalizeNegatedLhsAddition(ownerName, method);
            passHits += normalizeComparisons(method);
            passHits += normalizeInvertedTernaries(method);
            total += passHits;
            if (passHits == 0) {
                break;
            }
        }
        return total;
    }

    private static int normalizeNegatedMulInAddSub(MethodNode method) {
        int hits = 0;
        List<AbstractInsnNode> snapshot = snapshot(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!DeobInsnUtils.isAttached(method, insn)) {
                continue;
            }
            int op = insn.getOpcode();
            if (op == Opcodes.IMUL || op == Opcodes.LMUL || op == Opcodes.FMUL
                    || op == Opcodes.DMUL) {
                int negOp = negOpcodeForMul(op);
                AbstractInsnNode prev = DeobInsnUtils.previousReal(insn);
                if (prev != null && prev.getOpcode() == negOp
                        && !DeobInsnUtils.hasLabelBetween(prev, insn)) {
                    List<AbstractInsnNode> rhsInner = sliceSingleValueBackwards(prev.getPrevious());
                    if (rhsInner != null && !rhsInner.isEmpty()) {
                        AbstractInsnNode lhsNeg = DeobInsnUtils.previousReal(rhsInner.get(0));
                        if (lhsNeg != null && lhsNeg.getOpcode() == negOp
                                && !DeobInsnUtils.hasLabelBetween(lhsNeg, insn)) {
                            method.instructions.remove(lhsNeg);
                            method.instructions.remove(prev);
                            hits++;
                        }
                    }
                }
                continue;
            }
            int mulOp = mulOpcodeForAddSub(op);
            if (mulOp < 0) {
                continue;
            }
            AbstractInsnNode mul = DeobInsnUtils.previousReal(insn);
            if (mul == null || mul.getOpcode() != mulOp
                    || DeobInsnUtils.hasLabelBetween(mul, insn)) {
                continue;
            }
            int negOp = negOpcodeFor(op);
            AbstractInsnNode prevMul = DeobInsnUtils.previousReal(mul);
            if (prevMul != null && prevMul.getOpcode() == negOp
                    && !DeobInsnUtils.hasLabelBetween(prevMul, insn)) {
                method.instructions.remove(prevMul);
                method.instructions.set(insn, new InsnNode(flipAddSubOpcode(op)));
                hits++;
                continue;
            }
            List<AbstractInsnNode> mulRhs = sliceSingleValueBackwards(mul.getPrevious());
            if (mulRhs != null && !mulRhs.isEmpty()) {
                AbstractInsnNode beforeRhs = DeobInsnUtils.previousReal(mulRhs.get(0));
                if (beforeRhs != null && beforeRhs.getOpcode() == negOp
                        && !DeobInsnUtils.hasLabelBetween(beforeRhs, insn)) {
                    method.instructions.remove(beforeRhs);
                    method.instructions.set(insn, new InsnNode(flipAddSubOpcode(op)));
                    hits++;
                }
            }
        }
        return hits;
    }

    private static int normalizeNestedNegatedAddSub(MethodNode method) {
        int hits = 0;
        List<AbstractInsnNode> snapshot = snapshot(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!DeobInsnUtils.isAttached(method, insn)) {
                continue;
            }
            int outerOp = insn.getOpcode();
            boolean isInt = outerOp == Opcodes.IADD || outerOp == Opcodes.ISUB;
            boolean isLong = outerOp == Opcodes.LADD || outerOp == Opcodes.LSUB;
            if (!isInt && !isLong) {
                continue;
            }
            int addOp = isInt ? Opcodes.IADD : Opcodes.LADD;
            int subOp = isInt ? Opcodes.ISUB : Opcodes.LSUB;
            int negOp = isInt ? Opcodes.INEG : Opcodes.LNEG;

            AbstractInsnNode innerOpNode = DeobInsnUtils.previousReal(insn);
            if (innerOpNode == null || DeobInsnUtils.hasLabelBetween(innerOpNode, insn)) {
                continue;
            }
            int innerOp = innerOpNode.getOpcode();
            if (innerOp != addOp && innerOp != subOp) {
                continue;
            }
            List<AbstractInsnNode> innerRhs = sliceSingleValueBackwards(innerOpNode.getPrevious());
            if (innerRhs == null || innerRhs.isEmpty()
                    || DeobInsnUtils.hasLabelBetween(innerRhs.get(0), insn)) {
                continue;
            }
            AbstractInsnNode innerLhsEnd = DeobInsnUtils.previousReal(innerRhs.get(0));
            if (innerLhsEnd == null || DeobInsnUtils.hasLabelBetween(innerLhsEnd, insn)) {
                continue;
            }

            int finalOp = outerOp == innerOp ? addOp : subOp;
            if (innerLhsEnd.getOpcode() == negOp) {
                int midOp = outerOp == subOp ? addOp : subOp;
                method.instructions.set(innerLhsEnd, new InsnNode(midOp));
                method.instructions.remove(innerOpNode);
                method.instructions.set(insn, new InsnNode(finalOp));
                hits++;
                continue;
            }
            if (isInt) {
                OptionalInt valOpt = DeobInsnUtils.intConstantValue(innerLhsEnd);
                if (valOpt.isPresent() && valOpt.getAsInt() < 0
                        && valOpt.getAsInt() != Integer.MIN_VALUE) {
                    int midOp = outerOp == subOp ? addOp : subOp;
                    AbstractInsnNode posConst = DeobInsnUtils.pushIntInsn(-valOpt.getAsInt());
                    method.instructions.set(innerLhsEnd, posConst);
                    method.instructions.insert(posConst, new InsnNode(midOp));
                    method.instructions.remove(innerOpNode);
                    method.instructions.set(insn, new InsnNode(finalOp));
                    hits++;
                    continue;
                }
            } else {
                OptionalLong valOpt = DeobInsnUtils.longConstantValue(innerLhsEnd);
                if (valOpt.isPresent() && valOpt.getAsLong() < 0L
                        && valOpt.getAsLong() != Long.MIN_VALUE) {
                    int midOp = outerOp == subOp ? addOp : subOp;
                    AbstractInsnNode posConst = DeobInsnUtils.pushLongInsn(-valOpt.getAsLong());
                    method.instructions.set(innerLhsEnd, posConst);
                    method.instructions.insert(posConst, new InsnNode(midOp));
                    method.instructions.remove(innerOpNode);
                    method.instructions.set(insn, new InsnNode(finalOp));
                    hits++;
                    continue;
                }
            }
            if ((innerLhsEnd.getOpcode() == addOp || innerLhsEnd.getOpcode() == subOp)
                    && startsWithNegatedAddSubLeaf(innerLhsEnd, addOp, subOp, negOp, isInt)) {
                method.instructions.insert(innerLhsEnd, new InsnNode(outerOp));
                method.instructions.remove(innerOpNode);
                method.instructions.set(insn, new InsnNode(finalOp));
                hits++;
            }
        }
        return hits;
    }

    private static boolean startsWithNegatedAddSubLeaf(AbstractInsnNode node, int addOp, int subOp,
            int negOp, boolean isInt) {
        AbstractInsnNode cursor = node;
        for (int depth = 0; depth < 8 && cursor != null; depth++) {
            int op = cursor.getOpcode();
            if (op == negOp) {
                return true;
            }
            if (isInt) {
                OptionalInt val = DeobInsnUtils.intConstantValue(cursor);
                if (val.isPresent()) {
                    return val.getAsInt() < 0 && val.getAsInt() != Integer.MIN_VALUE;
                }
            } else {
                OptionalLong val = DeobInsnUtils.longConstantValue(cursor);
                if (val.isPresent()) {
                    return val.getAsLong() < 0L && val.getAsLong() != Long.MIN_VALUE;
                }
            }
            if (op != addOp && op != subOp) {
                return false;
            }
            List<AbstractInsnNode> rhs = sliceSingleValueBackwards(cursor.getPrevious());
            if (rhs == null || rhs.isEmpty() || DeobInsnUtils.hasLabelBetween(rhs.get(0), cursor)) {
                return false;
            }
            cursor = DeobInsnUtils.previousReal(rhs.get(0));
        }
        return false;
    }

    private static int negOpcodeForMul(int op) {
        return switch (op) {
            case Opcodes.IMUL -> Opcodes.INEG;
            case Opcodes.LMUL -> Opcodes.LNEG;
            case Opcodes.FMUL -> Opcodes.FNEG;
            case Opcodes.DMUL -> Opcodes.DNEG;
            default -> -1;
        };
    }

    private static int mulOpcodeForAddSub(int op) {
        return switch (op) {
            case Opcodes.IADD, Opcodes.ISUB -> Opcodes.IMUL;
            case Opcodes.LADD, Opcodes.LSUB -> Opcodes.LMUL;
            case Opcodes.FADD, Opcodes.FSUB -> Opcodes.FMUL;
            case Opcodes.DADD, Opcodes.DSUB -> Opcodes.DMUL;
            default -> -1;
        };
    }

    private static int normalizeNegationAndNegativeConsts(MethodNode method) {
        int hits = 0;
        List<AbstractInsnNode> snapshot = snapshot(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!DeobInsnUtils.isAttached(method, insn)) {
                continue;
            }
            int op = insn.getOpcode();
            if (op == Opcodes.ISUB || op == Opcodes.LSUB || op == Opcodes.IADD || op == Opcodes.LADD
                    || op == Opcodes.FADD || op == Opcodes.FSUB || op == Opcodes.DADD
                    || op == Opcodes.DSUB) {
                AbstractInsnNode prev = DeobInsnUtils.previousReal(insn);
                int expectedNeg = negOpcodeFor(op);
                if (prev != null && prev.getOpcode() == expectedNeg
                        && !DeobInsnUtils.hasLabelBetween(prev, insn)) {
                    method.instructions.remove(prev);
                    method.instructions.set(insn, new InsnNode(flipAddSubOpcode(op)));
                    hits++;
                    continue;
                }
            }
            AbstractInsnNode prev = DeobInsnUtils.previousReal(insn);
            if (prev == null || DeobInsnUtils.hasLabelBetween(prev, insn)) {
                continue;
            }
            switch (op) {
                case Opcodes.IADD, Opcodes.ISUB -> {
                    OptionalInt valOpt = DeobInsnUtils.intConstantValue(prev);
                    if (valOpt.isPresent()) {
                        int val = valOpt.getAsInt();
                        if (val < 0 && val != Integer.MIN_VALUE) {
                            method.instructions.set(prev, DeobInsnUtils.pushIntInsn(-val));
                            method.instructions.set(insn, new InsnNode(flipAddSubOpcode(op)));
                            hits++;
                        }
                    }
                }
                case Opcodes.LADD, Opcodes.LSUB -> {
                    OptionalLong valOpt = DeobInsnUtils.longConstantValue(prev);
                    if (valOpt.isPresent()) {
                        long val = valOpt.getAsLong();
                        if (val < 0L && val != Long.MIN_VALUE) {
                            method.instructions.set(prev, DeobInsnUtils.pushLongInsn(-val));
                            method.instructions.set(insn, new InsnNode(flipAddSubOpcode(op)));
                            hits++;
                        }
                    }
                }
                case Opcodes.FADD, Opcodes.FSUB -> {
                    if (prev instanceof LdcInsnNode ldc && ldc.cst instanceof Float f
                            && Float.isFinite(f) && f < 0.0F) {
                        method.instructions.set(prev, pushFloatInsn(-f));
                        method.instructions.set(insn, new InsnNode(flipAddSubOpcode(op)));
                        hits++;
                    }
                }
                case Opcodes.DADD, Opcodes.DSUB -> {
                    if (prev instanceof LdcInsnNode ldc && ldc.cst instanceof Double d
                            && Double.isFinite(d) && d < 0.0D) {
                        method.instructions.set(prev, pushDoubleInsn(-d));
                        method.instructions.set(insn, new InsnNode(flipAddSubOpcode(op)));
                        hits++;
                    }
                }
                default -> {
                }
            }
        }
        return hits;
    }

    private static int normalizeNegatedLhsAddition(String ownerName, MethodNode method) {
        int hits = 0;
        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
        List<AbstractInsnNode> snapshot = snapshot(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!DeobInsnUtils.isAttached(method, insn)) {
                continue;
            }
            int op = insn.getOpcode();
            if (op != Opcodes.IADD && op != Opcodes.LADD && op != Opcodes.FADD
                    && op != Opcodes.DADD) {
                continue;
            }
            List<AbstractInsnNode> rhs = sliceSingleValueBackwards(insn.getPrevious());
            if (rhs == null || rhs.isEmpty()) {
                continue;
            }
            int expectedNeg = negOpcodeFor(op);
            if (rhs.get(rhs.size() - 1).getOpcode() == expectedNeg) {
                continue;
            }
            AbstractInsnNode rhsFirst = rhs.get(0);
            AbstractInsnNode negInsn = DeobInsnUtils.previousReal(rhsFirst);
            if (negInsn == null || negInsn.getOpcode() != expectedNeg
                    || DeobInsnUtils.hasLabelBetween(negInsn, rhsFirst)) {
                continue;
            }
            List<AbstractInsnNode> lhsInner = sliceSingleValueBackwards(negInsn.getPrevious());
            if (lhsInner == null || lhsInner.isEmpty()) {
                continue;
            }
            AbstractInsnNode lhsFirst = lhsInner.get(0);
            if (DeobInsnUtils.hasLabelBetween(lhsFirst, insn)) {
                continue;
            }
            boolean rhsStrictlyPure = isStrictlyPureSlice(rhs);
            boolean lhsNonThrowingAndRhsReadOnly = isNonThrowingReadOnlySlice(ownerName, lhsInner,
                    isStatic) && isPureReadOnlySlice(rhs);
            if (!rhsStrictlyPure && !lhsNonThrowingAndRhsReadOnly) {
                continue;
            }
            for (AbstractInsnNode node : rhs) {
                method.instructions.remove(node);
            }
            for (AbstractInsnNode node : rhs) {
                method.instructions.insertBefore(lhsFirst, node);
            }
            method.instructions.remove(negInsn);
            method.instructions.set(insn, new InsnNode(flipAddSubOpcode(op)));
            hits++;
        }
        return hits;
    }

    private static int normalizeCommutativeConstLhs(MethodNode method) {
        int hits = 0;
        List<AbstractInsnNode> snapshot = snapshot(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!DeobInsnUtils.isAttached(method, insn)) {
                continue;
            }
            int op = insn.getOpcode();
            boolean isIntComm = op == Opcodes.IADD || op == Opcodes.IMUL || op == Opcodes.IAND
                    || op == Opcodes.IOR || op == Opcodes.IXOR;
            boolean isLongComm = op == Opcodes.LADD || op == Opcodes.LMUL || op == Opcodes.LAND
                    || op == Opcodes.LOR || op == Opcodes.LXOR;
            if (!isIntComm && !isLongComm) {
                continue;
            }
            List<AbstractInsnNode> rhs = sliceSingleValueBackwards(insn.getPrevious());
            if (rhs == null || rhs.isEmpty()) {
                continue;
            }
            if (rhs.size() == 1 && (isIntComm
                    ? DeobInsnUtils.intConstantValue(rhs.get(0)).isPresent()
                    : DeobInsnUtils.longConstantValue(rhs.get(0)).isPresent())) {
                continue;
            }
            AbstractInsnNode rhsFirst = rhs.get(0);
            AbstractInsnNode lhsConst = DeobInsnUtils.previousReal(rhsFirst);
            if (lhsConst == null || DeobInsnUtils.hasLabelBetween(lhsConst, rhsFirst)) {
                continue;
            }
            boolean hasConst = isIntComm
                    ? DeobInsnUtils.intConstantValue(lhsConst).isPresent()
                    : DeobInsnUtils.longConstantValue(lhsConst).isPresent();
            if (!hasConst) {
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
            if (!DeobInsnUtils.isAttached(method, insn) || !(insn instanceof JumpInsnNode jump)) {
                continue;
            }
            int op = jump.getOpcode();

            if (op == Opcodes.IF_ACMPEQ || op == Opcodes.IF_ACMPNE) {
                List<AbstractInsnNode> rhs = sliceSingleValueBackwards(jump.getPrevious());
                if (rhs != null && !rhs.isEmpty()) {
                    AbstractInsnNode rhsFirst = rhs.get(0);
                    AbstractInsnNode beforeRhs = DeobInsnUtils.previousReal(rhsFirst);
                    if (beforeRhs != null && beforeRhs.getOpcode() == Opcodes.ACONST_NULL
                            && !DeobInsnUtils.hasLabelBetween(beforeRhs, jump)) {
                        method.instructions.remove(beforeRhs);
                        jump.setOpcode(
                                op == Opcodes.IF_ACMPEQ ? Opcodes.IFNULL : Opcodes.IFNONNULL);
                        hits++;
                        continue;
                    }
                }
            }

            int flippedZero = flipZeroOpcode(op);
            if (flippedZero >= 0) {
                AbstractInsnNode prev = DeobInsnUtils.previousReal(jump);
                if (prev != null && prev.getOpcode() == Opcodes.LCMP
                        && !DeobInsnUtils.hasLabelBetween(prev, jump)) {
                    List<AbstractInsnNode> rhs = sliceSingleValueBackwards(prev.getPrevious());
                    if (rhs != null && !rhs.isEmpty() && !(rhs.size() == 1
                            && DeobInsnUtils.longConstantValue(rhs.get(0)).isPresent())) {
                        AbstractInsnNode rhsFirst = rhs.get(0);
                        AbstractInsnNode beforeRhs = DeobInsnUtils.previousReal(rhsFirst);
                        if (beforeRhs != null
                                && DeobInsnUtils.longConstantValue(beforeRhs).isPresent()
                                && !DeobInsnUtils.hasLabelBetween(beforeRhs, prev)) {
                            method.instructions.remove(beforeRhs);
                            method.instructions.insertBefore(prev, beforeRhs);
                            jump.setOpcode(flippedZero);
                            hits++;
                            continue;
                        }
                    }
                }
            }

            int flipped = flipIcmpOpcode(op);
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

    private static int normalizeInvertedTernaries(MethodNode method) {
        IdentityHashMap<LabelNode, Integer> labelRefs = countLabelReferences(method);
        int hits = 0;
        List<AbstractInsnNode> snapshot = snapshot(method);
        for (AbstractInsnNode insn : snapshot) {
            if (!DeobInsnUtils.isAttached(method, insn) || !(insn instanceof JumpInsnNode jump)) {
                continue;
            }
            int op = jump.getOpcode();
            if (op != Opcodes.IFNE && op != Opcodes.IF_ICMPNE) {
                continue;
            }
            LabelNode targetLabel = jump.label;
            if (labelRefs.getOrDefault(targetLabel, 0) != 1) {
                continue;
            }
            AbstractInsnNode constA = DeobInsnUtils.nextReal(jump);
            if (constA == null || hasReferencedLabelBetween(jump, constA, labelRefs)) {
                continue;
            }
            OptionalInt valA = DeobInsnUtils.intConstantValue(constA);
            if (valA.isEmpty() || valA.getAsInt() != 0) {
                continue;
            }
            AbstractInsnNode afterConstA = DeobInsnUtils.nextReal(constA);
            AbstractInsnNode endTarget;
            if (afterConstA instanceof JumpInsnNode gotoInsn && gotoInsn.getOpcode() == Opcodes.GOTO
                    && !hasReferencedLabelBetween(constA, gotoInsn, labelRefs)) {
                endTarget = DeobInsnUtils.nextReal(gotoInsn.label);
            } else {
                endTarget = afterConstA;
            }
            if (endTarget == null) {
                continue;
            }
            AbstractInsnNode constB = DeobInsnUtils.nextReal(targetLabel);
            if (constB == null) {
                continue;
            }
            OptionalInt valB = DeobInsnUtils.intConstantValue(constB);
            if (valB.isEmpty() || valB.getAsInt() == 0) {
                continue;
            }
            if (op == Opcodes.IF_ICMPNE && valB.getAsInt() != 1) {
                continue;
            }
            AbstractInsnNode afterConstB = DeobInsnUtils.nextReal(constB);
            if (afterConstB instanceof JumpInsnNode bGoto && bGoto.getOpcode() == Opcodes.GOTO
                    && !hasReferencedLabelBetween(constB, bGoto, labelRefs)) {
                afterConstB = DeobInsnUtils.nextReal(bGoto.label);
            }
            if (afterConstB == null || !afterConstB.equals(endTarget)) {
                continue;
            }

            jump.setOpcode(op == Opcodes.IFNE ? Opcodes.IFEQ : Opcodes.IF_ICMPEQ);
            method.instructions.set(constA, DeobInsnUtils.pushIntInsn(valB.getAsInt()));
            method.instructions.set(constB, DeobInsnUtils.pushIntInsn(valA.getAsInt()));
            hits++;
        }
        return hits;
    }

    private static IdentityHashMap<LabelNode, Integer> countLabelReferences(MethodNode method) {
        IdentityHashMap<LabelNode, Integer> counts = new IdentityHashMap<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof JumpInsnNode jump) {
                counts.merge(jump.label, 1, Integer::sum);
            } else if (insn instanceof TableSwitchInsnNode ts) {
                counts.merge(ts.dflt, 1, Integer::sum);
                for (LabelNode label : ts.labels) {
                    counts.merge(label, 1, Integer::sum);
                }
            } else if (insn instanceof LookupSwitchInsnNode ls) {
                counts.merge(ls.dflt, 1, Integer::sum);
                for (LabelNode label : ls.labels) {
                    counts.merge(label, 1, Integer::sum);
                }
            }
        }
        for (TryCatchBlockNode tc : method.tryCatchBlocks) {
            counts.merge(tc.start, 1, Integer::sum);
            counts.merge(tc.end, 1, Integer::sum);
            counts.merge(tc.handler, 1, Integer::sum);
        }
        return counts;
    }

    private static boolean hasReferencedLabelBetween(AbstractInsnNode first,
            AbstractInsnNode second, IdentityHashMap<LabelNode, Integer> labelRefs) {
        for (AbstractInsnNode cursor = first.getNext(); cursor != null
                && !cursor.equals(second); cursor = cursor.getNext()) {
            if (cursor instanceof LabelNode label && labelRefs.getOrDefault(label, 0) > 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean isStrictlyPureSlice(List<AbstractInsnNode> slice) {
        for (AbstractInsnNode insn : slice) {
            int op = insn.getOpcode();
            switch (op) {
                case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                        Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5, Opcodes.LCONST_0,
                        Opcodes.LCONST_1, Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2,
                        Opcodes.DCONST_0, Opcodes.DCONST_1, Opcodes.BIPUSH, Opcodes.SIPUSH,
                        Opcodes.LDC, Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD,
                        Opcodes.ALOAD, Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG,
                        Opcodes.I2L, Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F,
                        Opcodes.L2D, Opcodes.F2I, Opcodes.F2L, Opcodes.F2D, Opcodes.D2I,
                        Opcodes.D2L, Opcodes.D2F, Opcodes.I2B, Opcodes.I2C, Opcodes.I2S,
                        Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.ISHL, Opcodes.ISHR,
                        Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR, Opcodes.LADD,
                        Opcodes.LSUB, Opcodes.LMUL, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR,
                        Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR, Opcodes.FADD, Opcodes.FSUB,
                        Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM, Opcodes.DADD, Opcodes.DSUB,
                        Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM ->
                    {
                    }
                default -> {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isNonThrowingReadOnlySlice(String ownerName,
            List<AbstractInsnNode> slice, boolean isStatic) {
        for (int i = 0; i < slice.size(); i++) {
            AbstractInsnNode insn = slice.get(i);
            if (isStrictlyPureInsn(insn.getOpcode())) {
                continue;
            }
            if (!isStatic && insn.getOpcode() == Opcodes.GETFIELD && i > 0
                    && slice.get(i - 1) instanceof VarInsnNode load
                    && load.getOpcode() == Opcodes.ALOAD && load.var == 0) {
                continue;
            }
            if (insn.getOpcode() == Opcodes.GETSTATIC && insn instanceof FieldInsnNode fi
                    && ownerName.equals(fi.owner)) {
                continue;
            }
            if ((insn.getOpcode() == Opcodes.IDIV || insn.getOpcode() == Opcodes.IREM) && i > 0) {
                OptionalInt divisor = DeobInsnUtils.intConstantValue(slice.get(i - 1));
                if (divisor.isPresent() && divisor.getAsInt() != 0) {
                    continue;
                }
            }
            return false;
        }
        return true;
    }

    private static boolean isPureReadOnlySlice(List<AbstractInsnNode> slice) {
        for (AbstractInsnNode insn : slice) {
            int op = insn.getOpcode();
            if (isStrictlyPureInsn(op) || op == Opcodes.GETFIELD || op == Opcodes.GETSTATIC
                    || op == Opcodes.ARRAYLENGTH || op == Opcodes.IALOAD || op == Opcodes.LALOAD
                    || op == Opcodes.FALOAD || op == Opcodes.DALOAD || op == Opcodes.AALOAD
                    || op == Opcodes.BALOAD || op == Opcodes.CALOAD || op == Opcodes.SALOAD
                    || op == Opcodes.IDIV || op == Opcodes.IREM || op == Opcodes.LDIV
                    || op == Opcodes.LREM) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean isStrictlyPureInsn(int op) {
        return switch (op) {
            case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                    Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5, Opcodes.LCONST_0,
                    Opcodes.LCONST_1, Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2,
                    Opcodes.DCONST_0, Opcodes.DCONST_1, Opcodes.BIPUSH, Opcodes.SIPUSH, Opcodes.LDC,
                    Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD, Opcodes.ALOAD,
                    Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG, Opcodes.I2L,
                    Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D, Opcodes.F2I,
                    Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F, Opcodes.I2B,
                    Opcodes.I2C, Opcodes.I2S, Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL,
                    Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR,
                    Opcodes.IXOR, Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LSHL,
                    Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR,
                    Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM,
                    Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM ->
                true;
            default -> false;
        };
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

    private static int negOpcodeFor(int op) {
        return switch (op) {
            case Opcodes.IADD, Opcodes.ISUB -> Opcodes.INEG;
            case Opcodes.LADD, Opcodes.LSUB -> Opcodes.LNEG;
            case Opcodes.FADD, Opcodes.FSUB -> Opcodes.FNEG;
            default -> Opcodes.DNEG;
        };
    }

    private static int flipAddSubOpcode(int op) {
        return switch (op) {
            case Opcodes.IADD -> Opcodes.ISUB;
            case Opcodes.ISUB -> Opcodes.IADD;
            case Opcodes.LADD -> Opcodes.LSUB;
            case Opcodes.LSUB -> Opcodes.LADD;
            case Opcodes.FADD -> Opcodes.FSUB;
            case Opcodes.FSUB -> Opcodes.FADD;
            case Opcodes.DADD -> Opcodes.DSUB;
            default -> Opcodes.DADD;
        };
    }

    private static AbstractInsnNode pushFloatInsn(float value) {
        if (Float.floatToRawIntBits(value) == Float.floatToRawIntBits(0.0F)) {
            return new InsnNode(Opcodes.FCONST_0);
        }
        if (value == 1.0F) {
            return new InsnNode(Opcodes.FCONST_1);
        }
        if (value == 2.0F) {
            return new InsnNode(Opcodes.FCONST_2);
        }
        return new LdcInsnNode(value);
    }

    private static AbstractInsnNode pushDoubleInsn(double value) {
        if (Double.doubleToRawLongBits(value) == Double.doubleToRawLongBits(0.0D)) {
            return new InsnNode(Opcodes.DCONST_0);
        }
        if (value == 1.0D) {
            return new InsnNode(Opcodes.DCONST_1);
        }
        return new LdcInsnNode(value);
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

    private static int flipZeroOpcode(int op) {
        return switch (op) {
            case Opcodes.IFEQ -> Opcodes.IFEQ;
            case Opcodes.IFNE -> Opcodes.IFNE;
            case Opcodes.IFLT -> Opcodes.IFGT;
            case Opcodes.IFGE -> Opcodes.IFLE;
            case Opcodes.IFGT -> Opcodes.IFLT;
            case Opcodes.IFLE -> Opcodes.IFGE;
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
}
