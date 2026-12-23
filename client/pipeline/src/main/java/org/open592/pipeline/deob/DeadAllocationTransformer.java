package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Eliminates discarded allocations of provably side-effect-free constructors (such as orphaned
 * {@code new LocalizedText(...)} statements left in {@code <clinit>} after obfuscator dead-field
 * removal) and drops {@code <clinit>} methods that become empty.
 */
public final class DeadAllocationTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.dead-allocation";

    private record CtorKey(String owner, String desc) {
    }

    private final NativeAbiGuard abiGuard = new NativeAbiGuard();

    /** Creates a new discarded-allocation cleaner. */
    public DeadAllocationTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Removes discarded allocations of provably side-effect-free constructors and empty"
                + " static initializers.";
    }

    /** {@inheritDoc} */
    @Override
    public TransformResult transform(BytecodeModel model, TransformContext context) {
        Objects.requireNonNull(model, "model");
        int visited = 0;
        int totalSites = 0;
        List<String> modified = new ArrayList<>();

        for (Library library : model.libraries()) {
            visited += library.size();
            totalSites += transformLibrary(library, modified);
        }

        return new TransformResult(ID, visited, modified.size(), totalSites, modified);
    }

    private int transformLibrary(Library library, List<String> modifiedClasses) {
        Map<CtorKey, Boolean> purityCache = new HashMap<>();
        int sitesPatched = 0;
        Set<String> modified = new LinkedHashSet<>();

        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            int classHits = 0;
            Iterator<MethodNode> iterator = classNode.methods.iterator();
            while (iterator.hasNext()) {
                MethodNode method = iterator.next();
                if (!DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                int removed = removeDeadAllocations(library, method, purityCache);
                if (removed > 0) {
                    classHits += removed;
                    if ("<clinit>".equals(method.name) && "()V".equals(method.desc)
                            && isEmptyClinit(method)) {
                        iterator.remove();
                    }
                }
            }
            if (classHits > 0) {
                sitesPatched += classHits;
                modified.add(entry.qualifiedId());
            }
        }

        modifiedClasses.addAll(modified);
        return sitesPatched;
    }

    private int removeDeadAllocations(Library library, MethodNode method,
            Map<CtorKey, Boolean> purityCache) {
        int removedCount = 0;
        AbstractInsnNode cursor = DeobInsnUtils.firstReal(method);

        while (cursor != null) {
            AbstractInsnNode nextCursor = DeobInsnUtils.nextReal(cursor);
            if (cursor instanceof TypeInsnNode newInsn && newInsn.getOpcode() == Opcodes.NEW) {
                List<AbstractInsnNode> match = matchDeadAllocation(library, newInsn, purityCache);
                if (match != null) {
                    AbstractInsnNode after = DeobInsnUtils.nextReal(match.getLast());
                    for (AbstractInsnNode insn : match) {
                        method.instructions.remove(insn);
                    }
                    removedCount++;
                    nextCursor = after;
                }
            }
            cursor = nextCursor;
        }

        if (removedCount > 0) {
            method.tryCatchBlocks.removeIf(DeobInsnUtils::isTryCatchBodyEmpty);
        }
        return removedCount;
    }

    private List<AbstractInsnNode> matchDeadAllocation(Library library, TypeInsnNode newInsn,
            Map<CtorKey, Boolean> purityCache) {
        List<AbstractInsnNode> matched = new ArrayList<>();
        matched.add(newInsn);

        AbstractInsnNode cursor = DeobInsnUtils.nextReal(newInsn);
        if (cursor == null || DeobInsnUtils.hasLabelBetween(newInsn, cursor)) {
            return null;
        }

        boolean hasDup = false;
        if (cursor.getOpcode() == Opcodes.DUP) {
            hasDup = true;
            matched.add(cursor);
            AbstractInsnNode prev = cursor;
            cursor = DeobInsnUtils.nextReal(cursor);
            if (cursor == null || DeobInsnUtils.hasLabelBetween(prev, cursor)) {
                return null;
            }
        }

        int argCount = 0;
        while (cursor != null && isPureConstantPush(cursor)) {
            matched.add(cursor);
            argCount++;
            AbstractInsnNode prev = cursor;
            cursor = DeobInsnUtils.nextReal(cursor);
            if (cursor == null || DeobInsnUtils.hasLabelBetween(prev, cursor)) {
                return null;
            }
        }

        if (!(cursor instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESPECIAL
                || !"<init>".equals(call.name) || !newInsn.desc.equals(call.owner)) {
            return null;
        }
        if (Type.getArgumentTypes(call.desc).length != argCount) {
            return null;
        }
        matched.add(call);

        if (hasDup) {
            AbstractInsnNode popInsn = DeobInsnUtils.nextReal(call);
            if (popInsn == null || popInsn.getOpcode() != Opcodes.POP
                    || DeobInsnUtils.hasLabelBetween(call, popInsn)) {
                return null;
            }
            matched.add(popInsn);
        }

        if (!isPureConstructor(library, call.owner, call.desc, purityCache, new HashSet<>())) {
            return null;
        }
        return matched;
    }

    private boolean isPureConstructor(Library library, String owner, String desc,
            Map<CtorKey, Boolean> cache, Set<CtorKey> visiting) {
        if ("java/lang/Object".equals(owner) && "()V".equals(desc)) {
            return true;
        }
        CtorKey key = new CtorKey(owner, desc);
        Boolean cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        if (!visiting.add(key)) {
            return false;
        }

        boolean pure = computeConstructorPurity(library, owner, desc, cache, visiting);
        visiting.remove(key);
        cache.put(key, pure);
        return pure;
    }

    private boolean computeConstructorPurity(Library library, String owner, String desc,
            Map<CtorKey, Boolean> cache, Set<CtorKey> visiting) {
        if (this.abiGuard.isProtectedClass(library.name(), owner)) {
            return false;
        }
        for (Type argType : Type.getArgumentTypes(desc)) {
            if (!isImmutableValueType(argType)) {
                return false;
            }
        }

        ClassEntry ownerEntry = library.find(owner).orElse(null);
        if (ownerEntry == null) {
            return false;
        }
        ClassNode classNode = ownerEntry.classNode();
        MethodNode ctor = findMethod(classNode, "<init>", desc);
        if (ctor == null || !DeobInsnUtils.hasCode(ctor) || !ctor.tryCatchBlocks.isEmpty()) {
            return false;
        }
        if (!isSideEffectFreeClinit(library, classNode, cache, visiting)) {
            return false;
        }

        for (AbstractInsnNode insn = ctor.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (DeobInsnUtils.isMetadata(insn)) {
                continue;
            }
            int opcode = insn.getOpcode();
            if (isPureLocalOrArrayOp(opcode) || isPureConstantPush(insn)) {
                continue;
            }
            if (opcode == Opcodes.NEW && insn instanceof TypeInsnNode typeInsn) {
                if (library.find(typeInsn.desc).isEmpty()) {
                    return false;
                }
                continue;
            }
            if ((opcode == Opcodes.GETFIELD || opcode == Opcodes.PUTFIELD)
                    && insn instanceof FieldInsnNode fieldInsn) {
                if (library.find(fieldInsn.owner).isEmpty()) {
                    return false;
                }
                continue;
            }
            if (opcode == Opcodes.INVOKESPECIAL && insn instanceof MethodInsnNode call) {
                if (!"<init>".equals(call.name)
                        || !isPureConstructor(library, call.owner, call.desc, cache, visiting)) {
                    return false;
                }
                continue;
            }
            if (opcode == Opcodes.RETURN) {
                continue;
            }
            return false;
        }
        return true;
    }

    private boolean isSideEffectFreeClinit(Library library, ClassNode classNode,
            Map<CtorKey, Boolean> cache, Set<CtorKey> visiting) {
        MethodNode clinit = findMethod(classNode, "<clinit>", "()V");
        if (clinit == null) {
            return true;
        }
        if (!DeobInsnUtils.hasCode(clinit) || !clinit.tryCatchBlocks.isEmpty()) {
            return false;
        }

        for (AbstractInsnNode insn = clinit.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (DeobInsnUtils.isMetadata(insn)) {
                continue;
            }
            int opcode = insn.getOpcode();
            if (isPureLocalOrArrayOp(opcode) || isPureConstantPush(insn)) {
                continue;
            }
            if (opcode == Opcodes.NEW && insn instanceof TypeInsnNode typeInsn) {
                if (!"java/math/BigInteger".equals(typeInsn.desc)
                        && library.find(typeInsn.desc).isEmpty()) {
                    return false;
                }
                continue;
            }
            if (opcode == Opcodes.PUTSTATIC && insn instanceof FieldInsnNode fieldInsn) {
                if (!classNode.name.equals(fieldInsn.owner)) {
                    return false;
                }
                continue;
            }
            if (opcode == Opcodes.INVOKESPECIAL && insn instanceof MethodInsnNode call) {
                if (!"<init>".equals(call.name)) {
                    return false;
                }
                boolean allowedJdkCtor = "java/math/BigInteger".equals(call.owner)
                        && "(Ljava/lang/String;)V".equals(call.desc);
                if (!allowedJdkCtor
                        && !isPureConstructor(library, call.owner, call.desc, cache, visiting)) {
                    return false;
                }
                continue;
            }
            if (opcode == Opcodes.RETURN) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean isEmptyClinit(MethodNode clinit) {
        if (!clinit.tryCatchBlocks.isEmpty()) {
            return false;
        }
        AbstractInsnNode first = DeobInsnUtils.firstReal(clinit);
        return first != null && first.getOpcode() == Opcodes.RETURN
                && DeobInsnUtils.nextReal(first) == null;
    }

    private static MethodNode findMethod(ClassNode classNode, String name, String desc) {
        for (MethodNode method : classNode.methods) {
            if (name.equals(method.name) && desc.equals(method.desc)) {
                return method;
            }
        }
        return null;
    }

    private static boolean isImmutableValueType(Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN, Type.CHAR, Type.BYTE, Type.SHORT, Type.INT, Type.FLOAT, Type.LONG,
                    Type.DOUBLE ->
                true;
            case Type.OBJECT -> "java/lang/String".equals(type.getInternalName());
            default -> false;
        };
    }

    private static boolean isPureConstantPush(AbstractInsnNode insn) {
        return switch (insn.getOpcode()) {
            case Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                    Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                    Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.FCONST_0, Opcodes.FCONST_1,
                    Opcodes.FCONST_2, Opcodes.DCONST_0, Opcodes.DCONST_1, Opcodes.BIPUSH,
                    Opcodes.SIPUSH ->
                true;
            case Opcodes.LDC -> {
                if (insn instanceof LdcInsnNode ldc) {
                    Object cst = ldc.cst;
                    yield cst instanceof String || cst instanceof Integer || cst instanceof Long
                            || cst instanceof Float || cst instanceof Double;
                }
                yield false;
            }
            default -> false;
        };
    }

    private static boolean isPureLocalOrArrayOp(int opcode) {
        return switch (opcode) {
            case Opcodes.NOP, Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD,
                    Opcodes.ALOAD, Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE,
                    Opcodes.ASTORE, Opcodes.POP, Opcodes.POP2, Opcodes.DUP, Opcodes.DUP_X1,
                    Opcodes.DUP_X2, Opcodes.DUP2, Opcodes.DUP2_X1, Opcodes.DUP2_X2, Opcodes.SWAP,
                    Opcodes.IADD, Opcodes.LADD, Opcodes.FADD, Opcodes.DADD, Opcodes.ISUB,
                    Opcodes.LSUB, Opcodes.FSUB, Opcodes.DSUB, Opcodes.IMUL, Opcodes.LMUL,
                    Opcodes.FMUL, Opcodes.DMUL, Opcodes.FDIV, Opcodes.DDIV, Opcodes.FREM,
                    Opcodes.DREM, Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG,
                    Opcodes.ISHL, Opcodes.LSHL, Opcodes.ISHR, Opcodes.LSHR, Opcodes.IUSHR,
                    Opcodes.LUSHR, Opcodes.IAND, Opcodes.LAND, Opcodes.IOR, Opcodes.LOR,
                    Opcodes.IXOR, Opcodes.LXOR, Opcodes.IINC, Opcodes.I2L, Opcodes.I2F, Opcodes.I2D,
                    Opcodes.L2I, Opcodes.L2F, Opcodes.L2D, Opcodes.F2I, Opcodes.F2L, Opcodes.F2D,
                    Opcodes.D2I, Opcodes.D2L, Opcodes.D2F, Opcodes.I2B, Opcodes.I2C, Opcodes.I2S,
                    Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG,
                    Opcodes.NEWARRAY, Opcodes.ANEWARRAY, Opcodes.MULTIANEWARRAY,
                    Opcodes.ARRAYLENGTH, Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD,
                    Opcodes.DALOAD, Opcodes.AALOAD, Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD,
                    Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE,
                    Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE ->
                true;
            default -> false;
        };
    }
}
