package org.open592.pipeline.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;

/**
 * Patches legacy 592 native library loading and private JDK reflection sites across
 * {@code client!fd.<init>} ({@code jaggl}), {@code et} ({@code sw3d}, {@code jagmisc}, and
 * {@code ClassLoader.nativeLibraries}), and {@code loader!g}
 * ({@code sun.awt.Win32GraphicsDevice.valid}) to use {@code NativeLibraryResolver} and supported
 * public JDK APIs.
 */
public final class NativeLoaderPatchTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "platform.native-resolution";

    private static final String RESOLVER_INTERNAL = "org/open592/runtime/platform/NativeLibraryResolver";

    /** Creates a new native loader patch transformer. */
    public NativeLoaderPatchTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Redirects jaggl, sw3d, and jagmisc loading to NativeLibraryResolver and removes"
                + " private Runtime.load0, ClassLoader.nativeLibraries, and"
                + " sun.awt.Win32GraphicsDevice reflection.";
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
                int classHits = patchClass(entry.classNode());
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static int patchClass(ClassNode classNode) {
        int hits = 0;
        for (MethodNode method : classNode.methods) {
            if ("<init>".equals(method.name) && patchJagglConstructor(method)) {
                hits++;
            } else if ("(Ljava/lang/Class;I)V".equals(method.desc)
                    && containsStringLiteral(method, "sw3d.dll")
                    && containsStringLiteral(method, "load0")) {
                patchSw3dLoaderMethod(method);
                hits++;
            } else if ("run".equals(method.name) && "()V".equals(method.desc)) {
                if (patchNativeLibrariesUnloadBranch(method)) {
                    hits++;
                }
                if (patchJagmiscLoadBranch(method)) {
                    hits++;
                }
            } else if ("(ILjava/awt/Frame;)V".equals(method.desc)
                    && containsStringLiteral(method, "sun.awt.Win32GraphicsDevice")) {
                if (patchWin32GraphicsDeviceHack(classNode, method)) {
                    hits++;
                }
            }
        }
        return hits;
    }

    private static boolean patchJagglConstructor(MethodNode method) {
        if (!containsStringLiteral(method, "libjaggl.jnilib")
                && !containsStringLiteral(method, "jaggl.dll")) {
            return false;
        }

        InsnList insns = method.instructions;
        AbstractInsnNode jnilibNode = findStringLiteral(method, "libjaggl.jnilib");
        if (jnilibNode == null) {
            jnilibNode = findStringLiteral(method, "jaggl.dll");
        }
        if (jnilibNode == null) {
            return false;
        }

        JumpInsnNode guardJump = null;
        for (AbstractInsnNode cursor = jnilibNode.getPrevious(); cursor != null; cursor = cursor
                .getPrevious()) {
            if (cursor instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IFNE) {
                AbstractInsnNode prior = previousReal(jump);
                if (prior instanceof MethodInsnNode boolCall
                        && "java/lang/Boolean".equals(boolCall.owner)
                        && "booleanValue".equals(boolCall.name)) {
                    guardJump = jump;
                    break;
                }
            }
        }
        if (guardJump == null) {
            return false;
        }

        LabelNode doneLabel = guardJump.label;
        FieldInsnNode loadedFlagStore = findBooleanObjectPutStaticBefore(guardJump, doneLabel);
        if (loadedFlagStore == null) {
            return false;
        }

        InsnList replacement = new InsnList();
        replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RESOLVER_INTERNAL, "loadJaggl",
                "()V", false));
        replacement.add(new FieldInsnNode(Opcodes.GETSTATIC, "java/lang/Boolean", "TRUE",
                "Ljava/lang/Boolean;"));
        replacement.add(new FieldInsnNode(Opcodes.PUTSTATIC, loadedFlagStore.owner,
                loadedFlagStore.name, loadedFlagStore.desc));

        AbstractInsnNode insertAnchor = guardJump;
        while (insertAnchor.getNext() instanceof LabelNode) {
            insertAnchor = insertAnchor.getNext();
        }
        AbstractInsnNode startRemoval = insertAnchor.getNext();
        insns.insert(insertAnchor, replacement);
        removeRangeExclusiveEnd(insns, startRemoval, doneLabel);
        return true;
    }

    private static void patchSw3dLoaderMethod(MethodNode method) {
        method.instructions.clear();
        method.tryCatchBlocks.clear();
        if (method.localVariables != null) {
            method.localVariables.clear();
        }
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RESOLVER_INTERNAL,
                "loadSw3d", "()V", false));
        method.instructions.add(new InsnNode(Opcodes.RETURN));
    }

    private static boolean patchNativeLibrariesUnloadBranch(MethodNode method) {
        AbstractInsnNode literalNode = findStringLiteral(method, "nativeLibraries");
        if (literalNode == null) {
            return false;
        }

        JumpInsnNode branchGuard = null;
        for (AbstractInsnNode cursor = literalNode.getPrevious(); cursor != null; cursor = cursor
                .getPrevious()) {
            if (cursor instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IF_ICMPNE) {
                if (precededByPushEleven(jump)) {
                    branchGuard = jump;
                    break;
                }
            }
        }
        if (branchGuard == null) {
            return false;
        }

        LabelNode nextBranchLabel = branchGuard.label;
        JumpInsnNode trailingGoto = findLastGotoBefore(branchGuard, nextBranchLabel);
        if (trailingGoto == null) {
            return false;
        }

        InsnList insns = method.instructions;
        AbstractInsnNode insertAnchor = branchGuard;
        while (insertAnchor.getNext() instanceof LabelNode) {
            insertAnchor = insertAnchor.getNext();
        }
        AbstractInsnNode removeStart = insertAnchor.getNext();
        insns.insert(insertAnchor, new MethodInsnNode(Opcodes.INVOKESTATIC, RESOLVER_INTERNAL,
                "unloadClientLibraries", "()V", false));
        removeRangeExclusiveEnd(insns, removeStart, trailingGoto);
        return true;
    }

    private static boolean patchJagmiscLoadBranch(MethodNode method) {
        if (!containsStringLiteral(method, "jagmisc64.dll")
                && !containsStringLiteral(method, "jagmisc.dll")) {
            return false;
        }

        TryCatchBlockNode targetBlock = null;
        for (TryCatchBlockNode block : method.tryCatchBlocks) {
            if (!"java/lang/Throwable".equals(block.type)) {
                continue;
            }
            if (rangeContainsStringLiteral(block.start, block.end, "jagmisc64.dll")
                    || rangeContainsStringLiteral(block.start, block.end, "jagmisc.dll")) {
                targetBlock = block;
                break;
            }
        }
        if (targetBlock == null) {
            return false;
        }

        InsnList insns = method.instructions;
        AbstractInsnNode removeStart = targetBlock.start.getNext();
        insns.insert(targetBlock.start, new MethodInsnNode(Opcodes.INVOKESTATIC, RESOLVER_INTERNAL,
                "loadJagmisc", "()V", false));
        removeRangeExclusiveEnd(insns, removeStart, targetBlock.end);
        return true;
    }

    private static boolean patchWin32GraphicsDeviceHack(ClassNode classNode, MethodNode method) {
        String graphicsDeviceField = null;
        for (FieldNode field : classNode.fields) {
            if ("Ljava/awt/GraphicsDevice;".equals(field.desc)) {
                graphicsDeviceField = field.name;
                break;
            }
        }
        if (graphicsDeviceField == null) {
            return false;
        }

        method.instructions.clear();
        method.tryCatchBlocks.clear();
        if (method.localVariables != null) {
            method.localVariables.clear();
        }
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, classNode.name,
                graphicsDeviceField, "Ljava/awt/GraphicsDevice;"));
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 2));
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/awt/GraphicsDevice",
                "setFullScreenWindow", "(Ljava/awt/Window;)V", false));
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        return true;
    }

    private static boolean precededByPushEleven(JumpInsnNode jump) {
        AbstractInsnNode prev1 = previousReal(jump);
        AbstractInsnNode prev2 = prev1 != null ? previousReal(prev1) : null;
        return isPushEleven(prev1) || isPushEleven(prev2);
    }

    private static boolean isPushEleven(AbstractInsnNode node) {
        return node instanceof IntInsnNode intInsn && intInsn.getOpcode() == Opcodes.BIPUSH
                && intInsn.operand == 11;
    }

    private static FieldInsnNode findBooleanObjectPutStaticBefore(AbstractInsnNode startAfter,
            LabelNode endExclusive) {
        FieldInsnNode lastFound = null;
        for (AbstractInsnNode cursor = startAfter.getNext(); cursor != null
                && !cursor.equals(endExclusive); cursor = cursor.getNext()) {
            if (cursor instanceof FieldInsnNode fieldInsn
                    && fieldInsn.getOpcode() == Opcodes.PUTSTATIC
                    && "Ljava/lang/Boolean;".equals(fieldInsn.desc)) {
                lastFound = fieldInsn;
            }
        }
        return lastFound;
    }

    private static JumpInsnNode findLastGotoBefore(AbstractInsnNode startAfter,
            AbstractInsnNode endExclusive) {
        JumpInsnNode lastGoto = null;
        for (AbstractInsnNode cursor = startAfter.getNext(); cursor != null
                && !cursor.equals(endExclusive); cursor = cursor.getNext()) {
            if (cursor instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.GOTO) {
                lastGoto = jump;
            }
        }
        return lastGoto;
    }

    private static boolean containsStringLiteral(MethodNode method, String literal) {
        return findStringLiteral(method, literal) != null;
    }

    private static AbstractInsnNode findStringLiteral(MethodNode method, String literal) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof LdcInsnNode ldc && literal.equals(ldc.cst)) {
                return insn;
            }
        }
        return null;
    }

    private static boolean rangeContainsStringLiteral(AbstractInsnNode start,
            AbstractInsnNode endExclusive, String literal) {
        for (AbstractInsnNode cursor = start; cursor != null
                && !cursor.equals(endExclusive); cursor = cursor.getNext()) {
            if (cursor instanceof LdcInsnNode ldc && literal.equals(ldc.cst)) {
                return true;
            }
        }
        return false;
    }

    private static void removeRangeExclusiveEnd(InsnList insns, AbstractInsnNode startInclusive,
            AbstractInsnNode endExclusive) {
        AbstractInsnNode cursor = startInclusive;
        while (cursor != null && !cursor.equals(endExclusive)) {
            AbstractInsnNode next = cursor.getNext();
            insns.remove(cursor);
            cursor = next;
        }
    }

    private static AbstractInsnNode previousReal(AbstractInsnNode node) {
        AbstractInsnNode cursor = node.getPrevious();
        while (cursor != null && (cursor.getType() == AbstractInsnNode.LINE
                || cursor.getType() == AbstractInsnNode.FRAME)) {
            cursor = cursor.getPrevious();
        }
        return cursor;
    }
}
