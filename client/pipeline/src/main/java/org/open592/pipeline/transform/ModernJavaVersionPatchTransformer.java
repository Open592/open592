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
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;

/**
 * Patches {@code client!o} ({@code GameShell.run()}) so JDK 27 version strings (such as
 * {@code "27.0.1.1"}) are recognized as modern Java ({@code >= 1.5}) via
 * {@code HostPlatform.isModernJavaVersion(String)} instead of failing the historical
 * {@code startsWith("1.")} guard.
 */
public final class ModernJavaVersionPatchTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "platform.modern-java-version";

    private static final String HOST_PLATFORM = "org/open592/runtime/platform/HostPlatform";

    /** Creates a new modern Java version patch transformer. */
    public ModernJavaVersionPatchTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Replaces client!o.run() 1.x Java version prefix parsing with"
                + " HostPlatform.isModernJavaVersion(String).";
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
            if ("run".equals(method.name) && "()V".equals(method.desc)
                    && patchVersionCheck(method)) {
                hits++;
            }
        }
        return hits;
    }

    private static boolean patchVersionCheck(MethodNode method) {
        InsnList instructions = method.instructions;
        for (AbstractInsnNode insn = instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof LdcInsnNode ldc) || !"1.".equals(ldc.cst)) {
                continue;
            }
            AbstractInsnNode prev = previousReal(ldc);
            AbstractInsnNode nextCall = nextReal(ldc);
            AbstractInsnNode nextJump = nextCall != null ? nextReal(nextCall) : null;
            if (!(prev instanceof FieldInsnNode versionLoad)
                    || versionLoad.getOpcode() != Opcodes.GETSTATIC
                    || !"Ljava/lang/String;".equals(versionLoad.desc)) {
                continue;
            }
            if (!(nextCall instanceof MethodInsnNode startsWithCall)
                    || startsWithCall.getOpcode() != Opcodes.INVOKEVIRTUAL
                    || !"java/lang/String".equals(startsWithCall.owner)
                    || !"startsWith".equals(startsWithCall.name)
                    || !"(Ljava/lang/String;)Z".equals(startsWithCall.desc)) {
                continue;
            }
            if (!(nextJump instanceof JumpInsnNode ifEq) || ifEq.getOpcode() != Opcodes.IFEQ) {
                continue;
            }

            LabelNode skipLabel = ifEq.label;
            FieldInsnNode flagStore = findBooleanFlagStoreBefore(ifEq, skipLabel);
            if (flagStore == null) {
                continue;
            }

            InsnList replacement = new InsnList();
            replacement.add(new FieldInsnNode(Opcodes.GETSTATIC, versionLoad.owner,
                    versionLoad.name, versionLoad.desc));
            replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOST_PLATFORM,
                    "isModernJavaVersion", "(Ljava/lang/String;)Z", false));
            replacement.add(new JumpInsnNode(Opcodes.IFEQ, skipLabel));
            replacement.add(new InsnNode(Opcodes.ICONST_1));
            replacement.add(new FieldInsnNode(Opcodes.PUTSTATIC, flagStore.owner, flagStore.name,
                    flagStore.desc));

            instructions.insertBefore(versionLoad, replacement);
            removeRangeExclusiveEnd(instructions, versionLoad, skipLabel);
            return true;
        }
        return false;
    }

    private static FieldInsnNode findBooleanFlagStoreBefore(AbstractInsnNode after,
            LabelNode endLabel) {
        FieldInsnNode found = null;
        for (AbstractInsnNode cursor = after.getNext(); cursor != null
                && !cursor.equals(endLabel); cursor = cursor.getNext()) {
            if (cursor instanceof FieldInsnNode fieldInsn
                    && fieldInsn.getOpcode() == Opcodes.PUTSTATIC && "Z".equals(fieldInsn.desc)) {
                AbstractInsnNode prior = previousReal(fieldInsn);
                if (prior != null && prior.getOpcode() == Opcodes.ICONST_1) {
                    found = fieldInsn;
                }
            }
        }
        return found;
    }

    private static void removeRangeExclusiveEnd(InsnList list, AbstractInsnNode startInclusive,
            LabelNode endExclusive) {
        AbstractInsnNode cursor = startInclusive;
        while (cursor != null && !cursor.equals(endExclusive)) {
            AbstractInsnNode next = cursor.getNext();
            list.remove(cursor);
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

    private static AbstractInsnNode nextReal(AbstractInsnNode node) {
        AbstractInsnNode cursor = node.getNext();
        while (cursor != null && (cursor.getType() == AbstractInsnNode.LINE
                || cursor.getType() == AbstractInsnNode.FRAME)) {
            cursor = cursor.getNext();
        }
        return cursor;
    }
}
