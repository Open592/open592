package org.open592.pipeline.mapping;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.ParameterNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;

/**
 * Sound bytecode rewriter that permutes and/or drops parameters on methods and constructors while
 * preserving exact JLS §15.12.4.2 evaluation order, updating local variable slots,
 * {@code LocalVariableTable}, {@code MethodParameters}, and every call site across a
 * {@link Library}.
 */
public final class ParameterRewriter {

    /**
     * Target parameter rewrite plan describing a method or constructor signature transformation.
     *
     * @param owner declaring class internal name
     * @param name method name (or {@code "<init>"})
     * @param oldDescriptor original JVM method descriptor
     * @param newDescriptor target JVM method descriptor
     * @param oldIndexForNewPos list of length {@code newArgCount} mapping each new parameter
     *            position to its original zero-based parameter index
     * @param virtual whether calls resolve through virtual/interface dispatch across subclasses
     */
    public record RewritePlan(String owner, String name, String oldDescriptor, String newDescriptor,
            List<Integer> oldIndexForNewPos, boolean virtual) {

        /**
         * Validates and defensively copies {@code oldIndexForNewPos}.
         *
         * @param owner declaring owner
         * @param name method name
         * @param oldDescriptor original descriptor
         * @param newDescriptor target descriptor
         * @param oldIndexForNewPos mapping from new parameter index to old parameter index
         * @param virtual whether dispatch is virtual
         */
        public RewritePlan {
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(oldDescriptor, "oldDescriptor");
            Objects.requireNonNull(newDescriptor, "newDescriptor");
            oldIndexForNewPos = List
                    .copyOf(Objects.requireNonNull(oldIndexForNewPos, "oldIndexForNewPos"));
        }
    }

    private record CallKey(String owner, String name, String desc) {
    }

    private ParameterRewriter() {
    }

    /**
     * Builds the target JVM method descriptor from {@code oldDescriptor} and
     * {@code oldIndexForNewPos}.
     *
     * @param oldDescriptor original method descriptor
     * @param oldIndexForNewPos original indices retained in target order
     * @return target method descriptor
     */
    public static String buildNewDescriptor(String oldDescriptor, List<Integer> oldIndexForNewPos) {
        Type[] oldArgs = Type.getArgumentTypes(oldDescriptor);
        Type ret = Type.getReturnType(oldDescriptor);
        Type[] newArgs = new Type[oldIndexForNewPos.size()];
        for (int i = 0; i < oldIndexForNewPos.size(); i++) {
            newArgs[i] = oldArgs[oldIndexForNewPos.get(i)];
        }
        return Type.getMethodDescriptor(ret, newArgs);
    }

    /**
     * Applies all {@code plans} across {@code library}, rewriting target method/constructor bodies
     * and every matching call site while preserving evaluation order and local variable metadata.
     *
     * @param library mutable library
     * @param plans non-empty list of parameter rewrite plans
     * @param modifiedClasses collector for qualified class IDs modified by this pass
     * @return total declaration and call-site rewrites performed
     */
    public static int apply(Library library, List<RewritePlan> plans,
            List<String> modifiedClasses) {
        Objects.requireNonNull(library, "library");
        Objects.requireNonNull(plans, "plans");
        Objects.requireNonNull(modifiedClasses, "modifiedClasses");
        if (plans.isEmpty()) {
            return 0;
        }

        Map<CallKey, RewritePlan> exactPlans = new HashMap<>();
        Map<CallKey, RewritePlan> virtualPlans = new HashMap<>();
        for (RewritePlan plan : plans) {
            CallKey key = new CallKey(plan.owner(), plan.name(), plan.oldDescriptor());
            exactPlans.put(key, plan);
            if (plan.virtual()) {
                virtualPlans.put(key, plan);
            }
        }

        Map<String, List<String>> supersByClass = buildSuperMap(library);
        Set<CallKey> pureStaticHelpers = collectPureStaticIntHelpers(library);
        Set<String> modifiedSet = new LinkedHashSet<>();
        int totalSites = 0;

        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            int classHits = 0;
            for (MethodNode method : classNode.methods) {
                if (method.instructions.size() == 0) {
                    continue;
                }
                classHits += rewriteCallSitesInMethod(library, classNode.name, method, exactPlans,
                        virtualPlans, supersByClass, pureStaticHelpers);
            }
            if (classHits > 0) {
                totalSites += classHits;
                modifiedSet.add(entry.qualifiedId());
            }
        }

        for (RewritePlan plan : plans) {
            if (!library.contains(plan.owner())) {
                continue;
            }
            ClassEntry entry = library.require(plan.owner());
            MethodNode method = MappingValidator.findMethod(entry.classNode(), plan.name(),
                    plan.oldDescriptor());
            if (method == null) {
                continue;
            }
            rewriteMethodSignatureAndBody(method, plan.oldDescriptor(), plan.newDescriptor(),
                    toIntArray(plan.oldIndexForNewPos()));
            totalSites++;
            modifiedSet.add(entry.qualifiedId());
        }

