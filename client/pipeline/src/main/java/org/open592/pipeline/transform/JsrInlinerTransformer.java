package org.open592.pipeline.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.JSRInlinerAdapter;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;

/**
 * Inlines legacy Java 1.1 {@code JSR}/{@code RET} subroutines across all classes via ASM
 * {@link JSRInlinerAdapter}, eliminating verifier and decompiler hazards on JDK 27 and Vineflower.
 */
public final class JsrInlinerTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "bytecode.jsr-inliner";

    /** Creates a new JSR/RET inliner transformer. */
    public JsrInlinerTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Inlines legacy JSR/RET bytecode subroutines using ASM JSRInlinerAdapter.";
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
                ClassNode sourceNode = entry.classNode();
                int jsrMethods = countJsrMethods(sourceNode);
                if (jsrMethods == 0) {
                    continue;
                }
                ClassNode inlined = new ClassNode(Opcodes.ASM9);
                ClassVisitor adapter = new ClassVisitor(Opcodes.ASM9, inlined) {
                    @Override
                    public MethodVisitor visitMethod(int access, String name, String descriptor,
                            String signature, String[] exceptions) {
                        MethodVisitor delegate = super.visitMethod(access, name, descriptor,
                                signature, exceptions);
                        return new JSRInlinerAdapter(delegate, access, name, descriptor, signature,
                                exceptions);
                    }
                };
                sourceNode.accept(adapter);
                if (countJsrMethods(inlined) != 0) {
                    throw new IllegalStateException(
                            "JSR/RET instructions remained after inlining in "
                                    + entry.qualifiedId());
                }
                entry.replaceNode(inlined);
                sitesPatched += jsrMethods;
                modified.add(entry.qualifiedId());
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    /**
     * Checks whether any method in {@code classNode} contains a {@code JSR} or {@code RET} opcode.
     *
     * @param classNode ASM class tree to inspect
     * @return {@code true} if at least one method contains {@code JSR} or {@code RET}
     */
    public static boolean containsJsrOrRet(ClassNode classNode) {
        return countJsrMethods(classNode) > 0;
    }

    private static int countJsrMethods(ClassNode classNode) {
        int count = 0;
        for (MethodNode method : classNode.methods) {
            if (methodContainsJsrOrRet(method)) {
                count++;
            }
        }
        return count;
    }

    private static boolean methodContainsJsrOrRet(MethodNode method) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            int opcode = insn.getOpcode();
            if (opcode == Opcodes.JSR || opcode == Opcodes.RET) {
                return true;
            }
        }
        return false;
    }
}
