package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Eliminates unreachable basic blocks, dead/empty try-catch entries, and unreachable exception
 * handlers using ASM {@link Analyzer} with {@link BasicInterpreter}, and ensures every remaining
 * try-catch end label precedes an instruction so Vineflower never miscomputes handler bounds.
 */
public final class DeadCodeTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.dead-code";

    /** Creates a new dead-code elimination transformer. */
    public DeadCodeTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Removes unreachable instructions and dead/empty try-catch blocks via ASM Analyzer.";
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
                    if (!DeobInsnUtils.hasCode(method)) {
                        continue;
                    }
                    classHits += removeDeadCode(entry.internalName(), method);
                }
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    static int removeDeadCode(String ownerInternalName, MethodNode method) {
        int totalRemoved = 0;
        boolean changed;
        do {
            changed = false;
            Frame<BasicValue>[] frames;
            try {
                Analyzer<BasicValue> analyzer = new Analyzer<>(new BasicInterpreter());
                frames = analyzer.analyze(ownerInternalName, method);
            } catch (AnalyzerException exception) {
                throw new IllegalStateException("Dead-code analysis failed on " + ownerInternalName
                        + "." + method.name + method.desc + ": " + exception.getMessage(),
                        exception);
            }

            List<AbstractInsnNode> toRemove = new ArrayList<>();
            int index = 0;
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                Frame<BasicValue> frame = index < frames.length ? frames[index] : null;
                index++;
                if (frame != null || insn instanceof LabelNode) {
                    continue;
                }
                toRemove.add(insn);
            }
            for (AbstractInsnNode dead : toRemove) {
                method.instructions.remove(dead);
                totalRemoved++;
                changed = true;
            }

            Iterator<TryCatchBlockNode> blockIterator = method.tryCatchBlocks.iterator();
            while (blockIterator.hasNext()) {
                TryCatchBlockNode block = blockIterator.next();
                if (DeobInsnUtils.isTryCatchBodyEmpty(block)
                        || DeobInsnUtils.nextReal(block.handler) == null) {
                    blockIterator.remove();
                    totalRemoved++;
                    changed = true;
                }
            }
        } while (changed);

        boolean needsTrailingNop = false;
        for (TryCatchBlockNode block : method.tryCatchBlocks) {
            if (DeobInsnUtils.nextReal(block.end) == null) {
                needsTrailingNop = true;
                break;
            }
        }
        if (needsTrailingNop) {
            method.instructions.add(new InsnNode(Opcodes.NOP));
        }

        return totalRemoved;
    }
}