        for (String id : modifiedSet) {
            if (!modifiedClasses.contains(id)) {
                modifiedClasses.add(id);
            }
        }
        return totalSites;
    }

    /**
     * Rewrites a single method or constructor's descriptor, local variable slot indices,
     * {@code LocalVariableTable}, and {@code MethodParameters} according to
     * {@code oldIndexForNewPos}.
     *
     * @param method method or constructor node to rewrite
     * @param oldDescriptor original descriptor
     * @param newDescriptor target descriptor
     * @param oldIndexForNewPos mapping from new parameter index to old parameter index
     */
    public static void rewriteMethodSignatureAndBody(MethodNode method, String oldDescriptor,
            String newDescriptor, int[] oldIndexForNewPos) {
        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
        Type[] oldArgs = Type.getArgumentTypes(oldDescriptor);
        Type[] newArgs = Type.getArgumentTypes(newDescriptor);

        int[] oldSlotOfParam = new int[oldArgs.length];
        int oldParamSlots = isStatic ? 0 : 1;
        for (int i = 0; i < oldArgs.length; i++) {
            oldSlotOfParam[i] = oldParamSlots;
            oldParamSlots += oldArgs[i].getSize();
        }

        int[] newSlotOfNewParam = new int[newArgs.length];
        int newParamSlots = isStatic ? 0 : 1;
        for (int i = 0; i < newArgs.length; i++) {
            newSlotOfNewParam[i] = newParamSlots;
            newParamSlots += newArgs[i].getSize();
        }

        int[] newPosForOld = new int[oldArgs.length];
        for (int i = 0; i < oldArgs.length; i++) {
            newPosForOld[i] = -1;
        }
        for (int j = 0; j < oldIndexForNewPos.length; j++) {
            newPosForOld[oldIndexForNewPos[j]] = j;
        }

        int maxOldLocalSlot = oldParamSlots;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof VarInsnNode varInsn) {
                int slotEnd = varInsn.var + slotWidthForVarOpcode(varInsn.getOpcode());
                if (slotEnd > maxOldLocalSlot) {
                    maxOldLocalSlot = slotEnd;
                }
            } else if (insn instanceof IincInsnNode iinc) {
                if (iinc.var + 1 > maxOldLocalSlot) {
                    maxOldLocalSlot = iinc.var + 1;
                }
            }
        }

        int localDelta = newParamSlots - oldParamSlots;
        int nextScratchSlot = Math.max(newParamSlots, maxOldLocalSlot + localDelta);

        Map<Integer, Integer> slotMap = new HashMap<>();
        if (!isStatic) {
            slotMap.put(0, 0);
        }
        Set<Integer> droppedOldSlots = new HashSet<>();
        for (int oldIdx = 0; oldIdx < oldArgs.length; oldIdx++) {
            int oldSlot = oldSlotOfParam[oldIdx];
            int newPos = newPosForOld[oldIdx];
            if (newPos >= 0) {
                slotMap.put(oldSlot, newSlotOfNewParam[newPos]);
            } else {
                droppedOldSlots.add(oldSlot);
                slotMap.put(oldSlot, nextScratchSlot);
                nextScratchSlot += oldArgs[oldIdx].getSize();
            }
        }

        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof VarInsnNode varInsn) {
                varInsn.var = remapSlot(varInsn.var, oldParamSlots, localDelta, slotMap);
            } else if (insn instanceof IincInsnNode iinc) {
                iinc.var = remapSlot(iinc.var, oldParamSlots, localDelta, slotMap);
            }
        }

        if (method.localVariables != null && !method.localVariables.isEmpty()) {
            List<LocalVariableNode> updatedLocals = new ArrayList<>(method.localVariables.size());
            for (LocalVariableNode lv : method.localVariables) {
                if (droppedOldSlots.contains(lv.index)) {
                    continue;
                }
                lv.index = remapSlot(lv.index, oldParamSlots, localDelta, slotMap);
                updatedLocals.add(lv);
            }
            method.localVariables = updatedLocals;
        }

        if (method.parameters != null && method.parameters.size() == oldArgs.length) {
            List<ParameterNode> updatedParams = new ArrayList<>(oldIndexForNewPos.length);
            for (int oldIdx : oldIndexForNewPos) {
                ParameterNode original = method.parameters.get(oldIdx);
                updatedParams.add(new ParameterNode(original.name, original.access));
            }
            method.parameters = updatedParams;
        }

        method.desc = newDescriptor;
        method.maxLocals = Math.max(nextScratchSlot, newParamSlots);
    }

    private static int remapSlot(int oldSlot, int oldParamSlots, int localDelta,
            Map<Integer, Integer> slotMap) {
        Integer mapped = slotMap.get(oldSlot);
        if (mapped != null) {
            return mapped;
        }
        return oldSlot >= oldParamSlots ? oldSlot + localDelta : oldSlot;
    }

    private static int rewriteCallSitesInMethod(Library library, String callerOwner,
            MethodNode caller, Map<CallKey, RewritePlan> exactPlans,
            Map<CallKey, RewritePlan> virtualPlans, Map<String, List<String>> supersByClass,
            Set<CallKey> pureStaticHelpers) {
        List<MethodInsnNode> targetCalls = new ArrayList<>();
        List<RewritePlan> targetPlans = new ArrayList<>();
        boolean hasAnyDrop = false;
        for (AbstractInsnNode insn = caller.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof MethodInsnNode call) {
                RewritePlan plan = resolvePlanForCall(library, call, exactPlans, virtualPlans,
                        supersByClass);
                if (plan != null) {
                    targetCalls.add(call);
                    targetPlans.add(plan);
                    int oldLen = Type.getArgumentTypes(plan.oldDescriptor()).length;
                    int[] order = toIntArray(plan.oldIndexForNewPos());
                    if (order.length < oldLen && isStrictlyIncreasing(order)) {
                        hasAnyDrop = true;
                    }
                }
            }
        }
        if (targetCalls.isEmpty()) {
            return 0;
        }

        Frame<SourceValue>[] sharedFrames = null;
        IdentityHashMap<AbstractInsnNode, Integer> sharedConsumers = null;
        IdentityHashMap<AbstractInsnNode, Integer> sharedIndexMap = null;
        if (hasAnyDrop) {
            try {
                caller.maxStack = Math.max(caller.maxStack + 16, 32);
                sharedFrames = new Analyzer<>(new SourceInterpreter()).analyze(callerOwner, caller);
                sharedConsumers = countSourceConsumers(caller, sharedFrames);
                sharedIndexMap = buildInsnIndexMap(caller.instructions);
            } catch (AnalyzerException ignored) {
                sharedFrames = null;
            }
        }

        int rewritten = 0;
        Set<AbstractInsnNode> pendingDeletes = CollectionsNewIdentitySet();
        List<Integer> fallbackIndices = new ArrayList<>();

        for (int i = 0; i < targetCalls.size(); i++) {
            MethodInsnNode call = targetCalls.get(i);
            RewritePlan plan = targetPlans.get(i);
            Type[] oldArgs = Type.getArgumentTypes(plan.oldDescriptor());
            int[] oldIdxForNew = toIntArray(plan.oldIndexForNewPos());
            if (oldArgs.length == 0) {
                call.desc = plan.newDescriptor();
                rewritten++;
                continue;
            }
            if (sharedFrames != null && oldIdxForNew.length < oldArgs.length
                    && isStrictlyIncreasing(oldIdxForNew)
                    && tryPlanPureDropFromSnapshot(call, oldArgs, oldIdxForNew, sharedFrames,
                            sharedConsumers, sharedIndexMap, pureStaticHelpers, pendingDeletes)) {
                call.desc = plan.newDescriptor();
                rewritten++;
                continue;
            }
            fallbackIndices.add(i);
        }

        Set<Integer> droppedLoadSlots = new HashSet<>();
        for (AbstractInsnNode dead : pendingDeletes) {
            if (dead instanceof VarInsnNode load && isLoadOpcode(load.getOpcode())) {
                droppedLoadSlots.add(load.var);
            }
            caller.instructions.remove(dead);
        }
        cleanupDeadPureLocalStores(caller, droppedLoadSlots);

        for (int idx : fallbackIndices) {
            MethodInsnNode call = targetCalls.get(idx);
            RewritePlan plan = targetPlans.get(idx);
            rewriteSingleCallSite(callerOwner, caller, call, plan, pureStaticHelpers);
            rewritten++;
        }
        return rewritten;
    }

    /**
     * Collapses single-use scratch local spills left behind by call-site parameter rewrites when
     * the spilled value slices commute safely without changing observable evaluation order.
     *
     * @param library mutable library
     * @param modifiedClasses collector for qualified class IDs modified by this pass
     * @return total spill-collapse rewrites performed
     */
    public static int collapsePureSpillSwaps(Library library, List<String> modifiedClasses) {
        Objects.requireNonNull(library, "library");
        Objects.requireNonNull(modifiedClasses, "modifiedClasses");

        Set<CallKey> pureStaticHelpers = collectPureStaticIntHelpers(library);
        int totalSites = 0;

        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            int classHits = 0;
            for (MethodNode method : classNode.methods) {
                if (method.instructions.size() == 0) {
                    continue;
                }
                classHits += collapseSpillsInMethod(library, method, pureStaticHelpers);
            }
            if (classHits > 0) {
                totalSites += classHits;
                if (!modifiedClasses.contains(entry.qualifiedId())) {
                    modifiedClasses.add(entry.qualifiedId());
                }
            }
        }
        return totalSites;
    }

    private static boolean tryPlanPureDropFromSnapshot(MethodInsnNode call, Type[] oldArgs,
            int[] oldIdxForNew, Frame<SourceValue>[] frames,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts,
            IdentityHashMap<AbstractInsnNode, Integer> indexMap, Set<CallKey> pureStaticHelpers,
            Set<AbstractInsnNode> pendingDeletes) {
        Integer callIdx = indexMap.get(call);
        if (callIdx == null || callIdx < 0 || callIdx >= frames.length || frames[callIdx] == null) {
            return false;
        }
        Frame<SourceValue> frame = frames[callIdx];
        int stackSize = frame.getStackSize();
        if (stackSize < oldArgs.length) {
            return false;
        }
        boolean[] kept = new boolean[oldArgs.length];
        for (int idx : oldIdxForNew) {
            kept[idx] = true;
        }
        Set<AbstractInsnNode> localDeletes = CollectionsNewIdentitySet();
        int firstArgStackIdx = stackSize - oldArgs.length;
        for (int argIdx = 0; argIdx < oldArgs.length; argIdx++) {
            if (kept[argIdx]) {
                continue;
            }
            SourceValue argVal = frame.getStack(firstArgStackIdx + argIdx);
            if (!collectPureProducerTreeIndexed(argVal, frames, consumerCounts, indexMap,
                    pureStaticHelpers, pendingDeletes, localDeletes)) {
                return false;
            }
        }
        pendingDeletes.addAll(localDeletes);
        return true;
    }

    private static boolean collectPureProducerTreeIndexed(SourceValue value,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> consumerCounts,
            IdentityHashMap<AbstractInsnNode, Integer> indexMap, Set<CallKey> pureStaticHelpers,
            Set<AbstractInsnNode> alreadyDeleted, Set<AbstractInsnNode> collected) {
        if (value == null || value.insns == null || value.insns.size() != 1) {
            return false;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        if (alreadyDeleted.contains(producer)) {
            return false;
        }
        if (collected.contains(producer)) {
            return true;
        }
        if (consumerCounts.getOrDefault(producer, 0) > 1) {
            return false;
        }
        int inputs;
        if (isStrictlyPureExpressionInsn(producer)) {
            inputs = pureInsnInputCount(producer.getOpcode());
        } else if (producer instanceof MethodInsnNode helperCall
                && helperCall.getOpcode() == Opcodes.INVOKESTATIC && pureStaticHelpers.contains(
                        new CallKey(helperCall.owner, helperCall.name, helperCall.desc))) {
            inputs = Type.getArgumentTypes(helperCall.desc).length;
        } else {
            return false;
        }
        Integer prodIdx = indexMap.get(producer);
        if (inputs < 0 || prodIdx == null || prodIdx < 0 || prodIdx >= frames.length
                || frames[prodIdx] == null) {
            return false;
        }
        Frame<SourceValue> prodFrame = frames[prodIdx];
        if (prodFrame.getStackSize() < inputs) {
            return false;
        }
        collected.add(producer);
        for (int i = 0; i < inputs; i++) {
            SourceValue inputVal = prodFrame.getStack(prodFrame.getStackSize() - inputs + i);
            if (!collectPureProducerTreeIndexed(inputVal, frames, consumerCounts, indexMap,
                    pureStaticHelpers, alreadyDeleted, collected)) {
                return false;
            }
        }
        return true;
    }

    private static IdentityHashMap<AbstractInsnNode, Integer> buildInsnIndexMap(InsnList list) {
        IdentityHashMap<AbstractInsnNode, Integer> map = new IdentityHashMap<>(list.size());
        int idx = 0;
        for (AbstractInsnNode cursor = list.getFirst(); cursor != null; cursor = cursor.getNext()) {
            map.put(cursor, idx++);
        }
        return map;
    }

    private static void rewriteSingleCallSite(String callerOwner, MethodNode caller,
            MethodInsnNode call, RewritePlan plan, Set<CallKey> pureStaticHelpers) {
        Type[] oldArgs = Type.getArgumentTypes(plan.oldDescriptor());
        int[] oldIdxForNew = toIntArray(plan.oldIndexForNewPos());
        if (oldArgs.length == 0) {
            call.desc = plan.newDescriptor();
            return;
        }

        boolean orderPreserved = isStrictlyIncreasing(oldIdxForNew);
        if (orderPreserved && oldIdxForNew.length < oldArgs.length) {
            if (tryPureDropCallSite(callerOwner, caller, call, oldArgs, oldIdxForNew,
                    plan.newDescriptor(), pureStaticHelpers)) {
                return;
            }
        } else if (!orderPreserved && oldIdxForNew.length == oldArgs.length) {
            if (tryPureReorderCallSite(caller, call, oldArgs, oldIdxForNew, plan.newDescriptor())) {
                return;
            }
        }

        rewriteCallSiteWithTemps(caller, call, oldArgs, oldIdxForNew, plan.newDescriptor());
    }

    private static boolean tryPureDropCallSite(String callerOwner, MethodNode caller,
            MethodInsnNode call, Type[] oldArgs, int[] oldIdxForNew, String newDesc,
            Set<CallKey> pureStaticHelpers) {
        Frame<SourceValue>[] frames;
        try {
            caller.maxStack = Math.max(caller.maxStack + 16, 32);
            frames = new Analyzer<>(new SourceInterpreter()).analyze(callerOwner, caller);
        } catch (AnalyzerException ignored) {
            return false;
        }

        int callIdx = indexOfInsn(caller.instructions, call);
        if (callIdx < 0 || callIdx >= frames.length || frames[callIdx] == null) {
            return false;
        }
        Frame<SourceValue> frame = frames[callIdx];
        int stackSize = frame.getStackSize();
        if (stackSize < oldArgs.length) {
            return false;
        }

        boolean[] kept = new boolean[oldArgs.length];
        for (int idx : oldIdxForNew) {
            kept[idx] = true;
        }

        IdentityHashMap<AbstractInsnNode, Integer> consumerCounts = countSourceConsumers(caller,
                frames);
        Set<AbstractInsnNode> toDelete = CollectionsNewIdentitySet();
        int firstArgStackIdx = stackSize - oldArgs.length;

        for (int argIdx = 0; argIdx < oldArgs.length; argIdx++) {
            if (kept[argIdx]) {
                continue;
            }
            SourceValue argVal = frame.getStack(firstArgStackIdx + argIdx);
            if (!collectPureProducerTree(argVal, caller.instructions, frames, consumerCounts,
                    pureStaticHelpers, toDelete, call)) {
                return false;
            }
        }

        Set<Integer> droppedLoadSlots = new HashSet<>();
        for (AbstractInsnNode dead : toDelete) {
            if (dead instanceof VarInsnNode load && isLoadOpcode(load.getOpcode())) {
                droppedLoadSlots.add(load.var);
            }
            caller.instructions.remove(dead);
        }
        cleanupDeadPureLocalStores(caller, droppedLoadSlots);
        call.desc = newDesc;
        return true;
    }

    private static void cleanupDeadPureLocalStores(MethodNode caller, Set<Integer> candidateSlots) {
        if (candidateSlots.isEmpty()) {
            return;
        }
        Set<Integer> pending = new HashSet<>(candidateSlots);
        while (!pending.isEmpty()) {
            Set<Integer> readSlots = new HashSet<>();
            for (AbstractInsnNode insn = caller.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof VarInsnNode v && isLoadOpcode(v.getOpcode())) {
                    readSlots.add(v.var);
                } else if (insn instanceof IincInsnNode ii) {
                    readSlots.add(ii.var);
                }
            }
            pending.removeAll(readSlots);
            if (pending.isEmpty()) {
                return;
            }
            Set<Integer> nextPending = new HashSet<>();
            List<AbstractInsnNode> stores = new ArrayList<>();
            for (AbstractInsnNode insn = caller.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof VarInsnNode store && isStoreOpcode(store.getOpcode())
                        && pending.contains(store.var)) {
                    stores.add(store);
                }
            }
            for (AbstractInsnNode storeNode : stores) {
                if (storeNode.getPrevious() == null && storeNode.getNext() == null
                        && !storeNode.equals(caller.instructions.getFirst())) {
                    continue;
                }
                List<List<AbstractInsnNode>> slices = sliceContiguousValuesBefore(storeNode, 1);
                if (slices == null || slices.isEmpty()) {
                    continue;
                }
                List<AbstractInsnNode> valueSlice = slices.get(0);
                if (!isStrictlyPureSlice(valueSlice)) {
                    continue;
                }
                for (AbstractInsnNode dead : valueSlice) {
                    if (dead instanceof VarInsnNode load && isLoadOpcode(load.getOpcode())) {
                        nextPending.add(load.var);
                    }
                    caller.instructions.remove(dead);
                }
                caller.instructions.remove(storeNode);
            }
            pending = nextPending;
        }
    }

    private static boolean collectPureProducerTree(SourceValue value, InsnList insns,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> consumerCounts,
            Set<CallKey> pureStaticHelpers, Set<AbstractInsnNode> collected,
            AbstractInsnNode allowedConsumer) {
        if (value == null || value.insns == null || value.insns.size() != 1) {
            return false;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        if (collected.contains(producer)) {
            return true;
        }
        int consumers = consumerCounts.getOrDefault(producer, 0);
        if (consumers > 1) {
            return false;
        }
        int inputs;
        if (isStrictlyPureExpressionInsn(producer)) {
            inputs = pureInsnInputCount(producer.getOpcode());
        } else if (producer instanceof MethodInsnNode helperCall
                && helperCall.getOpcode() == Opcodes.INVOKESTATIC && pureStaticHelpers.contains(
                        new CallKey(helperCall.owner, helperCall.name, helperCall.desc))) {
            inputs = Type.getArgumentTypes(helperCall.desc).length;
        } else {
            return false;
        }
        int prodIdx = indexOfInsn(insns, producer);
        if (prodIdx < 0 || prodIdx >= frames.length || frames[prodIdx] == null) {
            return false;
        }
        if (inputs < 0) {
            return false;
        }
        Frame<SourceValue> prodFrame = frames[prodIdx];
        int prodStackSize = prodFrame.getStackSize();
        if (prodStackSize < inputs) {
            return false;
        }
        collected.add(producer);
        for (int i = 0; i < inputs; i++) {
            SourceValue inputVal = prodFrame.getStack(prodStackSize - inputs + i);
            if (!collectPureProducerTree(inputVal, insns, frames, consumerCounts, pureStaticHelpers,
                    collected, producer)) {
                return false;
            }
        }
        if (allowedConsumer == null) {
            return false;
        }
        return true;
    }

    private static Set<CallKey> collectPureStaticIntHelpers(Library library) {
        Set<CallKey> helpers = new HashSet<>();
        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            for (MethodNode method : node.methods) {
                if ((method.access & Opcodes.ACC_STATIC) == 0 || method.instructions.size() == 0
                        || !method.tryCatchBlocks.isEmpty()) {
                    continue;
                }
                if (Type.getReturnType(method.desc).getSort() != Type.INT) {
                    continue;
                }
                Type[] args = Type.getArgumentTypes(method.desc);
                if (args.length == 0 || args.length > 3) {
                    continue;
                }
                boolean allIntFamily = true;
                for (Type arg : args) {
                    int sort = arg.getSort();
                    if (sort != Type.INT && sort != Type.BYTE && sort != Type.SHORT
                            && sort != Type.CHAR && sort != Type.BOOLEAN) {
                        allIntFamily = false;
                        break;
                    }
                }
                if (!allIntFamily) {
                    continue;
                }
                if (isPureIntArithmeticMethodBody(method)) {
                    helpers.add(new CallKey(node.name, method.name, method.desc));
                }
            }
        }
        return helpers;
    }

    private static boolean isPureIntArithmeticMethodBody(MethodNode method) {
        int realCount = 0;
        int lastOp = -1;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            int type = insn.getType();
            if (type == AbstractInsnNode.LABEL || type == AbstractInsnNode.LINE
                    || type == AbstractInsnNode.FRAME) {
                continue;
            }
            realCount++;
            if (realCount > 24) {
                return false;
            }
            int op = insn.getOpcode();
            if (op == Opcodes.IRETURN) {
                if (lastOp == Opcodes.IRETURN) {
                    return false;
                }
                lastOp = op;
                continue;
            }
            if (lastOp == Opcodes.IRETURN) {
                return false;
            }
            boolean allowed = switch (op) {
                case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                        Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5, Opcodes.BIPUSH,
                        Opcodes.SIPUSH, Opcodes.ILOAD, Opcodes.INEG, Opcodes.I2B, Opcodes.I2C,
                        Opcodes.I2S, Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.ISHL,
                        Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR ->
                    true;
                case Opcodes.LDC ->
                    ((org.objectweb.asm.tree.LdcInsnNode) insn).cst instanceof Integer;
                default -> false;
            };
            if (!allowed) {
                return false;
            }
            lastOp = op;
        }
        return realCount >= 2 && lastOp == Opcodes.IRETURN;
    }

    private static int collapseSpillsInMethod(Library library, MethodNode method,
            Set<CallKey> pureStaticHelpers) {
        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
        int paramSlotLimit = isStatic ? 0 : 1;
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            paramSlotLimit += arg.getSize();
        }
        int totalHits = 0;
        for (int pass = 0; pass < 4; pass++) {
            Map<Integer, Integer> readCounts = new HashMap<>();
            Map<Integer, Integer> writeCounts = new HashMap<>();
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof VarInsnNode v) {
                    if (isLoadOpcode(v.getOpcode())) {
                        readCounts.merge(v.var, 1, Integer::sum);
                    } else if (isStoreOpcode(v.getOpcode())) {
                        writeCounts.merge(v.var, 1, Integer::sum);
                    }
                } else if (insn instanceof IincInsnNode ii) {
                    readCounts.merge(ii.var, 1, Integer::sum);
                    writeCounts.merge(ii.var, 1, Integer::sum);
                }
            }
            int passHits = 0;
            AbstractInsnNode cursor = method.instructions.getFirst();
            while (cursor != null) {
                if (!(cursor instanceof VarInsnNode firstStore)
                        || !isStoreOpcode(firstStore.getOpcode()) || firstStore.var < paramSlotLimit
                        || readCounts.getOrDefault(firstStore.var, 0) != 1
                        || writeCounts.getOrDefault(firstStore.var, 0) != 1) {
                    cursor = cursor.getNext();
                    continue;
                }
                List<VarInsnNode> stores = new ArrayList<>();
                Set<Integer> storeSlots = new HashSet<>();
                AbstractInsnNode scan = firstStore;
                boolean hitLabel = false;
                while (scan != null) {
                    if (scan instanceof LabelNode) {
                        hitLabel = true;
                        break;
                    }
                    if (scan.getOpcode() < 0) {
                        scan = scan.getNext();
                        continue;
                    }
                    if (scan instanceof VarInsnNode st && isStoreOpcode(st.getOpcode())
                            && st.var >= paramSlotLimit && readCounts.getOrDefault(st.var, 0) == 1
                            && writeCounts.getOrDefault(st.var, 0) == 1 && storeSlots.add(st.var)) {
                        stores.add(st);
                        scan = scan.getNext();
                        continue;
                    }
                    break;
                }
                if (hitLabel || stores.isEmpty()) {
                    cursor = firstStore.getNext();
                    continue;
                }

                int k = stores.size();
                List<VarInsnNode> loads = new ArrayList<>(k);
                Set<Integer> loadedSlots = new HashSet<>();
                while (scan != null && loads.size() < k) {
                    if (scan instanceof LabelNode) {
                        break;
                    }
                    if (scan.getOpcode() < 0) {
                        scan = scan.getNext();
                        continue;
                    }
                    if (scan instanceof VarInsnNode ld && isLoadOpcode(ld.getOpcode())
                            && storeSlots.contains(ld.var) && loadedSlots.add(ld.var)) {
                        loads.add(ld);
                        scan = scan.getNext();
                        continue;
                    }
                    break;
                }
                if (loads.size() != k) {
                    cursor = firstStore.getNext();
                    continue;
                }

                Map<Integer, Integer> oldIndexBySlot = new HashMap<>();
                Map<Integer, Integer> storeOpBySlot = new HashMap<>();
                for (int i = 0; i < k; i++) {
                    VarInsnNode st = stores.get(i);
                    oldIndexBySlot.put(st.var, k - 1 - i);
                    storeOpBySlot.put(st.var, st.getOpcode());
                }
                int[] oldIdxForNew = new int[k];
                boolean typesMatch = true;
                for (int j = 0; j < k; j++) {
                    VarInsnNode ld = loads.get(j);
                    if (!matchingLoadStore(ld.getOpcode(), storeOpBySlot.get(ld.var))) {
                        typesMatch = false;
                        break;
                    }
                    oldIdxForNew[j] = oldIndexBySlot.get(ld.var);
                }
                if (!typesMatch) {
                    cursor = firstStore.getNext();
                    continue;
                }

                AbstractInsnNode nextAfter = scan;
                if (k == 1 || isStrictlyIncreasing(oldIdxForNew)) {
                    for (VarInsnNode st : stores) {
                        method.instructions.remove(st);
                    }
                    for (VarInsnNode ld : loads) {
                        method.instructions.remove(ld);
                    }
                    passHits++;
                    cursor = nextAfter;
                    continue;
                }

                List<List<AbstractInsnNode>> slices = sliceContiguousValuesBefore(firstStore, k);
                if (slices == null || !canSafelyReorderSpillSlices(library, slices, oldIdxForNew,
                        isStatic, pureStaticHelpers)) {
                    cursor = firstStore.getNext();
                    continue;
                }

                for (List<AbstractInsnNode> slice : slices) {
                    for (AbstractInsnNode node : slice) {
                        method.instructions.remove(node);
                    }
                }
                for (int oldIdx : oldIdxForNew) {
                    for (AbstractInsnNode node : slices.get(oldIdx)) {
                        method.instructions.insertBefore(firstStore, node);
                    }
                }
                for (VarInsnNode st : stores) {
                    method.instructions.remove(st);
                }
                for (VarInsnNode ld : loads) {
                    method.instructions.remove(ld);
                }
                method.maxStack = Math.max(method.maxStack + 16, 32);
                passHits++;
                cursor = nextAfter;
            }
            totalHits += passHits;
            if (passHits == 0) {
                break;
            }
        }
        return totalHits;
    }

    private static boolean canSafelyReorderSpillSlices(Library library,
            List<List<AbstractInsnNode>> slices, int[] oldIdxForNew, boolean isStatic,
            Set<CallKey> pureStaticHelpers) {
        int count = slices.size();
        boolean[] nonThrowingPure = new boolean[count];
        boolean[] strictlyLocalPure = new boolean[count];
        boolean[] readOnly = new boolean[count];
        boolean[] writesHeap = new boolean[count];
        List<Set<Integer>> readLocals = new ArrayList<>(count);
        List<Set<Integer>> writtenLocals = new ArrayList<>(count);

        for (int i = 0; i < count; i++) {
            List<AbstractInsnNode> slice = slices.get(i);
            nonThrowingPure[i] = isNonThrowingPureSpillSlice(library, slice, isStatic,
                    pureStaticHelpers);
            strictlyLocalPure[i] = isStrictlyLocalPureSpillSlice(slice, pureStaticHelpers);
            readOnly[i] = isReadOnlySpillSlice(slice, pureStaticHelpers);
            writesHeap[i] = sliceWritesHeapOrCallsImpure(slice, pureStaticHelpers);
            readLocals.add(collectReadLocals(slice));
            writtenLocals.add(collectWrittenLocals(slice));
        }

        for (int newA = 0; newA < count; newA++) {
            for (int newB = newA + 1; newB < count; newB++) {
                int oldA = oldIdxForNew[newA];
                int oldB = oldIdxForNew[newB];
                if (oldA <= oldB) {
                    continue;
                }
                if (!disjoint(readLocals.get(oldA), writtenLocals.get(oldB))
                        || !disjoint(readLocals.get(oldB), writtenLocals.get(oldA))) {
                    return false;
                }
                boolean safe = (nonThrowingPure[oldA] && nonThrowingPure[oldB])
                        || (nonThrowingPure[oldA] && readOnly[oldB])
                        || (nonThrowingPure[oldB] && readOnly[oldA])
                        || (strictlyLocalPure[oldA] && !writesHeap[oldB])
                        || (strictlyLocalPure[oldB] && !writesHeap[oldA]);
                if (!safe) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isNonThrowingPureSpillSlice(Library library,
            List<AbstractInsnNode> slice, boolean isStatic, Set<CallKey> pureStaticHelpers) {
        for (int i = 0; i < slice.size(); i++) {
            AbstractInsnNode insn = slice.get(i);
            if (isStrictlyPureExpressionInsn(insn)) {
                continue;
            }
            int op = insn.getOpcode();
            if (!isStatic && op == Opcodes.GETFIELD && i > 0
                    && slice.get(i - 1) instanceof VarInsnNode load
                    && load.getOpcode() == Opcodes.ALOAD && load.var == 0) {
                continue;
            }
            if (op == Opcodes.GETSTATIC && insn instanceof FieldInsnNode fi
                    && library.contains(fi.owner)) {
                continue;
            }
            if (op == Opcodes.INVOKESTATIC && insn instanceof MethodInsnNode call
                    && pureStaticHelpers.contains(new CallKey(call.owner, call.name, call.desc))) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean isStrictlyLocalPureSpillSlice(List<AbstractInsnNode> slice,
            Set<CallKey> pureStaticHelpers) {
        for (AbstractInsnNode insn : slice) {
            if (isStrictlyPureExpressionInsn(insn)) {
                continue;
            }
            if (insn.getOpcode() == Opcodes.INVOKESTATIC && insn instanceof MethodInsnNode call
                    && pureStaticHelpers.contains(new CallKey(call.owner, call.name, call.desc))) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean isReadOnlySpillSlice(List<AbstractInsnNode> slice,
            Set<CallKey> pureStaticHelpers) {
        for (AbstractInsnNode insn : slice) {
            if (isStrictlyPureExpressionInsn(insn)) {
                continue;
            }
            int op = insn.getOpcode();
            if (op == Opcodes.GETFIELD || op == Opcodes.GETSTATIC || op == Opcodes.ARRAYLENGTH
                    || op == Opcodes.IALOAD || op == Opcodes.LALOAD || op == Opcodes.FALOAD
                    || op == Opcodes.DALOAD || op == Opcodes.AALOAD || op == Opcodes.BALOAD
                    || op == Opcodes.CALOAD || op == Opcodes.SALOAD) {
                continue;
            }
            if (op == Opcodes.INVOKESTATIC && insn instanceof MethodInsnNode call
                    && pureStaticHelpers.contains(new CallKey(call.owner, call.name, call.desc))) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean sliceWritesHeapOrCallsImpure(List<AbstractInsnNode> slice,
            Set<CallKey> pureStaticHelpers) {
        for (AbstractInsnNode insn : slice) {
            if (isStrictlyPureExpressionInsn(insn) || insn instanceof IincInsnNode) {
                continue;
            }
            int op = insn.getOpcode();
            if (op == Opcodes.GETFIELD || op == Opcodes.GETSTATIC || op == Opcodes.ARRAYLENGTH
                    || op == Opcodes.IALOAD || op == Opcodes.LALOAD || op == Opcodes.FALOAD
                    || op == Opcodes.DALOAD || op == Opcodes.AALOAD || op == Opcodes.BALOAD
                    || op == Opcodes.CALOAD || op == Opcodes.SALOAD) {
                continue;
            }
            if (op == Opcodes.INVOKESTATIC && insn instanceof MethodInsnNode call
                    && pureStaticHelpers.contains(new CallKey(call.owner, call.name, call.desc))) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static Set<Integer> collectReadLocals(List<AbstractInsnNode> slice) {
        Set<Integer> locals = new HashSet<>();
        for (AbstractInsnNode insn : slice) {
            if (insn instanceof VarInsnNode v && isLoadOpcode(v.getOpcode())) {
                locals.add(v.var);
            } else if (insn instanceof IincInsnNode ii) {
                locals.add(ii.var);
            }
        }
        return locals;
    }

    private static Set<Integer> collectWrittenLocals(List<AbstractInsnNode> slice) {
        Set<Integer> locals = new HashSet<>();
        for (AbstractInsnNode insn : slice) {
            if (insn instanceof VarInsnNode v && isStoreOpcode(v.getOpcode())) {
                locals.add(v.var);
            } else if (insn instanceof IincInsnNode ii) {
                locals.add(ii.var);
            }
        }
        return locals;
    }

    private static boolean disjoint(Set<Integer> a, Set<Integer> b) {
        for (Integer x : a) {
            if (b.contains(x)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isLoadOpcode(int op) {
        return op == Opcodes.ILOAD || op == Opcodes.LLOAD || op == Opcodes.FLOAD
                || op == Opcodes.DLOAD || op == Opcodes.ALOAD;
    }

    private static boolean isStoreOpcode(int op) {
        return op == Opcodes.ISTORE || op == Opcodes.LSTORE || op == Opcodes.FSTORE
                || op == Opcodes.DSTORE || op == Opcodes.ASTORE;
    }

    private static boolean matchingLoadStore(int loadOp, int storeOp) {
        return (loadOp == Opcodes.ILOAD && storeOp == Opcodes.ISTORE)
                || (loadOp == Opcodes.LLOAD && storeOp == Opcodes.LSTORE)
                || (loadOp == Opcodes.FLOAD && storeOp == Opcodes.FSTORE)
                || (loadOp == Opcodes.DLOAD && storeOp == Opcodes.DSTORE)
                || (loadOp == Opcodes.ALOAD && storeOp == Opcodes.ASTORE);
    }

    private static IdentityHashMap<AbstractInsnNode, Integer> countSourceConsumers(
            MethodNode method, Frame<SourceValue>[] frames) {
        IdentityHashMap<AbstractInsnNode, Integer> counts = new IdentityHashMap<>();
        AbstractInsnNode[] array = method.instructions.toArray();
        for (int i = 0; i < array.length; i++) {
            Frame<SourceValue> frame = i < frames.length ? frames[i] : null;
            if (frame == null) {
                continue;
            }
            int op = array[i].getOpcode();
            int stackSize = frame.getStackSize();
            if (op == Opcodes.POP2) {
                int consumed = (stackSize >= 1 && frame.getStack(stackSize - 1).getSize() == 2)
                        ? 1
                        : 2;
                incrementConsumers(frame, stackSize, consumed, counts, 1);
                continue;
            }
            if (op == Opcodes.DUP || op == Opcodes.DUP_X1 || op == Opcodes.DUP_X2
                    || op == Opcodes.DUP2 || op == Opcodes.DUP2_X1 || op == Opcodes.DUP2_X2
                    || op == Opcodes.SWAP) {
                int consumed = (op == Opcodes.DUP) ? 1 : Math.min(3, stackSize);
                incrementConsumers(frame, stackSize, consumed, counts, 2);
                continue;
            }
            int popped = poppedStackElements(array[i]);
            if (popped <= 0) {
                continue;
            }
            incrementConsumers(frame, stackSize, popped, counts, 1);
        }
        return counts;
    }

    private static void incrementConsumers(Frame<SourceValue> frame, int stackSize, int count,
            IdentityHashMap<AbstractInsnNode, Integer> counts, int weight) {
        for (int s = Math.max(0, stackSize - count); s < stackSize; s++) {
            SourceValue sv = frame.getStack(s);
            if (sv == null || sv.insns == null) {
                continue;
            }
            for (AbstractInsnNode prod : sv.insns) {
                counts.merge(prod, weight, Integer::sum);
            }
        }
    }

    private static boolean tryPureReorderCallSite(MethodNode caller, MethodInsnNode call,
            Type[] oldArgs, int[] oldIdxForNew, String newDesc) {
        int argCount = oldArgs.length;
        List<List<AbstractInsnNode>> slices = sliceContiguousArguments(call, argCount);
        if (slices == null) {
            return false;
        }

        boolean[] commuting = new boolean[argCount];
        boolean[] pure = new boolean[argCount];
        boolean[] writesLocal = new boolean[argCount];
        boolean[] readsLocal = new boolean[argCount];
        for (int i = 0; i < argCount; i++) {
            List<AbstractInsnNode> slice = slices.get(i);
            commuting[i] = isCommutingPureSlice(slice);
            pure[i] = isStrictlyPureSlice(slice);
            writesLocal[i] = sliceWritesLocal(slice);
            readsLocal[i] = sliceReadsLocal(slice);
        }

        for (int newA = 0; newA < argCount; newA++) {
            for (int newB = newA + 1; newB < argCount; newB++) {
                int oldA = oldIdxForNew[newA];
                int oldB = oldIdxForNew[newB];
                if (oldA <= oldB) {
                    continue;
                }
                boolean bothCommute = commuting[oldA] && commuting[oldB];
                boolean onePureAndSafe = (pure[oldA] && (!readsLocal[oldA] || !writesLocal[oldB]))
                        || (pure[oldB] && (!readsLocal[oldB] || !writesLocal[oldA]));
                if (!bothCommute && !onePureAndSafe) {
                    return false;
                }
            }
        }

        for (List<AbstractInsnNode> slice : slices) {
            for (AbstractInsnNode insn : slice) {
                caller.instructions.remove(insn);
            }
        }
        for (int oldIdx : oldIdxForNew) {
            for (AbstractInsnNode insn : slices.get(oldIdx)) {
                caller.instructions.insertBefore(call, insn);
            }
        }
        caller.maxStack = Math.max(caller.maxStack + 16, 32);
        call.desc = newDesc;
        return true;
    }

    private static boolean sliceWritesLocal(List<AbstractInsnNode> slice) {
        for (AbstractInsnNode insn : slice) {
            if (insn instanceof IincInsnNode) {
                return true;
            }
            if (insn instanceof VarInsnNode varInsn) {
                int op = varInsn.getOpcode();
                if (op == Opcodes.ISTORE || op == Opcodes.LSTORE || op == Opcodes.FSTORE
                        || op == Opcodes.DSTORE || op == Opcodes.ASTORE) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean sliceReadsLocal(List<AbstractInsnNode> slice) {
        for (AbstractInsnNode insn : slice) {
            if (insn instanceof VarInsnNode varInsn) {
                int op = varInsn.getOpcode();
                if (op == Opcodes.ILOAD || op == Opcodes.LLOAD || op == Opcodes.FLOAD
                        || op == Opcodes.DLOAD || op == Opcodes.ALOAD) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<List<AbstractInsnNode>> sliceContiguousArguments(MethodInsnNode call,
            int argCount) {
        return sliceContiguousValuesBefore(call, argCount);
    }

    private static List<List<AbstractInsnNode>> sliceContiguousValuesBefore(AbstractInsnNode anchor,
            int argCount) {
        List<List<AbstractInsnNode>> slices = new ArrayList<>(argCount);
        for (int i = 0; i < argCount; i++) {
            slices.add(List.of());
        }
        AbstractInsnNode cursor = anchor.getPrevious();
        for (int argIdx = argCount - 1; argIdx >= 0; argIdx--) {
            List<AbstractInsnNode> rev = new ArrayList<>();
            int needed = 1;
            while (needed > 0) {
                while (cursor != null && (cursor.getType() == AbstractInsnNode.LINE
                        || cursor.getType() == AbstractInsnNode.FRAME)) {
                    cursor = cursor.getPrevious();
                }
                if (cursor == null || cursor instanceof LabelNode) {
                    return null;
                }
                int op = cursor.getOpcode();
                int pops = poppedStackElements(cursor);
                int pushes = pushedStackElements(cursor);
                if (pops < 0 || pushes < 0 || isStackDuplicatingOrControlOp(op)) {
                    return null;
                }
                rev.add(cursor);
                needed = needed - pushes + pops;
                cursor = cursor.getPrevious();
            }
            if (needed != 0) {
                return null;
            }
            List<AbstractInsnNode> forward = new ArrayList<>(rev.size());
            for (int i = rev.size() - 1; i >= 0; i--) {
                forward.add(rev.get(i));
            }
            slices.set(argIdx, forward);
        }
        return slices;
    }

    private static boolean isStrictlyPureSlice(List<AbstractInsnNode> slice) {
        for (AbstractInsnNode insn : slice) {
            if (!isStrictlyPureExpressionInsn(insn)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isCommutingPureSlice(List<AbstractInsnNode> slice) {
        for (int i = 0; i < slice.size(); i++) {
            AbstractInsnNode insn = slice.get(i);
            if (isStrictlyPureExpressionInsn(insn)) {
                continue;
            }
            if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD && i > 0
                    && slice.get(i - 1) instanceof VarInsnNode load
                    && load.getOpcode() == Opcodes.ALOAD && load.var == 0) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static void rewriteCallSiteWithTemps(MethodNode caller, MethodInsnNode call,
            Type[] oldArgs, int[] oldIdxForNew, String newDesc) {
        boolean[] kept = new boolean[oldArgs.length];
        for (int idx : oldIdxForNew) {
            kept[idx] = true;
        }

        int firstKept = -1;
        int lastKept = -1;
        for (int i = 0; i < oldArgs.length; i++) {
            if (kept[i]) {
                if (firstKept < 0) {
                    firstKept = i;
                }
                lastKept = i;
            }
        }

        if (isStrictlyIncreasing(oldIdxForNew) && firstKept >= 0
                && oldIdxForNew.length == (lastKept - firstKept + 1) && firstKept == 0) {
            for (int i = oldArgs.length - 1; i > lastKept; i--) {
                caller.instructions.insertBefore(call,
                        new InsnNode(oldArgs[i].getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
            }
            call.desc = newDesc;
            return;
        }

        int nextSlot = computeSafeTempBase(caller);
        int[] tmpSlot = new int[oldArgs.length];
        for (int i = 0; i < oldArgs.length; i++) {
            if (kept[i]) {
                tmpSlot[i] = nextSlot;
                nextSlot += oldArgs[i].getSize();
            } else {
                tmpSlot[i] = -1;
            }
        }

        for (int i = oldArgs.length - 1; i >= 0; i--) {
            if (kept[i]) {
                caller.instructions.insertBefore(call,
                        new VarInsnNode(storeOpcodeForType(oldArgs[i]), tmpSlot[i]));
            } else {
                caller.instructions.insertBefore(call,
                        new InsnNode(oldArgs[i].getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
            }
        }
        for (int oldIdx : oldIdxForNew) {
            caller.instructions.insertBefore(call,
                    new VarInsnNode(loadOpcodeForType(oldArgs[oldIdx]), tmpSlot[oldIdx]));
        }
        caller.maxLocals = Math.max(caller.maxLocals, nextSlot);
        call.desc = newDesc;
    }

    private static int computeSafeTempBase(MethodNode caller) {
        int base = (caller.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type arg : Type.getArgumentTypes(caller.desc)) {
            base += arg.getSize();
        }
        if (caller.maxLocals > base) {
            base = caller.maxLocals;
        }
        for (AbstractInsnNode insn = caller.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof VarInsnNode v) {
                int end = v.var + slotWidthForVarOpcode(v.getOpcode());
                if (end > base) {
                    base = end;
                }
            } else if (insn instanceof IincInsnNode ii) {
                if (ii.var + 1 > base) {
                    base = ii.var + 1;
                }
            }
        }
        return base;
    }

    private static RewritePlan resolvePlanForCall(Library library, MethodInsnNode call,
            Map<CallKey, RewritePlan> exactPlans, Map<CallKey, RewritePlan> virtualPlans,
            Map<String, List<String>> supersByClass) {
        CallKey direct = new CallKey(call.owner, call.name, call.desc);
        RewritePlan directPlan = exactPlans.get(direct);
        if (directPlan != null) {
            return directPlan;
        }
        if (!library.contains(call.owner)) {
            return null;
        }
        if (call.getOpcode() == Opcodes.INVOKESTATIC || call.getOpcode() == Opcodes.INVOKESPECIAL) {
            String cursor = call.owner;
            Set<String> visited = new HashSet<>();
            while (cursor != null && visited.add(cursor) && library.contains(cursor)) {
                RewritePlan found = exactPlans.get(new CallKey(cursor, call.name, call.desc));
                if (found != null) {
                    return found;
                }
                cursor = library.require(cursor).classNode().superName;
            }
            return null;
        }
        Deque<String> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        queue.add(call.owner);
        visited.add(call.owner);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            RewritePlan found = virtualPlans.get(new CallKey(current, call.name, call.desc));
            if (found != null) {
                return found;
            }
            for (String sup : supersByClass.getOrDefault(current, List.of())) {
                if (visited.add(sup) && library.contains(sup)) {
                    queue.add(sup);
                }
            }
        }
        return null;
    }

    private static Map<String, List<String>> buildSuperMap(Library library) {
        Map<String, List<String>> supers = new HashMap<>();
        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            List<String> list = new ArrayList<>();
            if (node.superName != null) {
                list.add(node.superName);
            }
            if (node.interfaces != null) {
                list.addAll(node.interfaces);
            }
            supers.put(node.name, list);
        }
        return supers;
    }

    private static boolean isStrictlyIncreasing(int[] values) {
        for (int i = 1; i < values.length; i++) {
            if (values[i] <= values[i - 1]) {
                return false;
            }
        }
        return true;
    }

    private static boolean isStrictlyPureExpressionInsn(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        return switch (op) {
            case Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                    Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                    Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.FCONST_0, Opcodes.FCONST_1,
                    Opcodes.FCONST_2, Opcodes.DCONST_0, Opcodes.DCONST_1, Opcodes.BIPUSH,
                    Opcodes.SIPUSH, Opcodes.LDC, Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD,
                    Opcodes.DLOAD, Opcodes.ALOAD, Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG,
                    Opcodes.DNEG, Opcodes.I2L, Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F,
                    Opcodes.L2D, Opcodes.F2I, Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L,
                    Opcodes.D2F, Opcodes.I2B, Opcodes.I2C, Opcodes.I2S, Opcodes.IADD, Opcodes.ISUB,
                    Opcodes.IMUL, Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND,
                    Opcodes.IOR, Opcodes.IXOR, Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL,
                    Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LAND, Opcodes.LOR,
                    Opcodes.LXOR, Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.DADD,
                    Opcodes.DSUB, Opcodes.DMUL ->
                true;
            default -> false;
        };
    }

    private static int pureInsnInputCount(int op) {
        return switch (op) {
            case Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                    Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                    Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.FCONST_0, Opcodes.FCONST_1,
                    Opcodes.FCONST_2, Opcodes.DCONST_0, Opcodes.DCONST_1, Opcodes.BIPUSH,
                    Opcodes.SIPUSH, Opcodes.LDC, Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD,
                    Opcodes.DLOAD, Opcodes.ALOAD ->
                0;
            case Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG, Opcodes.I2L, Opcodes.I2F,
                    Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D, Opcodes.F2I, Opcodes.F2L,
                    Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F, Opcodes.I2B, Opcodes.I2C,
                    Opcodes.I2S ->
                1;
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.ISHL, Opcodes.ISHR,
                    Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR, Opcodes.LADD,
                    Opcodes.LSUB, Opcodes.LMUL, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR,
                    Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR, Opcodes.FADD, Opcodes.FSUB,
                    Opcodes.FMUL, Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL ->
                2;
            default -> -1;
        };
    }

    private static boolean isStackDuplicatingOrControlOp(int op) {
        return switch (op) {
            case Opcodes.DUP, Opcodes.DUP_X1, Opcodes.DUP_X2, Opcodes.DUP2, Opcodes.DUP2_X1,
                    Opcodes.DUP2_X2, Opcodes.SWAP, Opcodes.POP, Opcodes.POP2, Opcodes.GOTO,
                    Opcodes.JSR, Opcodes.RET, Opcodes.TABLESWITCH, Opcodes.LOOKUPSWITCH,
                    Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT,
                    Opcodes.IFLE, Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT,
                    Opcodes.IF_ICMPGE, Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ,
                    Opcodes.IF_ACMPNE, Opcodes.IFNULL, Opcodes.IFNONNULL, Opcodes.IRETURN,
                    Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN,
                    Opcodes.RETURN, Opcodes.ATHROW, Opcodes.MONITORENTER, Opcodes.MONITOREXIT ->
                true;
            default -> false;
        };
    }

    private static int poppedStackElements(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op < 0) {
            return 0;
        }
        return switch (op) {
            case Opcodes.NOP, Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0,
                    Opcodes.ICONST_1, Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4,
                    Opcodes.ICONST_5, Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.FCONST_0,
                    Opcodes.FCONST_1, Opcodes.FCONST_2, Opcodes.DCONST_0, Opcodes.DCONST_1,
                    Opcodes.BIPUSH, Opcodes.SIPUSH, Opcodes.LDC, Opcodes.ILOAD, Opcodes.LLOAD,
                    Opcodes.FLOAD, Opcodes.DLOAD, Opcodes.ALOAD, Opcodes.IINC, Opcodes.GOTO,
                    Opcodes.JSR, Opcodes.RET, Opcodes.RETURN, Opcodes.GETSTATIC, Opcodes.NEW ->
                0;
            case Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE, Opcodes.ASTORE,
                    Opcodes.POP, Opcodes.POP2, Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG,
                    Opcodes.DNEG, Opcodes.I2L, Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F,
                    Opcodes.L2D, Opcodes.F2I, Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L,
                    Opcodes.D2F, Opcodes.I2B, Opcodes.I2C, Opcodes.I2S, Opcodes.IFEQ, Opcodes.IFNE,
                    Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE, Opcodes.IFNULL,
                    Opcodes.IFNONNULL, Opcodes.TABLESWITCH, Opcodes.LOOKUPSWITCH, Opcodes.IRETURN,
                    Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN,
                    Opcodes.ATHROW, Opcodes.PUTSTATIC, Opcodes.GETFIELD, Opcodes.NEWARRAY,
                    Opcodes.ANEWARRAY, Opcodes.ARRAYLENGTH, Opcodes.CHECKCAST, Opcodes.INSTANCEOF,
                    Opcodes.MONITORENTER, Opcodes.MONITOREXIT ->
                1;
            case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD, Opcodes.AALOAD,
                    Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD, Opcodes.IADD, Opcodes.LADD,
                    Opcodes.FADD, Opcodes.DADD, Opcodes.ISUB, Opcodes.LSUB, Opcodes.FSUB,
                    Opcodes.DSUB, Opcodes.IMUL, Opcodes.LMUL, Opcodes.FMUL, Opcodes.DMUL,
                    Opcodes.IDIV, Opcodes.LDIV, Opcodes.FDIV, Opcodes.DDIV, Opcodes.IREM,
                    Opcodes.LREM, Opcodes.FREM, Opcodes.DREM, Opcodes.ISHL, Opcodes.LSHL,
                    Opcodes.ISHR, Opcodes.LSHR, Opcodes.IUSHR, Opcodes.LUSHR, Opcodes.IAND,
                    Opcodes.LAND, Opcodes.IOR, Opcodes.LOR, Opcodes.IXOR, Opcodes.LXOR,
                    Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG,
                    Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
                    Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE,
                    Opcodes.PUTFIELD ->
                2;
            case Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE,
                    Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE ->
                3;
            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKEINTERFACE ->
                Type.getArgumentTypes(((MethodInsnNode) insn).desc).length + 1;
            case Opcodes.INVOKESTATIC -> Type.getArgumentTypes(((MethodInsnNode) insn).desc).length;
            case Opcodes.INVOKEDYNAMIC -> Type.getArgumentTypes(
                    ((org.objectweb.asm.tree.InvokeDynamicInsnNode) insn).desc).length;
            case Opcodes.MULTIANEWARRAY ->
                ((org.objectweb.asm.tree.MultiANewArrayInsnNode) insn).dims;
            default -> -1;
        };
    }

    private static int pushedStackElements(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op < 0) {
            return 0;
        }
        return switch (op) {
            case Opcodes.NOP, Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE,
                    Opcodes.ASTORE, Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE,
                    Opcodes.DASTORE, Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE,
                    Opcodes.SASTORE, Opcodes.POP, Opcodes.POP2, Opcodes.IINC, Opcodes.IFEQ,
                    Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
                    Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
                    Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE,
                    Opcodes.IFNULL, Opcodes.IFNONNULL, Opcodes.GOTO, Opcodes.RET,
                    Opcodes.TABLESWITCH, Opcodes.LOOKUPSWITCH, Opcodes.IRETURN, Opcodes.LRETURN,
                    Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN, Opcodes.RETURN,
                    Opcodes.ATHROW, Opcodes.PUTSTATIC, Opcodes.PUTFIELD, Opcodes.MONITORENTER,
                    Opcodes.MONITOREXIT ->
                0;
            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKESTATIC,
                    Opcodes.INVOKEINTERFACE ->
                Type.getReturnType(((MethodInsnNode) insn).desc).getSort() == Type.VOID ? 0 : 1;
            case Opcodes.INVOKEDYNAMIC ->
                Type.getReturnType(((org.objectweb.asm.tree.InvokeDynamicInsnNode) insn).desc)
                        .getSort() == Type.VOID ? 0 : 1;
            default -> 1;
        };
    }

    private static int slotWidthForVarOpcode(int opcode) {
        return switch (opcode) {
            case Opcodes.LLOAD, Opcodes.DLOAD, Opcodes.LSTORE, Opcodes.DSTORE -> 2;
            default -> 1;
        };
    }

    private static int loadOpcodeForType(Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> Opcodes.ILOAD;
            case Type.LONG -> Opcodes.LLOAD;
            case Type.FLOAT -> Opcodes.FLOAD;
            case Type.DOUBLE -> Opcodes.DLOAD;
            default -> Opcodes.ALOAD;
        };
    }

    private static int storeOpcodeForType(Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> Opcodes.ISTORE;
            case Type.LONG -> Opcodes.LSTORE;
            case Type.FLOAT -> Opcodes.FSTORE;
            case Type.DOUBLE -> Opcodes.DSTORE;
            default -> Opcodes.ASTORE;
        };
    }

    private static int indexOfInsn(InsnList list, AbstractInsnNode target) {
        int idx = 0;
        for (AbstractInsnNode cursor = list.getFirst(); cursor != null; cursor = cursor.getNext()) {
            if (cursor.equals(target)) {
                return idx;
            }
            idx++;
        }
        return -1;
    }

    private static int[] toIntArray(List<Integer> values) {
        int[] array = new int[values.size()];
        for (int i = 0; i < values.size(); i++) {
            array[i] = values.get(i);
        }
        return array;
    }

    private static Set<AbstractInsnNode> CollectionsNewIdentitySet() {
        return java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
