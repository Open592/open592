package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Removes ZKM 4.5.0 exception-obfuscation handlers that catch exceptions only to immediately
 * rethrow the identical exception instance via {@code ATHROW}.
 */
public final class ExceptionObfuscationTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.exception-obfuscation";

    /** Creates a new exception-obfuscation cleaner. */
    public ExceptionObfuscationTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Removes ZKM 4.5.0 synthetic try-catch handlers whose body is a bare ATHROW.";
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
            AbstractInsnNode handlerFirst = DeobInsnUtils.nextReal(block.handler);
            if (handlerFirst != null && handlerFirst.getOpcode() == Opcodes.ATHROW) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }
}
