package org.open592.pipeline.deob;

import java.util.OptionalInt;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;

final class DeobInsnUtils {

    private DeobInsnUtils() {
    }

    static boolean hasCode(MethodNode method) {
        return (method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0
                && method.instructions.size() > 0;
    }

    static boolean isMetadata(AbstractInsnNode insn) {
        int type = insn.getType();
        return type == AbstractInsnNode.LABEL || type == AbstractInsnNode.LINE
                || type == AbstractInsnNode.FRAME;
    }

    static AbstractInsnNode nextReal(AbstractInsnNode insn) {
        if (insn == null) {
            return null;
        }
        AbstractInsnNode cursor = insn.getNext();
        while (cursor != null && isMetadata(cursor)) {
            cursor = cursor.getNext();
        }
        return cursor;
    }

    static AbstractInsnNode previousReal(AbstractInsnNode insn) {
        if (insn == null) {
            return null;
        }
        AbstractInsnNode cursor = insn.getPrevious();
        while (cursor != null && isMetadata(cursor)) {
            cursor = cursor.getPrevious();
        }
        return cursor;
    }

    static AbstractInsnNode firstReal(MethodNode method) {
        AbstractInsnNode cursor = method.instructions.getFirst();
        while (cursor != null && isMetadata(cursor)) {
            cursor = cursor.getNext();
        }
        return cursor;
    }

    static boolean hasLabelBetween(AbstractInsnNode first, AbstractInsnNode second) {
        for (AbstractInsnNode cursor = first.getNext(); cursor != null
                && !cursor.equals(second); cursor = cursor.getNext()) {
            if (cursor instanceof LabelNode) {
                return true;
            }
        }
        return false;
    }

    static boolean isTryCatchBodyEmpty(TryCatchBlockNode block) {
        AbstractInsnNode cursor = block.start;
        while (cursor != null && !cursor.equals(block.end)) {
            if (!isMetadata(cursor)) {
                return false;
            }
            cursor = cursor.getNext();
        }
        return true;
    }

    static OptionalInt intConstantValue(AbstractInsnNode insn) {
        if (insn == null) {
            return OptionalInt.empty();
        }
        int opcode = insn.getOpcode();
        return switch (opcode) {
            case Opcodes.ICONST_M1 -> OptionalInt.of(-1);
            case Opcodes.ICONST_0 -> OptionalInt.of(0);
            case Opcodes.ICONST_1 -> OptionalInt.of(1);
            case Opcodes.ICONST_2 -> OptionalInt.of(2);
            case Opcodes.ICONST_3 -> OptionalInt.of(3);
            case Opcodes.ICONST_4 -> OptionalInt.of(4);
            case Opcodes.ICONST_5 -> OptionalInt.of(5);
            case Opcodes.BIPUSH, Opcodes.SIPUSH -> OptionalInt.of(((IntInsnNode) insn).operand);
            case Opcodes.LDC -> {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer value) {
                    yield OptionalInt.of(value);
                }
                yield OptionalInt.empty();
            }
            default -> OptionalInt.empty();
        };
    }

    static AbstractInsnNode pushIntInsn(int value) {
        return switch (value) {
            case -1 -> new InsnNode(Opcodes.ICONST_M1);
            case 0 -> new InsnNode(Opcodes.ICONST_0);
            case 1 -> new InsnNode(Opcodes.ICONST_1);
            case 2 -> new InsnNode(Opcodes.ICONST_2);
            case 3 -> new InsnNode(Opcodes.ICONST_3);
            case 4 -> new InsnNode(Opcodes.ICONST_4);
            case 5 -> new InsnNode(Opcodes.ICONST_5);
            default -> {
                if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
                    yield new IntInsnNode(Opcodes.BIPUSH, value);
                }
                if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
                    yield new IntInsnNode(Opcodes.SIPUSH, value);
                }
                yield new LdcInsnNode(value);
            }
        };
    }

    static boolean isUnconditionalTerminator(int opcode) {
        return switch (opcode) {
            case Opcodes.GOTO, Opcodes.TABLESWITCH, Opcodes.LOOKUPSWITCH, Opcodes.IRETURN,
                    Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN,
                    Opcodes.RETURN, Opcodes.ATHROW ->
                true;
            default -> false;
        };
    }

    static boolean isConditionalJump(int opcode) {
        return switch (opcode) {
            case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
                    Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
                    Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE,
                    Opcodes.IFNULL, Opcodes.IFNONNULL ->
                true;
            default -> false;
        };
    }
}
