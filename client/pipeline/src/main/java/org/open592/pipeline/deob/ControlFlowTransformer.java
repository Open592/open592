package org.open592.pipeline.deob;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Reorders ZKM-scrambled basic blocks into scope-aware depth-first order while preserving exact
 * fallthrough semantics, jump/switch targets, and exception-table coverage and priority order.
 */
public final class ControlFlowTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.control-flow";

    private static final class BasicBlock {

        private final int originalIndex;
        private final LabelNode entryLabel;
        private final List<AbstractInsnNode> instructions = new ArrayList<>();
        private final BitSet activeTryCatches = new BitSet();
        private final List<Integer> normalSuccessors = new ArrayList<>();
        private int fallthroughTarget = -1;

        private BasicBlock(int originalIndex, LabelNode entryLabel) {
            this.originalIndex = originalIndex;
            this.entryLabel = entryLabel;
        }
    }

    /** Creates a new control-flow linearization transformer. */
    public ControlFlowTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Reorders ZKM-scrambled basic blocks into clean DFS order preserving exception"
                + " ranges and fallthrough semantics.";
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
                    if (reorderMethod(method)) {
                        classHits++;
                    }
                }
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static boolean reorderMethod(MethodNode method) {
        if (method.instructions.size() == 0) {
            return false;
        }

        List<AbstractInsnNode> flat = new ArrayList<>(method.instructions.size());
        IdentityHashMap<AbstractInsnNode, Integer> positionOf = new IdentityHashMap<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn.getType() == AbstractInsnNode.FRAME) {
                continue;
            }
            positionOf.put(insn, flat.size());
            flat.add(insn);
        }
        if (flat.isEmpty()) {
            return false;
        }

        Set<LabelNode> boundaryLabels = new HashSet<>();
        Set<LabelNode> referencedJumpTargets = new HashSet<>();
        for (AbstractInsnNode insn : flat) {
            if (insn instanceof JumpInsnNode jump) {
                boundaryLabels.add(jump.label);
                referencedJumpTargets.add(jump.label);
            } else if (insn instanceof TableSwitchInsnNode tableSwitch) {
                boundaryLabels.add(tableSwitch.dflt);
                referencedJumpTargets.add(tableSwitch.dflt);
                boundaryLabels.addAll(tableSwitch.labels);
                referencedJumpTargets.addAll(tableSwitch.labels);
            } else if (insn instanceof LookupSwitchInsnNode lookupSwitch) {
                boundaryLabels.add(lookupSwitch.dflt);
                referencedJumpTargets.add(lookupSwitch.dflt);
                boundaryLabels.addAll(lookupSwitch.labels);
                referencedJumpTargets.addAll(lookupSwitch.labels);
            }
        }
        for (TryCatchBlockNode tc : method.tryCatchBlocks) {
            boundaryLabels.add(tc.start);
            boundaryLabels.add(tc.end);
            boundaryLabels.add(tc.handler);
            referencedJumpTargets.add(tc.handler);
        }

        int lastRealIndex = -1;
        for (int i = flat.size() - 1; i >= 0; i--) {
            if (!DeobInsnUtils.isMetadata(flat.get(i))) {
                lastRealIndex = i;
                break;
            }
        }
        if (lastRealIndex < 0) {
            return false;
        }

        for (LabelNode target : referencedJumpTargets) {
            Integer pos = positionOf.get(target);
            if (pos == null || pos > lastRealIndex) {
                return false;
            }
        }

        List<BasicBlock> blocks = new ArrayList<>();
        IdentityHashMap<LabelNode, Integer> labelToBlock = new IdentityHashMap<>();
        BasicBlock current = null;
        boolean startNewBlock = true;

        for (int i = 0; i <= lastRealIndex; i++) {
            AbstractInsnNode insn = flat.get(i);
            if (insn instanceof LabelNode label) {
                if (!startNewBlock && current != null && boundaryLabels.contains(label)
                        && hasRealInstruction(current)) {
                    startNewBlock = true;
                }
                if (startNewBlock) {
                    current = new BasicBlock(blocks.size(), new LabelNode());
                    blocks.add(current);
                    startNewBlock = false;
                }
                current.instructions.add(label);
                labelToBlock.put(label, current.originalIndex);
                continue;
            }
            if (startNewBlock) {
                current = new BasicBlock(blocks.size(), new LabelNode());
                blocks.add(current);
                startNewBlock = false;
            }
            current.instructions.add(insn);
            int opcode = insn.getOpcode();
            if (DeobInsnUtils.isUnconditionalTerminator(opcode)
                    || DeobInsnUtils.isConditionalJump(opcode)) {
                startNewBlock = true;
            }
        }

        if (blocks.size() <= 1) {
            return false;
        }

        int tryCatchCount = method.tryCatchBlocks.size();
        int[] tcStartPos = new int[tryCatchCount];
        int[] tcEndPos = new int[tryCatchCount];
        for (int k = 0; k < tryCatchCount; k++) {
            TryCatchBlockNode tc = method.tryCatchBlocks.get(k);
            Integer s = positionOf.get(tc.start);
            Integer e = positionOf.get(tc.end);
            if (s == null || e == null || s > e) {
                return false;
            }
            tcStartPos[k] = s;
            tcEndPos[k] = e;
        }

        for (BasicBlock block : blocks) {
            AbstractInsnNode firstReal = firstRealInBlock(block);
            if (firstReal != null) {
                int p = positionOf.get(firstReal);
                for (int k = 0; k < tryCatchCount; k++) {
                    if (p >= tcStartPos[k] && p < tcEndPos[k]) {
                        block.activeTryCatches.set(k);
                    }
                }
            }
            wireSuccessors(block, blocks.size(), labelToBlock);
        }

        List<Integer> ordered = computeScopeAwareOrder(blocks, method.tryCatchBlocks, labelToBlock);
        if (isIdentityOrder(ordered, blocks.size())) {
            return false;
        }

        rebuildMethod(method, blocks, ordered);
        return true;
    }

    private static void wireSuccessors(BasicBlock block, int totalBlocks,
            IdentityHashMap<LabelNode, Integer> labelToBlock) {
        AbstractInsnNode lastReal = lastRealInBlock(block);
        if (lastReal == null) {
            if (block.originalIndex + 1 < totalBlocks) {
                block.fallthroughTarget = block.originalIndex + 1;
                block.normalSuccessors.add(block.fallthroughTarget);
            }
            return;
        }

        int opcode = lastReal.getOpcode();
        if (opcode == Opcodes.GOTO && lastReal instanceof JumpInsnNode jump) {
            Integer target = labelToBlock.get(jump.label);
            if (target != null) {
                block.normalSuccessors.add(target);
            }
        } else if (DeobInsnUtils.isConditionalJump(opcode)
                && lastReal instanceof JumpInsnNode jump) {
            if (block.originalIndex + 1 < totalBlocks) {
                block.fallthroughTarget = block.originalIndex + 1;
                block.normalSuccessors.add(block.fallthroughTarget);
            }
            Integer target = labelToBlock.get(jump.label);
            if (target != null && !block.normalSuccessors.contains(target)) {
                block.normalSuccessors.add(target);
            }
        } else if (lastReal instanceof TableSwitchInsnNode tableSwitch) {
            for (LabelNode label : tableSwitch.labels) {
                Integer target = labelToBlock.get(label);
                if (target != null && !block.normalSuccessors.contains(target)) {
                    block.normalSuccessors.add(target);
                }
            }
            Integer dflt = labelToBlock.get(tableSwitch.dflt);
            if (dflt != null && !block.normalSuccessors.contains(dflt)) {
                block.normalSuccessors.add(dflt);
            }
        } else if (lastReal instanceof LookupSwitchInsnNode lookupSwitch) {
            for (LabelNode label : lookupSwitch.labels) {
                Integer target = labelToBlock.get(label);
                if (target != null && !block.normalSuccessors.contains(target)) {
                    block.normalSuccessors.add(target);
                }
            }
            Integer dflt = labelToBlock.get(lookupSwitch.dflt);
            if (dflt != null && !block.normalSuccessors.contains(dflt)) {
                block.normalSuccessors.add(dflt);
            }
        } else if (!DeobInsnUtils.isUnconditionalTerminator(opcode)) {
            if (block.originalIndex + 1 < totalBlocks) {
                block.fallthroughTarget = block.originalIndex + 1;
                block.normalSuccessors.add(block.fallthroughTarget);
            }
        }
    }

    private static List<Integer> computeScopeAwareOrder(List<BasicBlock> blocks,
            List<TryCatchBlockNode> tryCatches, IdentityHashMap<LabelNode, Integer> labelToBlock) {
        List<Integer> order = new ArrayList<>(blocks.size());
        boolean[] visited = new boolean[blocks.size()];

        dfsFrom(0, blocks, visited, order);

        boolean addedHandler = true;
        while (addedHandler) {
            addedHandler = false;
            for (int k = 0; k < tryCatches.size(); k++) {
                boolean bodyVisited = false;
                for (int blockId : order) {
                    if (blocks.get(blockId).activeTryCatches.get(k)) {
                        bodyVisited = true;
                        break;
                    }
                }
                if (!bodyVisited) {
                    continue;
                }
                Integer handlerBlock = labelToBlock.get(tryCatches.get(k).handler);
                if (handlerBlock != null && !visited[handlerBlock]) {
                    dfsFrom(handlerBlock, blocks, visited, order);
                    addedHandler = true;
                }
            }
        }

        return order;
    }

    private static void dfsFrom(int startBlock, List<BasicBlock> blocks, boolean[] visited,
            List<Integer> order) {
        Deque<Integer> stack = new ArrayDeque<>();
        stack.push(startBlock);

        while (!stack.isEmpty()) {
            int currentId = stack.pop();
            if (visited[currentId]) {
                continue;
            }
            visited[currentId] = true;
            order.add(currentId);

            BasicBlock current = blocks.get(currentId);
            List<Integer> sameScope = new ArrayList<>();
            List<Integer> otherScope = new ArrayList<>();
            for (int succ : current.normalSuccessors) {
                if (visited[succ]) {
                    continue;
                }
                if (blocks.get(succ).activeTryCatches.equals(current.activeTryCatches)) {
                    sameScope.add(succ);
                } else {
                    otherScope.add(succ);
                }
            }

            for (int i = otherScope.size() - 1; i >= 0; i--) {
                stack.push(otherScope.get(i));
            }
            for (int i = sameScope.size() - 1; i >= 0; i--) {
                stack.push(sameScope.get(i));
            }
        }
    }

    private static void rebuildMethod(MethodNode method, List<BasicBlock> blocks,
            List<Integer> ordered) {
        List<TryCatchBlockNode> originalTryCatches = new ArrayList<>(method.tryCatchBlocks);
        InsnList rebuilt = new InsnList();
        int count = ordered.size();
        LabelNode[] blockStarts = new LabelNode[count];
        LabelNode[] blockEnds = new LabelNode[count];

        for (int pos = 0; pos < count; pos++) {
            BasicBlock block = blocks.get(ordered.get(pos));
            LabelNode startLabel = block.entryLabel;
            LabelNode endLabel = new LabelNode();
            blockStarts[pos] = startLabel;
            blockEnds[pos] = endLabel;

            rebuilt.add(startLabel);
            for (AbstractInsnNode insn : block.instructions) {
                method.instructions.remove(insn);
                rebuilt.add(insn);
            }
            if (block.fallthroughTarget >= 0) {
                int nextBlockId = pos + 1 < count ? ordered.get(pos + 1) : -1;
                if (nextBlockId != block.fallthroughTarget) {
                    rebuilt.add(new JumpInsnNode(Opcodes.GOTO,
                            blocks.get(block.fallthroughTarget).entryLabel));
                }
            }
            rebuilt.add(endLabel);
        }

        List<TryCatchBlockNode> rebuiltTryCatches = new ArrayList<>();

        for (int k = 0; k < originalTryCatches.size(); k++) {
            TryCatchBlockNode original = originalTryCatches.get(k);
            int runStart = -1;
            for (int pos = 0; pos < count; pos++) {
                boolean covered = blocks.get(ordered.get(pos)).activeTryCatches.get(k);
                if (covered && runStart < 0) {
                    runStart = pos;
                } else if (!covered && runStart >= 0) {
                    rebuiltTryCatches.add(new TryCatchBlockNode(blockStarts[runStart],
                            blockEnds[pos - 1], original.handler, original.type));
                    runStart = -1;
                }
            }
            if (runStart >= 0) {
                rebuiltTryCatches.add(new TryCatchBlockNode(blockStarts[runStart],
                        blockEnds[count - 1], original.handler, original.type));
            }
        }

        method.instructions.clear();
        method.instructions.add(rebuilt);
        method.tryCatchBlocks.clear();
        method.tryCatchBlocks.addAll(rebuiltTryCatches);
        if (method.localVariables != null) {
            method.localVariables.clear();
        }
    }

    private static boolean isIdentityOrder(List<Integer> ordered, int totalBlocks) {
        if (ordered.size() != totalBlocks) {
            return false;
        }
        for (int i = 0; i < totalBlocks; i++) {
            if (ordered.get(i) != i) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasRealInstruction(BasicBlock block) {
        return firstRealInBlock(block) != null;
    }

    private static AbstractInsnNode firstRealInBlock(BasicBlock block) {
        for (AbstractInsnNode insn : block.instructions) {
            if (!DeobInsnUtils.isMetadata(insn)) {
                return insn;
            }
        }
        return null;
    }

    private static AbstractInsnNode lastRealInBlock(BasicBlock block) {
        for (int i = block.instructions.size() - 1; i >= 0; i--) {
            AbstractInsnNode insn = block.instructions.get(i);
            if (!DeobInsnUtils.isMetadata(insn)) {
                return insn;
            }
        }
        return null;
    }
}
