package org.open592.pipeline.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;

/**
 * Redirects removed {@code netscape/javascript/JSObject} calls (such as {@code client!hn}) to the
 * clean-room {@code org/open592/runtime/platform/HostBrowserBridge} runtime surface.
 */
public final class JsObjectMigrationTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "platform.jsobject-bridge";

    private static final String LEGACY_JSOBJECT = "netscape/javascript/JSObject";
    private static final String LEGACY_JSOBJECT_BINARY = "netscape.javascript.JSObject";
    private static final String BRIDGE_INTERNAL = "org/open592/runtime/platform/HostBrowserBridge";
    private static final String BRIDGE_BINARY = "org.open592.runtime.platform.HostBrowserBridge";
    private static final String BRIDGE_GET_WINDOW_DESC = "(Ljava/lang/Object;)L" + BRIDGE_INTERNAL
            + ";";

    /** Creates a new JSObject migration transformer. */
    public JsObjectMigrationTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Redirects netscape/javascript/JSObject invocations and types to"
                + " org/open592/runtime/platform/HostBrowserBridge.";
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
                int callSiteHits = rewriteGetWindowCalls(entry.classNode());

                AtomicInteger remapHits = new AtomicInteger();
                Remapper remapper = new Remapper(Opcodes.ASM9) {
                    @Override
                    public String map(String internalName) {
                        if (LEGACY_JSOBJECT.equals(internalName)) {
                            remapHits.incrementAndGet();
                            return BRIDGE_INTERNAL;
                        }
                        return internalName;
                    }
                };

                ClassNode remapped = new ClassNode(Opcodes.ASM9);
                entry.classNode().accept(new ClassRemapper(remapped, remapper));
                int stringHits = rewriteClassStringLiterals(remapped);
                int classTotal = callSiteHits + remapHits.get() + stringHits;
                if (classTotal > 0) {
                    entry.replaceNode(remapped);
                    totalSites += classTotal;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), totalSites, modified);
    }

    private static int rewriteGetWindowCalls(ClassNode classNode) {
        int hits = 0;
        for (MethodNode method : classNode.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                        && LEGACY_JSOBJECT.equals(call.owner) && "getWindow".equals(call.name)) {
                    call.owner = BRIDGE_INTERNAL;
                    call.desc = BRIDGE_GET_WINDOW_DESC;
                    hits++;
                }
            }
        }
        return hits;
    }

    private static int rewriteClassStringLiterals(ClassNode classNode) {
        int hits = 0;
        for (MethodNode method : classNode.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof LdcInsnNode ldc && LEGACY_JSOBJECT_BINARY.equals(ldc.cst)) {
                    ldc.cst = BRIDGE_BINARY;
                    hits++;
                }
            }
        }
        return hits;
    }
}
