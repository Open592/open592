package org.open592.pipeline.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;

/**
 * Rewrites the complete removed {@code java/applet/*} type closure (superclasses, interfaces,
 * fields, method descriptors, invocations, casts, generic signatures, and reflective class-name
 * constants) to the clean-room {@code org/open592/runtime/applet/Compat*} types via ASM
 * {@link ClassRemapper}.
 */
public final class AppletMigrationTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "lifecycle.compat-applet";

    private static final Map<String, String> INTERNAL_TYPE_MAPPINGS = Map.of("java/applet/Applet",
            "org/open592/runtime/applet/CompatApplet", "java/applet/AppletStub",
            "org/open592/runtime/applet/CompatAppletStub", "java/applet/AppletContext",
            "org/open592/runtime/applet/CompatAppletContext", "java/applet/AudioClip",
            "org/open592/runtime/applet/CompatAudioClip");

    private static final Map<String, String> BINARY_STRING_MAPPINGS = Map.of("java.applet.Applet",
            "org.open592.runtime.applet.CompatApplet", "java.applet.AppletStub",
            "org.open592.runtime.applet.CompatAppletStub", "java.applet.AppletContext",
            "org.open592.runtime.applet.CompatAppletContext", "java.applet.AudioClip",
            "org.open592.runtime.applet.CompatAudioClip");

    /** Creates a new compatibility applet migration transformer. */
    public AppletMigrationTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Remaps java/applet/Applet, AppletStub, AppletContext, and AudioClip to"
                + " org/open592/runtime/applet/Compat* types.";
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
                AtomicInteger classHits = new AtomicInteger();
                Remapper remapper = new Remapper(Opcodes.ASM9) {
                    @Override
                    public String map(String internalName) {
                        String mapped = INTERNAL_TYPE_MAPPINGS.get(internalName);
                        if (mapped != null) {
                            classHits.incrementAndGet();
                            return mapped;
                        }
                        return internalName;
                    }
                };

                ClassNode remapped = new ClassNode(Opcodes.ASM9);
                entry.classNode().accept(new ClassRemapper(remapped, remapper));
                int stringHits = remapReflectiveClassStrings(remapped);
                int totalClassHits = classHits.get() + stringHits;
                if (totalClassHits > 0) {
                    entry.replaceNode(remapped);
                    totalSites += totalClassHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), totalSites, modified);
    }

    private static int remapReflectiveClassStrings(ClassNode classNode) {
        int hits = 0;
        for (MethodNode method : classNode.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String literal) {
                    String replacement = BINARY_STRING_MAPPINGS.get(literal);
                    if (replacement != null) {
                        ldc.cst = replacement;
                        hits++;
                    }
                }
            }
        }
        return hits;
    }
}
