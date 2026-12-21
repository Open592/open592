package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Removes Jagex/ZKM 4.5.0 synthetic {@code catch (RuntimeException)} tracing wrappers (such as
 * {@code rq.a(Throwable, String)} / {@code d.a(Throwable, String)} and bare
 * {@code ASTORE; ALOAD; ATHROW} rethrows) as well as empty try-catch blocks.
 */
public final class ExceptionTracingTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.exception-tracing";

    private static final String RUNTIME_EXCEPTION = "java/lang/RuntimeException";
    private static final String STRING_BUFFER = "java/lang/StringBuffer";
    private static final String STRING_BUILDER = "java/lang/StringBuilder";

    /** Creates a new exception-tracing cleaner. */
    public ExceptionTracingTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Removes synthetic RuntimeException tracing wrappers and empty try-catch handlers.";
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
                    if (!DeobInsnUtils.hasCode(method) || method.tryCatchBlocks.isEmpty()) {
                        continue;
                    }
                    classHits += cleanMethod(method);
                }
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static int cleanMethod(MethodNode method) {
        int removed = 0;
        Iterator<TryCatchBlockNode> iterator = method.tryCatchBlocks.iterator();
        while (iterator.hasNext()) {
            TryCatchBlockNode block = iterator.next();
            if (DeobInsnUtils.isTryCatchBodyEmpty(block)) {
                iterator.remove();
                removed++;
                continue;
            }
            if (!RUNTIME_EXCEPTION.equals(block.type)) {
                continue;
            }
            AbstractInsnNode start = DeobInsnUtils.nextReal(block.handler);
            if (start != null && matchesTracingHandler(start)) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    private static boolean matchesTracingHandler(AbstractInsnNode start) {
        AbstractInsnNode cursor = start;
        if (cursor instanceof VarInsnNode astore && astore.getOpcode() == Opcodes.ASTORE) {
            AbstractInsnNode next = DeobInsnUtils.nextReal(astore);
            if (!(next instanceof VarInsnNode aload) || aload.getOpcode() != Opcodes.ALOAD
                    || aload.var != astore.var) {
                return false;
            }
            cursor = DeobInsnUtils.nextReal(aload);
        }
        if (cursor == null) {
            return false;
        }
        if (cursor.getOpcode() == Opcodes.ATHROW) {
            return true;
        }
        if (cursor instanceof LdcInsnNode ldc && ldc.cst instanceof String) {
            AbstractInsnNode call = DeobInsnUtils.nextReal(ldc);
            if (isTraceWrapperCall(call)) {
                AbstractInsnNode athrow = DeobInsnUtils.nextReal(call);
                return athrow != null && athrow.getOpcode() == Opcodes.ATHROW;
            }
            return false;
        }
        if (cursor instanceof TypeInsnNode newInsn && newInsn.getOpcode() == Opcodes.NEW
                && isStringBufferOrBuilder(newInsn.desc)) {
            return matchesStringBuilderTraceTail(newInsn);
        }
        return false;
    }

    private static boolean matchesStringBuilderTraceTail(TypeInsnNode newInsn) {
        String builderType = newInsn.desc;
        AbstractInsnNode dup = DeobInsnUtils.nextReal(newInsn);
        if (dup == null || dup.getOpcode() != Opcodes.DUP) {
            return false;
        }
        AbstractInsnNode cursor = DeobInsnUtils.nextReal(dup);
        if (cursor instanceof LdcInsnNode ldc && ldc.cst instanceof String) {
            AbstractInsnNode init = DeobInsnUtils.nextReal(ldc);
            if (!(init instanceof MethodInsnNode ctor) || ctor.getOpcode() != Opcodes.INVOKESPECIAL
                    || !builderType.equals(ctor.owner) || !"<init>".equals(ctor.name)
                    || !"(Ljava/lang/String;)V".equals(ctor.desc)) {
                return false;
            }
            cursor = DeobInsnUtils.nextReal(ctor);
        } else if (cursor instanceof MethodInsnNode ctor
                && ctor.getOpcode() == Opcodes.INVOKESPECIAL && builderType.equals(ctor.owner)
                && "<init>".equals(ctor.name) && "()V".equals(ctor.desc)) {
            AbstractInsnNode ldc = DeobInsnUtils.nextReal(ctor);
            if (!(ldc instanceof LdcInsnNode stringLdc) || !(stringLdc.cst instanceof String)) {
                return false;
            }
            AbstractInsnNode append = DeobInsnUtils.nextReal(stringLdc);
            if (!isBuilderAppend(append, builderType)) {
                return false;
            }
            cursor = DeobInsnUtils.nextReal(append);
        } else {
            return false;
        }

        while (cursor != null) {
            if (cursor instanceof MethodInsnNode toString
                    && toString.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && builderType.equals(toString.owner) && "toString".equals(toString.name)
                    && "()Ljava/lang/String;".equals(toString.desc)) {
                AbstractInsnNode wrapCall = DeobInsnUtils.nextReal(toString);
                if (!isTraceWrapperCall(wrapCall)) {
                    return false;
                }
                AbstractInsnNode athrow = DeobInsnUtils.nextReal(wrapCall);
                return athrow != null && athrow.getOpcode() == Opcodes.ATHROW;
            }

            AbstractInsnNode afterArg = consumeAppendArgument(cursor);
            if (afterArg == null || !isBuilderAppend(afterArg, builderType)) {
                return false;
            }
            cursor = DeobInsnUtils.nextReal(afterArg);
        }
        return false;
    }

    private static AbstractInsnNode consumeAppendArgument(AbstractInsnNode cursor) {
        int opcode = cursor.getOpcode();
        if (opcode == Opcodes.ILOAD || opcode == Opcodes.LLOAD || opcode == Opcodes.FLOAD
                || opcode == Opcodes.DLOAD || opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH
                || opcode == Opcodes.LDC
                || (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5)) {
            return DeobInsnUtils.nextReal(cursor);
        }
        if (opcode == Opcodes.ALOAD) {
            AbstractInsnNode next = DeobInsnUtils.nextReal(cursor);
            if (next instanceof JumpInsnNode ifNull && ifNull.getOpcode() == Opcodes.IFNULL) {
                AbstractInsnNode nonNullLdc = DeobInsnUtils.nextReal(ifNull);
                if (!(nonNullLdc instanceof LdcInsnNode)) {
                    return null;
                }
                AbstractInsnNode gotoInsn = DeobInsnUtils.nextReal(nonNullLdc);
                if (!(gotoInsn instanceof JumpInsnNode jump) || jump.getOpcode() != Opcodes.GOTO) {
                    return null;
                }
                AbstractInsnNode nullLdc = DeobInsnUtils.nextReal(jump);
                if (!(nullLdc instanceof LdcInsnNode)) {
                    return null;
                }
                return DeobInsnUtils.nextReal(nullLdc);
            }
            return next;
        }
        return null;
    }

    private static boolean isBuilderAppend(AbstractInsnNode insn, String builderType) {
        return insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                && builderType.equals(call.owner) && "append".equals(call.name);
    }

    private static boolean isTraceWrapperCall(AbstractInsnNode insn) {
        return insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                && call.desc.startsWith("(Ljava/lang/Throwable;Ljava/lang/String;)L")
                && call.desc.endsWith(";");
    }

    private static boolean isStringBufferOrBuilder(String internalName) {
        return STRING_BUFFER.equals(internalName) || STRING_BUILDER.equals(internalName);
    }
}
