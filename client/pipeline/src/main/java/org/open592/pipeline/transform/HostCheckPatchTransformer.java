package org.open592.pipeline.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;

/**
 * Patches {@code client!o} host-origin verification ({@code o.a(I)Z}) to delegate to the scoped,
 * configurable {@code ClientLaunchConfig.isAllowedHost(String)} policy while preserving
 * {@code "invalidhost"} error reporting for disallowed origins.
 */
public final class HostCheckPatchTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "platform.host-check";

    private static final String CONFIG_INTERNAL = "org/open592/runtime/platform/ClientLaunchConfig";

    /** Creates a new host-check patch transformer. */
    public HostCheckPatchTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Delegates client!o host checks to ClientLaunchConfig.isAllowedHost(String)"
                + " while preserving invalidhost rejection.";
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
                int hits = patchClass(entry.classNode());
                if (hits > 0) {
                    sitesPatched += hits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static int patchClass(ClassNode classNode) {
        int hits = 0;
        for (MethodNode method : classNode.methods) {
            if ("(I)Z".equals(method.desc) && containsString(method, "jagex.com")
                    && containsString(method, "invalidhost")) {
                if (patchHostCheckMethod(classNode, method)) {
                    hits++;
                }
            }
        }
        return hits;
    }

    private static boolean patchHostCheckMethod(ClassNode classNode, MethodNode method) {
        FieldInsnNode counterField = findStaticCounterIncrement(classNode.name, method);
        MethodInsnNode errorCall = findInvalidHostCall(classNode.name, method);
        if (errorCall == null) {
            return false;
        }

        method.instructions.clear();
        method.tryCatchBlocks.clear();
        if (method.localVariables != null) {
            method.localVariables.clear();
        }

        InsnList insns = method.instructions;
        if (counterField != null) {
            insns.add(new FieldInsnNode(Opcodes.GETSTATIC, counterField.owner, counterField.name,
                    "I"));
            insns.add(new InsnNode(Opcodes.ICONST_1));
            insns.add(new InsnNode(Opcodes.IADD));
            insns.add(new FieldInsnNode(Opcodes.PUTSTATIC, counterField.owner, counterField.name,
                    "I"));
        }

        LabelNode nullHostLabel = new LabelNode();
        LabelNode checkHostLabel = new LabelNode();
        LabelNode invalidHostLabel = new LabelNode();

        insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
        insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, classNode.name, "getDocumentBase",
                "()Ljava/net/URL;", false));
        insns.add(new VarInsnNode(Opcodes.ASTORE, 2));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 2));
        insns.add(new JumpInsnNode(Opcodes.IFNULL, nullHostLabel));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 2));
        insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/net/URL", "getHost",
                "()Ljava/lang/String;", false));
        insns.add(new JumpInsnNode(Opcodes.GOTO, checkHostLabel));
        insns.add(nullHostLabel);
        insns.add(new InsnNode(Opcodes.ACONST_NULL));
        insns.add(checkHostLabel);
        insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, CONFIG_INTERNAL, "isAllowedHost",
                "(Ljava/lang/String;)Z", false));
        insns.add(new JumpInsnNode(Opcodes.IFEQ, invalidHostLabel));
        insns.add(new InsnNode(Opcodes.ICONST_1));
        insns.add(new InsnNode(Opcodes.IRETURN));
        insns.add(invalidHostLabel);
        insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
        insns.add(new IntInsnNode(Opcodes.BIPUSH, 127));
        insns.add(new LdcInsnNode("invalidhost"));
        insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, errorCall.owner, errorCall.name,
                errorCall.desc, false));
        insns.add(new InsnNode(Opcodes.ICONST_0));
        insns.add(new InsnNode(Opcodes.IRETURN));
        return true;
    }

    private static FieldInsnNode findStaticCounterIncrement(String owner, MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC
                    && owner.equals(put.owner) && "I".equals(put.desc)) {
                return put;
            }
        }
        return null;
    }

    private static MethodInsnNode findInvalidHostCall(String owner, MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof LdcInsnNode ldc && "invalidhost".equals(ldc.cst)) {
                AbstractInsnNode next = ldc.getNext();
                while (next != null && (next.getType() == AbstractInsnNode.LINE
                        || next.getType() == AbstractInsnNode.FRAME)) {
                    next = next.getNext();
                }
                if (next instanceof MethodInsnNode call && owner.equals(call.owner)
                        && "(ILjava/lang/String;)V".equals(call.desc)) {
                    return call;
                }
            }
        }
        return null;
    }

    private static boolean containsString(MethodNode method, String literal) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof LdcInsnNode ldc && literal.equals(ldc.cst)) {
                return true;
            }
        }
        return false;
    }
}
