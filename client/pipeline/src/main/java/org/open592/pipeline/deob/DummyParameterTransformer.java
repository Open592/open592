package org.open592.pipeline.deob;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceValue;
import org.open592.pipeline.mapping.MappingRepository;
import org.open592.pipeline.mapping.MappingValidator;
import org.open592.pipeline.mapping.MethodHierarchy;
import org.open592.pipeline.mapping.ParameterRewriter;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Eliminates Jagex/ZKM dummy method parameters and their opaque guard checks via sound
 * entry-point-seeded basic-block interprocedural constant-set analysis (SCCP) combined with
 * structural dummy-guard verification, removes unused primitive dummy parameters across override
 * partitions without creating signature collisions, and deletes newly-dead write-only primitive
 * static sink fields. Constructors ({@code <init>}), native/JNI ABI symbols, shared SignLink ABI
 * classes, reflective entry points, and external/JDK overrides are strictly preserved.
 */
public final class DummyParameterTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.dummy-parameter";

    private static final int MAX_CONST_SET_SIZE = 256;
    private static final int MAX_BINOP_PRODUCTS = 512;
    private static final int MAX_FIXED_POINT_ITERATIONS = 8;

    private static final Set<String> SHARED_SIGNLINK_OWNERS = Set.of("et", "of", "qn", "qt", "rp",
            "SignLink", "MonotonicClock", "AudioPlayer", "SignLinkTask", "BufferedFile");

    private static final Comparator<MethodHierarchy.MemberKey> MEMBER_KEY_ORDER = Comparator
            .comparing(MethodHierarchy.MemberKey::owner)
            .thenComparing(MethodHierarchy.MemberKey::name)
            .thenComparing(MethodHierarchy.MemberKey::descriptor);

    private record BinaryIntHelper(int opcode, boolean swappedArgs) {
    }

    private record FieldKey(String owner, String name, String desc) {
    }

    private record StackSlot(ConstSet value, boolean wide, int originLocalSlot) {

        static final StackSlot TOP_SINGLE = new StackSlot(ConstSet.TOP, false, -1);
        static final StackSlot TOP_WIDE = new StackSlot(ConstSet.TOP, true, -1);

        static StackSlot ofConst(ConstSet set) {
            return new StackSlot(set, false, -1);
        }

        static StackSlot ofLocal(ConstSet set, int localSlot) {
            return new StackSlot(set, false, localSlot);
        }
    }

    private static final class ConstSet {

        static final ConstSet TOP = new ConstSet(null, true);
        static final ConstSet BOT = new ConstSet(new int[0], false);

        private final int[] values;
        private final boolean top;

        private ConstSet(int[] values, boolean top) {
            this.values = values;
            this.top = top;
        }

        static ConstSet of(int value) {
            return new ConstSet(new int[]{value}, false);
        }

        static ConstSet ofSortedUnique(int[] sorted) {
            if (sorted.length == 0) {
                return BOT;
            }
            if (sorted.length > MAX_CONST_SET_SIZE) {
                return TOP;
            }
            return new ConstSet(sorted, false);
        }

        boolean isFiniteNonEmpty() {
            return !this.top && this.values.length > 0;
        }

        boolean containsZero() {
            if (this.top) {
                return true;
            }
            return Arrays.binarySearch(this.values, 0) >= 0;
        }

        ConstSet merge(ConstSet other) {
            if (this.top || other.top) {
                return TOP;
            }
            if (this.values.length == 0) {
                return other;
            }
            if (other.values.length == 0) {
                return this;
            }
            if (Arrays.equals(this.values, other.values)) {
                return this;
            }
            int[] merged = new int[Math.min(this.values.length + other.values.length,
                    MAX_CONST_SET_SIZE + 1)];
            int i = 0;
            int j = 0;
            int k = 0;
            while (i < this.values.length && j < other.values.length) {
                if (k > MAX_CONST_SET_SIZE) {
                    return TOP;
                }
                int a = this.values[i];
                int b = other.values[j];
                if (a < b) {
                    merged[k++] = a;
                    i++;
                } else if (b < a) {
                    merged[k++] = b;
                    j++;
                } else {
                    merged[k++] = a;
                    i++;
                    j++;
                }
            }
            while (i < this.values.length) {
                if (k > MAX_CONST_SET_SIZE) {
                    return TOP;
                }
                merged[k++] = this.values[i++];
            }
            while (j < other.values.length) {
                if (k > MAX_CONST_SET_SIZE) {
                    return TOP;
                }
                merged[k++] = other.values[j++];
            }
            return ofSortedUnique(Arrays.copyOf(merged, k));
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof ConstSet cs)) {
                return false;
            }
            if (this.top != cs.top) {
                return false;
            }
            return this.top || Arrays.equals(this.values, cs.values);
        }

        @Override
        public int hashCode() {
            return this.top ? 1 : Arrays.hashCode(this.values);
        }
    }

    private record BasicBlock(int id, int startInsn, int endInsnExclusive) {
    }

    private static final class MethodCfg {

        final AbstractInsnNode[] insns;
        final List<BasicBlock> blocks;
        final int[] insnToBlock;
        final Map<LabelNode, Integer> labelToBlock;
        final List<List<Integer>> excSuccs;
        final BitSet[] liveIn;
        final BitSet[] liveOut;

        private MethodCfg(AbstractInsnNode[] insns, List<BasicBlock> blocks, int[] insnToBlock,
                Map<LabelNode, Integer> labelToBlock, List<List<Integer>> excSuccs, BitSet[] liveIn,
                BitSet[] liveOut) {
            this.insns = insns;
            this.blocks = blocks;
            this.insnToBlock = insnToBlock;
            this.labelToBlock = labelToBlock;
            this.excSuccs = excSuccs;
            this.liveIn = liveIn;
            this.liveOut = liveOut;
        }

        int nextRealIndex(int idx) {
            for (int i = idx + 1; i < this.insns.length; i++) {
                if (!DeobInsnUtils.isMetadata(this.insns[i])) {
                    return i;
                }
            }
            return -1;
        }

        boolean isLocalLiveAfter(int insnIdx, int localSlot) {
            if (insnIdx < 0 || insnIdx >= this.insns.length || localSlot < 0) {
                return true;
            }
            int blockId = this.insnToBlock[insnIdx];
            BasicBlock block = this.blocks.get(blockId);
            BitSet excLive = new BitSet();
            for (int handlerBlock : this.excSuccs.get(blockId)) {
                excLive.or(this.liveIn[handlerBlock]);
            }
            BitSet liveAfter = computeLivenessBackwards(this.insns, insnIdx + 1,
                    block.endInsnExclusive(), this.liveOut[blockId], excLive);
            return liveAfter.get(localSlot);
        }
    }

    private static final class CallObservation {

        final MethodInsnNode call;
        final ConstSet[] argValues;

        private CallObservation(MethodInsnNode call, ConstSet[] argValues) {
            this.call = call;
            this.argValues = argValues;
        }
    }

    private record SimulationOutput(List<CallObservation> calls,
            Map<Integer, Integer> foldedBranches, Set<Integer> deadDivRems) {
    }

    private final NativeAbiGuard abiGuard = new NativeAbiGuard();

    /** Creates a new dummy-parameter deobfuscation transformer. */
    public DummyParameterTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Folds Jagex dummy-parameter opaque guards and dead div/rem traps, removes unused"
                + " dummy parameters, and cleans newly-dead primitive sink fields.";
    }

    /** {@inheritDoc} */
    @Override
    public TransformResult transform(BytecodeModel model, TransformContext context) {
        Objects.requireNonNull(model, "model");
        int visited = 0;
        int totalSites = 0;
        List<String> modified = new ArrayList<>();

        for (Library library : model.libraries()) {
            visited += library.size();
            totalSites += transformLibrary(library, modified);
        }

        return new TransformResult(ID, visited, modified.size(), totalSites, modified);
    }

    private int transformLibrary(Library library, List<String> modifiedClasses) {
        Set<String> modifiedSet = new LinkedHashSet<>();
        int totalSites = 0;

        for (int iter = 0; iter < MAX_FIXED_POINT_ITERATIONS; iter++) {
            int iterHits = runSingleIteration(library, modifiedSet);
            totalSites += iterHits;
            if (iterHits == 0) {
                break;
            }
        }

        totalSites += removeDeadWriteOnlyPrimitiveFields(library, modifiedSet);

        for (String qualified : modifiedSet) {
            if (!modifiedClasses.contains(qualified)) {
                modifiedClasses.add(qualified);
            }
        }
        return totalSites;
    }

    private int runSingleIteration(Library library, Set<String> modifiedSet) {
        MethodHierarchy hierarchy = MethodHierarchy.build(library);
        Map<String, List<String>> supersByClass = buildSuperMap(library);
        Map<String, List<String>> subsByClass = buildSubMap(library, supersByClass);
        Set<String> reflectedClasses = collectReflectedClasses(library);
        Set<String> reflectedMethodNames = collectReflectedMethodNames(library);
        Set<MethodHierarchy.MemberKey> pinnedRoots = collectPinnedRoots(library, hierarchy,
                reflectedClasses, reflectedMethodNames);

        Map<MethodHierarchy.MemberKey, Set<MethodHierarchy.MemberKey>> partitions = buildPartitionsByRoot(
                library, hierarchy);
        Map<MethodHierarchy.MemberKey, BinaryIntHelper> pureBinaryHelpers = collectPureBinaryIntHelpers(
                library);
        Map<MethodHierarchy.MemberKey, MethodCfg> cfgCache = new HashMap<>();

        Map<MethodHierarchy.MemberKey, ConstSet[]> paramLattice = new HashMap<>();
        Set<MethodHierarchy.MemberKey> reachableRoots = new LinkedHashSet<>();
        Set<MethodHierarchy.MemberKey> calledNonEntryRoots = new HashSet<>();
        Deque<MethodHierarchy.MemberKey> worklist = new ArrayDeque<>();
        Set<MethodHierarchy.MemberKey> inQueue = new HashSet<>();

        List<MethodHierarchy.MemberKey> sortedPinned = new ArrayList<>(pinnedRoots);
        sortedPinned.sort(MEMBER_KEY_ORDER);
        for (MethodHierarchy.MemberKey root : sortedPinned) {
            Type[] args = Type.getArgumentTypes(root.descriptor());
            ConstSet[] topArgs = new ConstSet[args.length];
            Arrays.fill(topArgs, ConstSet.TOP);
            paramLattice.put(root, topArgs);
            reachableRoots.add(root);
            if (inQueue.add(root)) {
                worklist.add(root);
            }
        }

        while (!worklist.isEmpty()) {
            MethodHierarchy.MemberKey root = worklist.poll();
            inQueue.remove(root);
            ConstSet[] currentParams = paramLattice.get(root);
            if (currentParams == null) {
                continue;
            }
            for (MethodHierarchy.MemberKey member : partitions.getOrDefault(root, Set.of(root))) {
                if (!library.contains(member.owner())) {
                    continue;
                }
                ClassNode classNode = library.require(member.owner()).classNode();
                MethodNode method = findMethod(classNode, member.name(), member.descriptor());
                if (method == null || !DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                MethodCfg cfg = cfgCache.computeIfAbsent(member, ignored -> buildCfg(method));
                SimulationOutput sim = simulateMethod(method, cfg, currentParams,
                        pureBinaryHelpers);
                for (CallObservation obs : sim.calls()) {
                    MethodHierarchy.MemberKey calleeRoot = resolveCalleeRoot(library, hierarchy,
                            supersByClass, obs.call);
                    if (calleeRoot == null) {
                        continue;
                    }
                    if (!pinnedRoots.contains(calleeRoot)) {
                        calledNonEntryRoots.add(calleeRoot);
                    }
                    Type[] calleeArgs = Type.getArgumentTypes(calleeRoot.descriptor());
                    ConstSet[] existing = paramLattice.get(calleeRoot);
                    boolean changed = false;
                    if (existing == null) {
                        existing = new ConstSet[calleeArgs.length];
                        Arrays.fill(existing, ConstSet.BOT);
                        paramLattice.put(calleeRoot, existing);
                        changed = true;
                    }
                    if (reachableRoots.add(calleeRoot)) {
                        changed = true;
                    }
                    for (int i = 0; i < calleeArgs.length && i < obs.argValues.length; i++) {
                        ConstSet merged = existing[i].merge(obs.argValues[i]);
                        if (!merged.equals(existing[i])) {
                            existing[i] = merged;
                            changed = true;
                        }
                    }
                    if (changed && inQueue.add(calleeRoot)) {
                        worklist.add(calleeRoot);
                    }
                }
            }
        }

        int sitesPatched = 0;

        List<MethodHierarchy.MemberKey> sortedReachable = new ArrayList<>(reachableRoots);
        sortedReachable.sort(MEMBER_KEY_ORDER);

        for (MethodHierarchy.MemberKey root : sortedReachable) {
            if (pinnedRoots.contains(root) || !calledNonEntryRoots.contains(root)
                    || "<init>".equals(root.name()) || "<clinit>".equals(root.name())) {
                continue;
            }
            ConstSet[] finalParams = paramLattice.get(root);
            if (finalParams == null) {
                continue;
            }
            List<MethodHierarchy.MemberKey> members = new ArrayList<>(
                    partitions.getOrDefault(root, Set.of(root)));
            members.sort(MEMBER_KEY_ORDER);

            for (MethodHierarchy.MemberKey member : members) {
                if (!library.contains(member.owner())) {
                    continue;
                }
                ClassEntry entry = library.require(member.owner());
                MethodNode method = findMethod(entry.classNode(), member.name(),
                        member.descriptor());
                if (method == null || !DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                MethodCfg cfg = cfgCache.computeIfAbsent(member, ignored -> buildCfg(method));
                SimulationOutput sim = simulateMethod(method, cfg, finalParams, pureBinaryHelpers);
                int folded = applyVerifiedGuardFolds(entry.internalName(), method, cfg, sim,
                        pureBinaryHelpers);
                int obfConstHits = foldConstantObfuscationUses(entry.internalName(), method,
                        finalParams);
                int cleanupHits = RedundantGotoTransformer.cleanMethod(entry.internalName(),
                        method);
                if (folded > 0 || obfConstHits > 0 || cleanupHits > 0) {
                    DeadCodeTransformer.removeDeadCode(entry.internalName(), method);
                    sitesPatched += folded + obfConstHits + cleanupHits;
                    modifiedSet.add(entry.qualifiedId());
                }
            }
        }

        sitesPatched += removeUnusedDummyParameters(library, supersByClass, subsByClass,
                pinnedRoots, calledNonEntryRoots, partitions, modifiedSet);

        return sitesPatched;
    }

    private int foldConstantObfuscationUses(String ownerInternalName, MethodNode method,
            ConstSet[] finalParams) {
        Map<Integer, Integer> singleConstParamBySlot = collectImmutableSingleConstParams(method,
                finalParams);
        if (singleConstParamBySlot.isEmpty()) {
            return 0;
        }
        Frame<SourceValue>[] frames;
        try {
            frames = DeobInsnUtils.analyzeSources(ownerInternalName, method);
        } catch (AnalyzerException ignored) {
            return 0;
        }
        AbstractInsnNode[] insns = method.instructions.toArray();
        IdentityHashMap<AbstractInsnNode, Integer> indexOf = new IdentityHashMap<>(insns.length);
        for (int i = 0; i < insns.length; i++) {
            indexOf.put(insns[i], i);
        }
        IdentityHashMap<AbstractInsnNode, Integer> consumerCounts = countSourceConsumers(insns,
                frames);

        int hits = 0;
        for (int i = 0; i < insns.length; i++) {
            AbstractInsnNode insn = insns[i];
            if (!isAttached(method, insn) || i >= frames.length || frames[i] == null) {
                continue;
            }
            int op = insn.getOpcode();
            Frame<SourceValue> frame = frames[i];
            int stackSize = frame.getStackSize();
            if (op == Opcodes.IXOR && stackSize >= 2) {
                SourceValue lhs = frame.getStack(stackSize - 2);
                SourceValue rhs = frame.getStack(stackSize - 1);
                AbstractInsnNode lhsProd = singleProducer(lhs, consumerCounts);
                AbstractInsnNode rhsProd = singleProducer(rhs, consumerCounts);
                if (lhsProd == null || rhsProd == null || !isAttached(method, lhsProd)
                        || !isAttached(method, rhsProd)) {
                    continue;
                }
                if (DeobInsnUtils.hasLabelBetween(lhsProd, insn)
                        || DeobInsnUtils.hasLabelBetween(rhsProd, insn)) {
                    continue;
                }
                Integer paramVal = immutableParamConstant(lhsProd, singleConstParamBySlot);
                OptionalInt constVal = DeobInsnUtils.intConstantValue(rhsProd);
                if (paramVal != null && constVal.isPresent()) {
                    method.instructions.remove(lhsProd);
                    method.instructions.remove(rhsProd);
                    method.instructions.set(insn,
                            DeobInsnUtils.pushIntInsn(paramVal ^ constVal.getAsInt()));
                    hits++;
                    continue;
                }
                paramVal = immutableParamConstant(rhsProd, singleConstParamBySlot);
                constVal = DeobInsnUtils.intConstantValue(lhsProd);
                if (paramVal != null && constVal.isPresent()) {
                    method.instructions.remove(lhsProd);
                    method.instructions.remove(rhsProd);
                    method.instructions.set(insn,
                            DeobInsnUtils.pushIntInsn(constVal.getAsInt() ^ paramVal));
                    hits++;
                }
            } else if (op >= Opcodes.IF_ICMPEQ && op <= Opcodes.IF_ICMPLE && stackSize >= 2) {
                SourceValue lhs = frame.getStack(stackSize - 2);
                SourceValue rhs = frame.getStack(stackSize - 1);
                AbstractInsnNode lhsProd = singleProducer(lhs, consumerCounts);
                AbstractInsnNode rhsProd = singleProducer(rhs, consumerCounts);
                if (lhsProd == null || rhsProd == null || !isAttached(method, lhsProd)
                        || !isAttached(method, rhsProd)) {
                    continue;
                }
                Integer lhsParam = immutableParamConstant(lhsProd, singleConstParamBySlot);
                if (lhsParam != null && isBitwiseComplementInsn(rhsProd, indexOf, frames)) {
                    method.instructions.set(lhsProd, DeobInsnUtils.pushIntInsn(lhsParam));
                    hits++;
                    continue;
                }
                Integer rhsParam = immutableParamConstant(rhsProd, singleConstParamBySlot);
                if (rhsParam != null && isBitwiseComplementInsn(lhsProd, indexOf, frames)) {
                    method.instructions.set(rhsProd, DeobInsnUtils.pushIntInsn(rhsParam));
                    hits++;
                }
            }
        }
        return hits;
    }

    private static Map<Integer, Integer> collectImmutableSingleConstParams(MethodNode method,
            ConstSet[] finalParams) {
        Map<Integer, Integer> result = new HashMap<>();
        int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        Type[] args = Type.getArgumentTypes(method.desc);
        for (int i = 0; i < args.length && i < finalParams.length; i++) {
            ConstSet cs = finalParams[i];
            if (isDummyCandidateType(args[i]) && cs != null && !cs.top && cs.values.length == 1) {
                result.put(slot, cs.values[0]);
            }
            slot += args[i].getSize();
        }
        if (result.isEmpty()) {
            return result;
        }
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof VarInsnNode v && isStoreOpcode(v.getOpcode())) {
                result.remove(v.var);
            } else if (insn instanceof IincInsnNode ii) {
                result.remove(ii.var);
            }
        }
        return result;
    }

    private static AbstractInsnNode singleProducer(SourceValue value,
            IdentityHashMap<AbstractInsnNode, Integer> consumerCounts) {
        if (value == null || value.insns == null || value.insns.size() != 1) {
            return null;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        return consumerCounts.getOrDefault(producer, 0) == 1 ? producer : null;
    }

    private static Integer immutableParamConstant(AbstractInsnNode insn,
            Map<Integer, Integer> singleConstParamBySlot) {
        if (insn instanceof VarInsnNode load && load.getOpcode() == Opcodes.ILOAD) {
            return singleConstParamBySlot.get(load.var);
        }
        return null;
    }

    private static boolean isBitwiseComplementInsn(AbstractInsnNode insn,
            IdentityHashMap<AbstractInsnNode, Integer> indexOf, Frame<SourceValue>[] frames) {
        if (insn.getOpcode() != Opcodes.IXOR) {
            return false;
        }
        Integer idx = indexOf.get(insn);
        if (idx == null || idx >= frames.length || frames[idx] == null
                || frames[idx].getStackSize() < 2) {
            return false;
        }
        Frame<SourceValue> f = frames[idx];
        return isConstMinusOne(f.getStack(f.getStackSize() - 1))
                || isConstMinusOne(f.getStack(f.getStackSize() - 2));
    }

    private static boolean isConstMinusOne(SourceValue value) {
        if (value == null || value.insns == null || value.insns.size() != 1) {
            return false;
        }
        OptionalInt cst = DeobInsnUtils.intConstantValue(value.insns.iterator().next());
        return cst.isPresent() && cst.getAsInt() == -1;
    }

    private int applyVerifiedGuardFolds(String ownerInternalName, MethodNode method, MethodCfg cfg,
            SimulationOutput sim,
            Map<MethodHierarchy.MemberKey, BinaryIntHelper> pureBinaryHelpers) {
        if (sim.foldedBranches().isEmpty() && sim.deadDivRems().isEmpty()) {
            return 0;
        }

        Frame<SourceValue>[] sourceFrames;
        try {
            sourceFrames = DeobInsnUtils.analyzeSources(ownerInternalName, method);
        } catch (AnalyzerException ignored) {
            return 0;
        }
        IdentityHashMap<AbstractInsnNode, Integer> consumerCounts = countSourceConsumers(cfg.insns,
                sourceFrames);
        Set<Integer> paramSlots = collectParamSlots(method);

        int applied = 0;

        List<Integer> sortedDivRems = new ArrayList<>(sim.deadDivRems());
        Collections.sort(sortedDivRems);
        for (int divIdx : sortedDivRems) {
            AbstractInsnNode divInsn = cfg.insns[divIdx];
            if (!isAttached(method, divInsn)) {
                continue;
            }
            int sinkIdx = cfg.nextRealIndex(divIdx);
            AbstractInsnNode sink = sinkIdx >= 0 ? cfg.insns[sinkIdx] : null;
            if (sink == null || !isAttached(method, sink)) {
                continue;
            }
            boolean validSink = sink.getOpcode() == Opcodes.POP
                    || (sink instanceof VarInsnNode store && store.getOpcode() == Opcodes.ISTORE
                            && !cfg.isLocalLiveAfter(sinkIdx, store.var));
            if (!validSink || DeobInsnUtils.hasLabelBetween(divInsn, sink)) {
                continue;
            }
            if (divIdx >= sourceFrames.length || sourceFrames[divIdx] == null) {
                continue;
            }
            Frame<SourceValue> divFrame = sourceFrames[divIdx];
            if (divFrame.getStackSize() < 2) {
                continue;
            }
            Set<AbstractInsnNode> toRemove = newIdentitySet();
            boolean[] touchesParam = new boolean[1];
            SourceValue lhs = divFrame.getStack(divFrame.getStackSize() - 2);
            SourceValue rhs = divFrame.getStack(divFrame.getStackSize() - 1);
            if (collectPureGuardTree(lhs, cfg.insns, sourceFrames, consumerCounts, paramSlots,
                    pureBinaryHelpers, touchesParam, toRemove)
                    && collectPureGuardTree(rhs, cfg.insns, sourceFrames, consumerCounts,
                            paramSlots, pureBinaryHelpers, touchesParam, toRemove)
                    && touchesParam[0]) {
                boolean allAttached = true;
                for (AbstractInsnNode node : toRemove) {
                    if (!isAttached(method, node)) {
                        allAttached = false;
                        break;
                    }
                }
                if (allAttached) {
                    for (AbstractInsnNode node : toRemove) {
                        method.instructions.remove(node);
                    }
                    method.instructions.remove(divInsn);
                    method.instructions.remove(sink);
                    applied++;
                }
            }
        }

        List<Integer> sortedBranches = new ArrayList<>(sim.foldedBranches().keySet());
        Collections.sort(sortedBranches);
        for (int branchIdx : sortedBranches) {
            AbstractInsnNode insn = cfg.insns[branchIdx];
            if (!(insn instanceof JumpInsnNode jump) || !isAttached(method, jump)) {
                continue;
            }
            int outcome = sim.foldedBranches().get(branchIdx);
            if (outcome == 0) {
                continue;
            }

            AbstractInsnNode deadBranchStart = outcome > 0
                    ? DeobInsnUtils.nextReal(jump)
                    : DeobInsnUtils.nextReal(jump.label);
            AbstractInsnNode liveBranchStart = outcome > 0
                    ? DeobInsnUtils.nextReal(jump.label)
                    : DeobInsnUtils.nextReal(jump);
            LabelNode deadStop = outcome > 0 ? jump.label : null;
            if (!isJagexDummyDeadBlock(deadBranchStart, deadStop)
                    && !isBooleanNegationTernary(deadBranchStart, liveBranchStart)) {
                continue;
            }

            if (branchIdx >= sourceFrames.length || sourceFrames[branchIdx] == null) {
                continue;
            }
            Frame<SourceValue> frame = sourceFrames[branchIdx];
            int op = jump.getOpcode();
            int operandCount = (op >= Opcodes.IF_ICMPEQ && op <= Opcodes.IF_ICMPLE) ? 2 : 1;
            if (frame.getStackSize() < operandCount) {
                continue;
            }

            Set<AbstractInsnNode> pureOperands = newIdentitySet();
            boolean[] touchesParam = new boolean[1];
            boolean allPure = true;
            for (int i = 0; i < operandCount; i++) {
                SourceValue sv = frame.getStack(frame.getStackSize() - operandCount + i);
                if (!collectPureGuardTree(sv, cfg.insns, sourceFrames, consumerCounts, paramSlots,
                        pureBinaryHelpers, touchesParam, pureOperands)) {
                    allPure = false;
                    break;
                }
            }
            if (!touchesParam[0]) {
                continue;
            }

            if (allPure && allAttached(method, pureOperands)) {
                for (AbstractInsnNode deadOp : pureOperands) {
                    method.instructions.remove(deadOp);
                }
            } else {
                for (int i = 0; i < operandCount; i++) {
                    method.instructions.insertBefore(jump, new InsnNode(Opcodes.POP));
                }
            }

            if (outcome > 0) {
                jump.setOpcode(Opcodes.GOTO);
            } else {
                method.instructions.remove(jump);
            }
            applied++;
        }

        return applied;
    }

    private int removeUnusedDummyParameters(Library library,
            Map<String, List<String>> supersByClass, Map<String, List<String>> subsByClass,
            Set<MethodHierarchy.MemberKey> pinnedRoots,
            Set<MethodHierarchy.MemberKey> calledNonEntryRoots,
            Map<MethodHierarchy.MemberKey, Set<MethodHierarchy.MemberKey>> partitions,
            Set<String> modifiedSet) {
        Map<String, Set<String>> reservedSignaturesByClass = new HashMap<>();
        for (ClassEntry entry : library.entries()) {
            Set<String> sigs = new HashSet<>();
            for (MethodNode method : entry.classNode().methods) {
                sigs.add(overloadKey(method.name, method.desc));
            }
            reservedSignaturesByClass.put(entry.internalName(), sigs);
        }

        List<MethodHierarchy.MemberKey> candidateRoots = new ArrayList<>(calledNonEntryRoots);
        candidateRoots.sort(MEMBER_KEY_ORDER);

        List<ParameterRewriter.RewritePlan> plans = new ArrayList<>();
        for (MethodHierarchy.MemberKey root : candidateRoots) {
            if (pinnedRoots.contains(root) || "<init>".equals(root.name())
                    || "<clinit>".equals(root.name())) {
                continue;
            }
            Type[] argTypes = Type.getArgumentTypes(root.descriptor());
            if (argTypes.length == 0) {
                continue;
            }
            Set<MethodHierarchy.MemberKey> members = partitions.getOrDefault(root, Set.of(root));
            boolean[] used = new boolean[argTypes.length];
            boolean hasConcrete = false;
            boolean eligible = true;
            boolean isVirtual = false;

            for (MethodHierarchy.MemberKey member : members) {
                if (!library.contains(member.owner())) {
                    eligible = false;
                    break;
                }
                ClassNode classNode = library.require(member.owner()).classNode();
                MethodNode method = findMethod(classNode, member.name(), member.descriptor());
                if (method == null) {
                    continue;
                }
                if ((method.access & Opcodes.ACC_NATIVE) != 0
                        || this.abiGuard.isProtectedMethod(library.name(), member.owner(),
                                member.name(), member.descriptor(), method.access)) {
                    eligible = false;
                    break;
                }
                if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) {
                    isVirtual = true;
                }
                if (!DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                hasConcrete = true;
                markUsedParameters(method, argTypes, used);
            }
            if (!eligible || !hasConcrete) {
                continue;
            }

            List<Integer> unusedDummyIndices = new ArrayList<>();
            for (int i = 0; i < argTypes.length; i++) {
                if (!used[i] && isDummyCandidateType(argTypes[i])) {
                    unusedDummyIndices.add(i);
                }
            }
            if (unusedDummyIndices.isEmpty()) {
                continue;
            }

            List<Integer> kept = selectCollisionFreeKeptIndices(library, root, members,
                    argTypes.length, unusedDummyIndices, supersByClass, subsByClass,
                    reservedSignaturesByClass);
            if (kept == null || kept.size() == argTypes.length) {
                continue;
            }

            String newDesc = ParameterRewriter.buildNewDescriptor(root.descriptor(), kept);
            String newSig = overloadKey(root.name(), newDesc);
            List<MethodHierarchy.MemberKey> sortedMembers = new ArrayList<>(members);
            sortedMembers.sort(MEMBER_KEY_ORDER);
            for (MethodHierarchy.MemberKey member : sortedMembers) {
                reservedSignaturesByClass
                        .computeIfAbsent(member.owner(), ignored -> new HashSet<>()).add(newSig);
                plans.add(new ParameterRewriter.RewritePlan(member.owner(), member.name(),
                        member.descriptor(), newDesc, kept, isVirtual));
            }
        }

        if (plans.isEmpty()) {
            return 0;
        }

        List<String> modifiedList = new ArrayList<>();
        int sites = ParameterRewriter.apply(library, plans, modifiedList);
        modifiedSet.addAll(modifiedList);
        return sites;
    }

    private static List<Integer> selectCollisionFreeKeptIndices(Library library,
            MethodHierarchy.MemberKey root, Set<MethodHierarchy.MemberKey> members, int argCount,
            List<Integer> unusedDummyIndices, Map<String, List<String>> supersByClass,
            Map<String, List<String>> subsByClass,
            Map<String, Set<String>> reservedSignaturesByClass) {
        List<Integer> dropAll = keptExcept(argCount, unusedDummyIndices);
        String dropAllDesc = ParameterRewriter.buildNewDescriptor(root.descriptor(), dropAll);
        if (!hasHierarchySignatureCollision(library, members, overloadKey(root.name(), dropAllDesc),
                supersByClass, subsByClass, reservedSignaturesByClass)) {
            return dropAll;
        }
        if (unusedDummyIndices.size() > 1) {
            for (int singleDrop : unusedDummyIndices) {
                List<Integer> dropOne = keptExcept(argCount, List.of(singleDrop));
                String dropOneDesc = ParameterRewriter.buildNewDescriptor(root.descriptor(),
                        dropOne);
                if (!hasHierarchySignatureCollision(library, members,
                        overloadKey(root.name(), dropOneDesc), supersByClass, subsByClass,
                        reservedSignaturesByClass)) {
                    return dropOne;
                }
            }
        }
        return null;
    }

    private static boolean hasHierarchySignatureCollision(Library library,
            Set<MethodHierarchy.MemberKey> members, String candidateSig,
            Map<String, List<String>> supersByClass, Map<String, List<String>> subsByClass,
            Map<String, Set<String>> reservedSignaturesByClass) {
        Set<String> relatedClasses = new HashSet<>();
        Deque<String> upQueue = new ArrayDeque<>();
        Deque<String> downQueue = new ArrayDeque<>();
        for (MethodHierarchy.MemberKey member : members) {
            if (relatedClasses.add(member.owner())) {
                upQueue.add(member.owner());
                downQueue.add(member.owner());
            }
        }
        Set<String> visitedUp = new HashSet<>(relatedClasses);
        while (!upQueue.isEmpty()) {
            String current = upQueue.poll();
            for (String sup : supersByClass.getOrDefault(current, List.of())) {
                if (visitedUp.add(sup)) {
                    relatedClasses.add(sup);
                    upQueue.add(sup);
                }
            }
        }
        Set<String> visitedDown = new HashSet<>(relatedClasses);
        while (!downQueue.isEmpty()) {
            String current = downQueue.poll();
            for (String sub : subsByClass.getOrDefault(current, List.of())) {
                if (visitedDown.add(sub)) {
                    relatedClasses.add(sub);
                    downQueue.add(sub);
                }
            }
        }
        for (String cls : relatedClasses) {
            if (reservedSignaturesByClass.getOrDefault(cls, Set.of()).contains(candidateSig)) {
                return true;
            }
            if (!library.contains(cls) && externalClassHasSignature(cls, candidateSig)) {
                return true;
            }
        }
        return false;
    }

    private static boolean externalClassHasSignature(String internalName, String overloadKey) {
        int paren = overloadKey.indexOf('(');
        if (paren <= 0) {
            return false;
        }
        String name = overloadKey.substring(0, paren);
        String paramDesc = overloadKey.substring(paren);
        try {
            Class<?> loaded = Class.forName(internalName.replace('/', '.'), false,
                    DummyParameterTransformer.class.getClassLoader());
            for (java.lang.reflect.Method method : loaded.getDeclaredMethods()) {
                if (name.equals(method.getName()) && paramDesc
                        .equals(parameterDescriptor(Type.getMethodDescriptor(method)))) {
                    return true;
                }
            }
            return false;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    private static String overloadKey(String name, String desc) {
        return name + parameterDescriptor(desc);
    }

    private static String parameterDescriptor(String methodDescriptor) {
        int closeParen = methodDescriptor.indexOf(')');
        return closeParen >= 0 ? methodDescriptor.substring(0, closeParen + 1) : methodDescriptor;
    }

    private static List<Integer> keptExcept(int argCount, List<Integer> dropped) {
        Set<Integer> dropSet = new HashSet<>(dropped);
        List<Integer> kept = new ArrayList<>(argCount - dropSet.size());
        for (int i = 0; i < argCount; i++) {
            if (!dropSet.contains(i)) {
                kept.add(i);
            }
        }
        return kept;
    }

    private int removeDeadWriteOnlyPrimitiveFields(Library library, Set<String> modifiedSet) {
        Set<String> reflectiveFields = DeobInsnUtils.collectReflectiveFieldNames(library);
        Map<FieldKey, FieldNode> candidates = new TreeMap<>(Comparator.comparing(FieldKey::owner)
                .thenComparing(FieldKey::name).thenComparing(FieldKey::desc));

        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            if (SHARED_SIGNLINK_OWNERS.contains(classNode.name)
                    || MappingValidator.PINNED_ENTRY_CLASSES.contains(classNode.name)) {
                continue;
            }
            for (FieldNode field : classNode.fields) {
                if ((field.access & Opcodes.ACC_STATIC) == 0
                        || (field.access & (Opcodes.ACC_FINAL | Opcodes.ACC_VOLATILE)) != 0) {
                    continue;
                }
                if (!isPrimitiveDescriptor(field.desc)) {
                    continue;
                }
                if (this.abiGuard.isProtectedField(library.name(), classNode.name, field.name,
                        field.desc)) {
                    continue;
                }
                if (reflectiveFields.contains(field.name)) {
                    continue;
                }
                candidates.put(new FieldKey(classNode.name, field.name, field.desc), field);
            }
        }
        if (candidates.isEmpty()) {
            return 0;
        }

        Set<FieldKey> disqualified = new HashSet<>();
        Map<FieldKey, List<FieldInsnNode>> pureConstPuts = new HashMap<>();

        for (ClassEntry entry : library.entries()) {
            for (MethodNode method : entry.classNode().methods) {
                if (!DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (!(insn instanceof FieldInsnNode fi)) {
                        continue;
                    }
                    FieldKey key = new FieldKey(fi.owner, fi.name, fi.desc);
                    if (!candidates.containsKey(key)) {
                        continue;
                    }
                    if (fi.getOpcode() == Opcodes.GETSTATIC) {
                        disqualified.add(key);
                    } else if (fi.getOpcode() == Opcodes.PUTSTATIC) {
                        AbstractInsnNode prev = DeobInsnUtils.previousReal(fi);
                        if (prev != null && isSimplePrimitiveConst(prev)
                                && !DeobInsnUtils.hasLabelBetween(prev, fi)) {
                            pureConstPuts.computeIfAbsent(key, ignored -> new ArrayList<>())
                                    .add(fi);
                        } else {
                            disqualified.add(key);
                        }
                    } else {
                        disqualified.add(key);
                    }
                }
            }
        }

        Set<FieldKey> deadFields = new LinkedHashSet<>();
        for (FieldKey key : candidates.keySet()) {
            if (!disqualified.contains(key)) {
                deadFields.add(key);
            }
        }
        if (deadFields.isEmpty()) {
            return 0;
        }

        int sites = 0;
        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            boolean classModified = false;
            List<MethodNode> emptyClinits = new ArrayList<>();
            for (MethodNode method : classNode.methods) {
                if (!DeobInsnUtils.hasCode(method)) {
                    continue;
                }
                boolean methodModified = false;
                List<AbstractInsnNode> snapshot = snapshotInstructions(method);
                for (AbstractInsnNode insn : snapshot) {
                    if (!isAttached(method, insn) || !(insn instanceof FieldInsnNode put)
                            || put.getOpcode() != Opcodes.PUTSTATIC) {
                        continue;
                    }
                    FieldKey key = new FieldKey(put.owner, put.name, put.desc);
                    if (!deadFields.contains(key)) {
                        continue;
                    }
                    AbstractInsnNode prev = DeobInsnUtils.previousReal(put);
                    if (prev != null && isSimplePrimitiveConst(prev)
                            && !DeobInsnUtils.hasLabelBetween(prev, put)) {
                        method.instructions.remove(prev);
                        method.instructions.remove(put);
                        sites++;
                        methodModified = true;
                        classModified = true;
                    }
                }
                if (methodModified && "<clinit>".equals(method.name) && isOnlyReturn(method)) {
                    emptyClinits.add(method);
                }
            }
            if (!emptyClinits.isEmpty()) {
                classNode.methods.removeAll(emptyClinits);
            }
            boolean removedAny = classNode.fields.removeIf(
                    f -> deadFields.contains(new FieldKey(classNode.name, f.name, f.desc)));
            if (removedAny) {
                sites++;
                classModified = true;
            }
            if (classModified) {
                modifiedSet.add(entry.qualifiedId());
            }
        }
        return sites;
    }

    private static boolean isOnlyReturn(MethodNode method) {
        AbstractInsnNode first = DeobInsnUtils.firstReal(method);
        return first != null && first.getOpcode() == Opcodes.RETURN
                && DeobInsnUtils.nextReal(first) == null;
    }

    private static MethodCfg buildCfg(MethodNode method) {
        AbstractInsnNode[] insns = method.instructions.toArray();
        int n = insns.length;
        boolean[] isLeader = new boolean[n];
        if (n > 0) {
            isLeader[0] = true;
        }
        Map<LabelNode, Integer> labelToInsn = new HashMap<>();
        for (int i = 0; i < n; i++) {
            if (insns[i] instanceof LabelNode label) {
                labelToInsn.put(label, i);
            }
        }
        for (int i = 0; i < n; i++) {
            AbstractInsnNode insn = insns[i];
            if (insn instanceof JumpInsnNode jump) {
                Integer target = labelToInsn.get(jump.label);
                if (target != null) {
                    isLeader[target] = true;
                }
                if (i + 1 < n) {
                    isLeader[i + 1] = true;
                }
            } else if (insn instanceof TableSwitchInsnNode ts) {
                markLabelLeader(labelToInsn, ts.dflt, isLeader);
                for (LabelNode label : ts.labels) {
                    markLabelLeader(labelToInsn, label, isLeader);
                }
                if (i + 1 < n) {
                    isLeader[i + 1] = true;
                }
            } else if (insn instanceof LookupSwitchInsnNode ls) {
                markLabelLeader(labelToInsn, ls.dflt, isLeader);
                for (LabelNode label : ls.labels) {
                    markLabelLeader(labelToInsn, label, isLeader);
                }
                if (i + 1 < n) {
                    isLeader[i + 1] = true;
                }
            } else if (DeobInsnUtils.isUnconditionalTerminator(insn.getOpcode()) && i + 1 < n) {
                isLeader[i + 1] = true;
            }
        }
        for (TryCatchBlockNode tc : method.tryCatchBlocks) {
            markLabelLeader(labelToInsn, tc.start, isLeader);
            markLabelLeader(labelToInsn, tc.end, isLeader);
            markLabelLeader(labelToInsn, tc.handler, isLeader);
        }

        List<BasicBlock> blocks = new ArrayList<>();
        int[] insnToBlock = new int[n];
        int currentStart = 0;
        for (int i = 1; i < n; i++) {
            if (isLeader[i]) {
                int blockId = blocks.size();
                blocks.add(new BasicBlock(blockId, currentStart, i));
                for (int k = currentStart; k < i; k++) {
                    insnToBlock[k] = blockId;
                }
                currentStart = i;
            }
        }
        if (n > 0) {
            int blockId = blocks.size();
            blocks.add(new BasicBlock(blockId, currentStart, n));
            for (int k = currentStart; k < n; k++) {
                insnToBlock[k] = blockId;
            }
        }

        Map<LabelNode, Integer> labelToBlock = new HashMap<>();
        for (Map.Entry<LabelNode, Integer> entry : labelToInsn.entrySet()) {
            labelToBlock.put(entry.getKey(), insnToBlock[entry.getValue()]);
        }

        int blockCount = blocks.size();
        List<List<Integer>> normalSuccs = new ArrayList<>(blockCount);
        List<List<Integer>> excSuccs = new ArrayList<>(blockCount);
        for (int b = 0; b < blockCount; b++) {
            normalSuccs.add(new ArrayList<>(2));
            excSuccs.add(new ArrayList<>(1));
        }

        for (int b = 0; b < blockCount; b++) {
            BasicBlock block = blocks.get(b);
            List<Integer> succs = normalSuccs.get(b);
            AbstractInsnNode lastReal = null;
            for (int i = block.endInsnExclusive() - 1; i >= block.startInsn(); i--) {
                if (!DeobInsnUtils.isMetadata(insns[i])) {
                    lastReal = insns[i];
                    break;
                }
            }
            if (lastReal == null) {
                if (b + 1 < blockCount) {
                    succs.add(b + 1);
                }
            } else if (lastReal instanceof JumpInsnNode jump) {
                Integer target = labelToBlock.get(jump.label);
                if (target != null) {
                    succs.add(target);
                }
                if (jump.getOpcode() != Opcodes.GOTO && b + 1 < blockCount) {
                    succs.add(b + 1);
                }
            } else if (lastReal instanceof TableSwitchInsnNode ts) {
                addLabelBlock(labelToBlock, ts.dflt, succs);
                for (LabelNode label : ts.labels) {
                    addLabelBlock(labelToBlock, label, succs);
                }
            } else if (lastReal instanceof LookupSwitchInsnNode ls) {
                addLabelBlock(labelToBlock, ls.dflt, succs);
                for (LabelNode label : ls.labels) {
                    addLabelBlock(labelToBlock, label, succs);
                }
            } else if (!DeobInsnUtils.isUnconditionalTerminator(lastReal.getOpcode())
                    && b + 1 < blockCount) {
                succs.add(b + 1);
            }

            for (TryCatchBlockNode tc : method.tryCatchBlocks) {
                Integer startIdx = labelToInsn.get(tc.start);
                Integer endIdx = labelToInsn.get(tc.end);
                Integer handlerBlock = labelToBlock.get(tc.handler);
                if (startIdx != null && endIdx != null && handlerBlock != null
                        && block.startInsn() >= startIdx && block.startInsn() < endIdx
                        && !excSuccs.get(b).contains(handlerBlock)) {
                    excSuccs.get(b).add(handlerBlock);
                }
            }
        }

        BitSet[] liveIn = new BitSet[blockCount];
        BitSet[] liveOut = new BitSet[blockCount];
        for (int b = 0; b < blockCount; b++) {
            liveIn[b] = new BitSet();
            liveOut[b] = new BitSet();
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int b = blockCount - 1; b >= 0; b--) {
                BasicBlock block = blocks.get(b);
                BitSet out = new BitSet();
                for (int succ : normalSuccs.get(b)) {
                    out.or(liveIn[succ]);
                }
                BitSet excLive = new BitSet();
                for (int handler : excSuccs.get(b)) {
                    excLive.or(liveIn[handler]);
                }
                out.or(excLive);
                BitSet in = computeLivenessBackwards(insns, block.startInsn(),
                        block.endInsnExclusive(), out, excLive);
                if (!out.equals(liveOut[b]) || !in.equals(liveIn[b])) {
                    liveOut[b] = out;
                    liveIn[b] = in;
                    changed = true;
                }
            }
        }

        return new MethodCfg(insns, blocks, insnToBlock, labelToBlock, excSuccs, liveIn, liveOut);
    }

    private static void addLabelBlock(Map<LabelNode, Integer> labelToBlock, LabelNode label,
            List<Integer> targetList) {
        Integer blockId = labelToBlock.get(label);
        if (blockId != null && !targetList.contains(blockId)) {
            targetList.add(blockId);
        }
    }

    private static BitSet computeLivenessBackwards(AbstractInsnNode[] insns, int startInclusive,
            int endExclusive, BitSet initialLive, BitSet excLive) {
        BitSet live = (BitSet) initialLive.clone();
        boolean hasExc = !excLive.isEmpty();
        for (int i = endExclusive - 1; i >= startInclusive; i--) {
            AbstractInsnNode insn = insns[i];
            int op = insn.getOpcode();
            if (op < 0) {
                continue;
            }
            if (hasExc) {
                live.or(excLive);
            }
            if (insn instanceof VarInsnNode v) {
                switch (op) {
                    case Opcodes.ISTORE, Opcodes.FSTORE, Opcodes.ASTORE -> live.clear(v.var);
                    case Opcodes.LSTORE, Opcodes.DSTORE -> {
                        live.clear(v.var);
                        live.clear(v.var + 1);
                    }
                    case Opcodes.ILOAD, Opcodes.FLOAD, Opcodes.ALOAD -> live.set(v.var);
                    case Opcodes.LLOAD, Opcodes.DLOAD -> {
                        live.set(v.var);
                        live.set(v.var + 1);
                    }
                    default -> {
                    }
                }
            } else if (insn instanceof IincInsnNode ii) {
                live.set(ii.var);
            }
        }
        return live;
    }

    private static void markLabelLeader(Map<LabelNode, Integer> labelToInsn, LabelNode label,
            boolean[] isLeader) {
        Integer idx = labelToInsn.get(label);
        if (idx != null) {
            isLeader[idx] = true;
        }
    }

    private static SimulationOutput simulateMethod(MethodNode method, MethodCfg cfg,
            ConstSet[] paramValues,
            Map<MethodHierarchy.MemberKey, BinaryIntHelper> pureBinaryHelpers) {
        List<BasicBlock> blocks = cfg.blocks;
        int blockCount = blocks.size();
        if (blockCount == 0) {
            return new SimulationOutput(List.of(), Map.of(), Set.of());
        }

        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
        Type[] argTypes = Type.getArgumentTypes(method.desc);
        int maxLocals = Math.max(method.maxLocals, computeMinimumLocals(method));
        ConstSet[] entryLocals = new ConstSet[maxLocals + 2];
        Arrays.fill(entryLocals, ConstSet.TOP);
        int slot = isStatic ? 0 : 1;
        Set<Integer> immutableParamSlots = new HashSet<>();
        for (int i = 0; i < argTypes.length; i++) {
            if (isIntFamilyType(argTypes[i]) && i < paramValues.length) {
                entryLocals[slot] = paramValues[i];
                immutableParamSlots.add(slot);
            }
            slot += argTypes[i].getSize();
        }
        for (AbstractInsnNode insn : cfg.insns) {
            if (insn instanceof VarInsnNode v && (v.getOpcode() == Opcodes.ISTORE
                    || v.getOpcode() == Opcodes.LSTORE || v.getOpcode() == Opcodes.FSTORE
                    || v.getOpcode() == Opcodes.DSTORE || v.getOpcode() == Opcodes.ASTORE)) {
                immutableParamSlots.remove(v.var);
            } else if (insn instanceof IincInsnNode ii) {
                immutableParamSlots.remove(ii.var);
            }
        }

        ConstSet[][] blockInLocals = new ConstSet[blockCount][];
        List<List<StackSlot>> blockInStacks = new ArrayList<>(blockCount);
        for (int b = 0; b < blockCount; b++) {
            blockInStacks.add(null);
        }
        boolean[] reachableBlock = new boolean[blockCount];
        Deque<Integer> queue = new ArrayDeque<>();
        boolean[] inQueue = new boolean[blockCount];

        blockInLocals[0] = entryLocals.clone();
        blockInStacks.set(0, new ArrayList<>());
        reachableBlock[0] = true;
        queue.add(0);
        inQueue[0] = true;

        Set<Integer> activatedHandlers = new HashSet<>();
        Map<Integer, CallObservation> callsByInsn = new TreeMap<>();
        Map<Integer, Integer> branchOutcomes = new HashMap<>();
        Set<Integer> safeDivRems = new HashSet<>();
        Set<Integer> unsafeDivRems = new HashSet<>();

        while (!queue.isEmpty()) {
            int blockId = queue.poll();
            inQueue[blockId] = false;
            BasicBlock block = blocks.get(blockId);
            ConstSet[] locals = blockInLocals[blockId].clone();
            List<StackSlot> stack = new ArrayList<>(blockInStacks.get(blockId));

            for (TryCatchBlockNode tc : method.tryCatchBlocks) {
                Integer startBlock = cfg.labelToBlock.get(tc.start);
                Integer endBlock = cfg.labelToBlock.get(tc.end);
                Integer handlerBlock = cfg.labelToBlock.get(tc.handler);
                if (startBlock != null && endBlock != null && handlerBlock != null
                        && blockId >= startBlock && blockId < endBlock
                        && activatedHandlers.add(handlerBlock)) {
                    ConstSet[] handlerLocals = new ConstSet[entryLocals.length];
                    Arrays.fill(handlerLocals, ConstSet.TOP);
                    for (int ps : immutableParamSlots) {
                        handlerLocals[ps] = entryLocals[ps];
                    }
                    List<StackSlot> handlerStack = new ArrayList<>(1);
                    handlerStack.add(StackSlot.TOP_SINGLE);
                    mergeIntoBlock(handlerBlock, false, handlerLocals, handlerStack, blockInLocals,
                            blockInStacks, reachableBlock, queue, inQueue);
                }
            }

            boolean fellThrough = true;
            for (int idx = block.startInsn(); idx < block.endInsnExclusive(); idx++) {
                AbstractInsnNode insn = cfg.insns[idx];
                int op = insn.getOpcode();
                if (op < 0) {
                    continue;
                }
                switch (op) {
                    case Opcodes.NOP -> {
                    }
                    case Opcodes.ACONST_NULL, Opcodes.FCONST_0, Opcodes.FCONST_1,
                            Opcodes.FCONST_2 ->
                        stack.add(StackSlot.TOP_SINGLE);
                    case Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.DCONST_0, Opcodes.DCONST_1 ->
                        stack.add(StackSlot.TOP_WIDE);
                    case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                            Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5 ->
                        stack.add(StackSlot.ofConst(ConstSet.of(op - Opcodes.ICONST_0)));
                    case Opcodes.BIPUSH, Opcodes.SIPUSH ->
                        stack.add(StackSlot.ofConst(ConstSet.of(((IntInsnNode) insn).operand)));
                    case Opcodes.LDC -> {
                        Object cst = ((LdcInsnNode) insn).cst;
                        if (cst instanceof Integer iv) {
                            stack.add(StackSlot.ofConst(ConstSet.of(iv)));
                        } else if (cst instanceof Long || cst instanceof Double) {
                            stack.add(StackSlot.TOP_WIDE);
                        } else {
                            stack.add(StackSlot.TOP_SINGLE);
                        }
                    }
                    case Opcodes.ILOAD -> {
                        int v = ((VarInsnNode) insn).var;
                        ConstSet val = v < locals.length ? locals[v] : ConstSet.TOP;
                        stack.add(StackSlot.ofLocal(val, v));
                    }
                    case Opcodes.FLOAD, Opcodes.ALOAD -> stack.add(StackSlot.TOP_SINGLE);
                    case Opcodes.LLOAD, Opcodes.DLOAD -> stack.add(StackSlot.TOP_WIDE);
                    case Opcodes.IALOAD, Opcodes.FALOAD, Opcodes.AALOAD, Opcodes.BALOAD,
                            Opcodes.CALOAD, Opcodes.SALOAD -> {
                        popSlots(stack, 2);
                        stack.add(StackSlot.TOP_SINGLE);
                    }
                    case Opcodes.LALOAD, Opcodes.DALOAD -> {
                        popSlots(stack, 2);
                        stack.add(StackSlot.TOP_WIDE);
                    }
                    case Opcodes.ISTORE -> {
                        StackSlot val = popOne(stack);
                        int v = ((VarInsnNode) insn).var;
                        if (v < locals.length) {
                            locals[v] = val.value();
                        }
                    }
                    case Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE, Opcodes.ASTORE -> {
                        popOne(stack);
                        int v = ((VarInsnNode) insn).var;
                        if (v < locals.length) {
                            locals[v] = ConstSet.TOP;
                        }
                    }
                    case Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE,
                            Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE ->
                        popSlots(stack, 3);
                    case Opcodes.POP -> popSlots(stack, 1);
                    case Opcodes.POP2 -> {
                        if (!stack.isEmpty()) {
                            StackSlot top = stack.remove(stack.size() - 1);
                            if (!top.wide() && !stack.isEmpty()) {
                                stack.remove(stack.size() - 1);
                            }
                        }
                    }
                    case Opcodes.DUP -> {
                        StackSlot top = stack.isEmpty()
                                ? StackSlot.TOP_SINGLE
                                : stack.get(stack.size() - 1);
                        stack.add(top);
                    }
                    case Opcodes.DUP_X1 -> {
                        if (stack.size() >= 2) {
                            StackSlot v1 = stack.remove(stack.size() - 1);
                            StackSlot v2 = stack.remove(stack.size() - 1);
                            stack.add(v1);
                            stack.add(v2);
                            stack.add(v1);
                        }
                    }
                    case Opcodes.DUP_X2 -> {
                        if (stack.size() >= 2) {
                            StackSlot v1 = stack.remove(stack.size() - 1);
                            StackSlot v2 = stack.remove(stack.size() - 1);
                            if (v2.wide()) {
                                stack.add(v1);
                                stack.add(v2);
                                stack.add(v1);
                            } else if (!stack.isEmpty()) {
                                StackSlot v3 = stack.remove(stack.size() - 1);
                                stack.add(v1);
                                stack.add(v3);
                                stack.add(v2);
                                stack.add(v1);
                            }
                        }
                    }
                    case Opcodes.DUP2 -> {
                        if (!stack.isEmpty()) {
                            StackSlot v1 = stack.get(stack.size() - 1);
                            if (v1.wide()) {
                                stack.add(v1);
                            } else if (stack.size() >= 2) {
                                StackSlot v2 = stack.get(stack.size() - 2);
                                stack.add(v2);
                                stack.add(v1);
                            }
                        }
                    }
                    case Opcodes.DUP2_X1 -> {
                        if (stack.size() >= 2) {
                            StackSlot v1 = stack.remove(stack.size() - 1);
                            StackSlot v2 = stack.remove(stack.size() - 1);
                            if (v1.wide()) {
                                stack.add(v1);
                                stack.add(v2);
                                stack.add(v1);
                            } else if (!stack.isEmpty()) {
                                StackSlot v3 = stack.remove(stack.size() - 1);
                                stack.add(v2);
                                stack.add(v1);
                                stack.add(v3);
                                stack.add(v2);
                                stack.add(v1);
                            }
                        }
                    }
                    case Opcodes.DUP2_X2 -> {
                        if (stack.size() >= 2) {
                            StackSlot v1 = stack.remove(stack.size() - 1);
                            StackSlot v2 = stack.remove(stack.size() - 1);
                            if (v1.wide() && v2.wide()) {
                                stack.add(v1);
                                stack.add(v2);
                                stack.add(v1);
                            } else if (v1.wide() && !stack.isEmpty()) {
                                StackSlot v3 = stack.remove(stack.size() - 1);
                                stack.add(v1);
                                stack.add(v3);
                                stack.add(v2);
                                stack.add(v1);
                            } else if (!v1.wide() && !stack.isEmpty()) {
                                StackSlot v3 = stack.remove(stack.size() - 1);
                                if (v3.wide()) {
                                    stack.add(v2);
                                    stack.add(v1);
                                    stack.add(v3);
                                    stack.add(v2);
                                    stack.add(v1);
                                } else if (!stack.isEmpty()) {
                                    StackSlot v4 = stack.remove(stack.size() - 1);
                                    stack.add(v2);
                                    stack.add(v1);
                                    stack.add(v4);
                                    stack.add(v3);
                                    stack.add(v2);
                                    stack.add(v1);
                                }
                            }
                        }
                    }
                    case Opcodes.SWAP -> {
                        if (stack.size() >= 2) {
                            StackSlot v1 = stack.remove(stack.size() - 1);
                            StackSlot v2 = stack.remove(stack.size() - 1);
                            stack.add(v1);
                            stack.add(v2);
                        }
                    }
                    case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM,
                            Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR,
                            Opcodes.IXOR -> {
                        StackSlot s2 = popOne(stack);
                        StackSlot s1 = popOne(stack);
                        if (op == Opcodes.IDIV || op == Opcodes.IREM) {
                            int nextIdx = cfg.nextRealIndex(idx);
                            AbstractInsnNode next = nextIdx >= 0 ? cfg.insns[nextIdx] : null;
                            boolean unusedResult = next != null && (next.getOpcode() == Opcodes.POP
                                    || (next instanceof VarInsnNode sv
                                            && sv.getOpcode() == Opcodes.ISTORE
                                            && !cfg.isLocalLiveAfter(nextIdx, sv.var)));
                            if (unusedResult && s2.value().isFiniteNonEmpty()
                                    && !s2.value().containsZero()) {
                                safeDivRems.add(idx);
                            } else {
                                unsafeDivRems.add(idx);
                            }
                        }
                        if ((op == Opcodes.IXOR || op == Opcodes.ISUB) && s1.originLocalSlot() >= 0
                                && s1.originLocalSlot() == s2.originLocalSlot()) {
                            stack.add(StackSlot.ofConst(ConstSet.of(0)));
                        } else {
                            stack.add(StackSlot.ofConst(evalIntBinOp(op, s1.value(), s2.value())));
                        }
                    }
                    case Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM,
                            Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL,
                            Opcodes.DCMPG -> {
                        popSlots(stack, 2);
                        stack.add(StackSlot.TOP_SINGLE);
                    }
                    case Opcodes.LADD, Opcodes.DADD, Opcodes.LSUB, Opcodes.DSUB, Opcodes.LMUL,
                            Opcodes.DMUL, Opcodes.LDIV, Opcodes.DDIV, Opcodes.LREM, Opcodes.DREM,
                            Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LAND, Opcodes.LOR,
                            Opcodes.LXOR -> {
                        popSlots(stack, 2);
                        stack.add(StackSlot.TOP_WIDE);
                    }
                    case Opcodes.INEG, Opcodes.I2B, Opcodes.I2C, Opcodes.I2S ->
                        stack.add(StackSlot.ofConst(evalIntUnary(op, popOne(stack).value())));
                    case Opcodes.FNEG, Opcodes.I2F, Opcodes.L2I, Opcodes.L2F, Opcodes.F2I,
                            Opcodes.D2I, Opcodes.D2F, Opcodes.ARRAYLENGTH, Opcodes.INSTANCEOF,
                            Opcodes.NEWARRAY, Opcodes.ANEWARRAY, Opcodes.CHECKCAST -> {
                        popSlots(stack, 1);
                        stack.add(StackSlot.TOP_SINGLE);
                    }
                    case Opcodes.LNEG, Opcodes.DNEG, Opcodes.I2L, Opcodes.I2D, Opcodes.L2D,
                            Opcodes.F2L, Opcodes.F2D, Opcodes.D2L -> {
                        popSlots(stack, 1);
                        stack.add(StackSlot.TOP_WIDE);
                    }
                    case Opcodes.IINC -> {
                        IincInsnNode ii = (IincInsnNode) insn;
                        if (ii.var < locals.length) {
                            locals[ii.var] = ConstSet.TOP;
                        }
                    }
                    case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT,
                            Opcodes.IFLE -> {
                        StackSlot v = popOne(stack);
                        int outcome = evalBranch1(op, v.value());
                        recordBranchOutcome(branchOutcomes, idx, outcome);
                        Integer targetBlock = cfg.labelToBlock.get(((JumpInsnNode) insn).label);
                        if (outcome >= 0 && targetBlock != null) {
                            mergeIntoBlock(targetBlock, targetBlock <= blockId, locals, stack,
                                    blockInLocals, blockInStacks, reachableBlock, queue, inQueue);
                        }
                        if (outcome <= 0 && blockId + 1 < blockCount) {
                            mergeIntoBlock(blockId + 1, false, locals, stack, blockInLocals,
                                    blockInStacks, reachableBlock, queue, inQueue);
                        }
                        fellThrough = false;
                    }
                    case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
                            Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE -> {
                        StackSlot s2 = popOne(stack);
                        StackSlot s1 = popOne(stack);
                        int outcome = evalBranch2(op, s1.value(), s2.value());
                        recordBranchOutcome(branchOutcomes, idx, outcome);
                        Integer targetBlock = cfg.labelToBlock.get(((JumpInsnNode) insn).label);
                        if (outcome >= 0 && targetBlock != null) {
                            mergeIntoBlock(targetBlock, targetBlock <= blockId, locals, stack,
                                    blockInLocals, blockInStacks, reachableBlock, queue, inQueue);
                        }
                        if (outcome <= 0 && blockId + 1 < blockCount) {
                            mergeIntoBlock(blockId + 1, false, locals, stack, blockInLocals,
                                    blockInStacks, reachableBlock, queue, inQueue);
                        }
                        fellThrough = false;
                    }
                    case Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> {
                        popSlots(stack, 2);
                        Integer targetBlock = cfg.labelToBlock.get(((JumpInsnNode) insn).label);
                        if (targetBlock != null) {
                            mergeIntoBlock(targetBlock, targetBlock <= blockId, locals, stack,
                                    blockInLocals, blockInStacks, reachableBlock, queue, inQueue);
                        }
                        if (blockId + 1 < blockCount) {
                            mergeIntoBlock(blockId + 1, false, locals, stack, blockInLocals,
                                    blockInStacks, reachableBlock, queue, inQueue);
                        }
                        fellThrough = false;
                    }
                    case Opcodes.IFNULL, Opcodes.IFNONNULL -> {
                        popSlots(stack, 1);
                        Integer targetBlock = cfg.labelToBlock.get(((JumpInsnNode) insn).label);
                        if (targetBlock != null) {
                            mergeIntoBlock(targetBlock, targetBlock <= blockId, locals, stack,
                                    blockInLocals, blockInStacks, reachableBlock, queue, inQueue);
                        }
                        if (blockId + 1 < blockCount) {
                            mergeIntoBlock(blockId + 1, false, locals, stack, blockInLocals,
                                    blockInStacks, reachableBlock, queue, inQueue);
                        }
                        fellThrough = false;
                    }
                    case Opcodes.GOTO -> {
                        Integer targetBlock = cfg.labelToBlock.get(((JumpInsnNode) insn).label);
                        if (targetBlock != null) {
                            mergeIntoBlock(targetBlock, targetBlock <= blockId, locals, stack,
                                    blockInLocals, blockInStacks, reachableBlock, queue, inQueue);
                        }
                        fellThrough = false;
                    }
                    case Opcodes.TABLESWITCH -> {
                        popSlots(stack, 1);
                        TableSwitchInsnNode ts = (TableSwitchInsnNode) insn;
                        mergeLabelTarget(cfg, blockId, ts.dflt, locals, stack, blockInLocals,
                                blockInStacks, reachableBlock, queue, inQueue);
                        for (LabelNode label : ts.labels) {
                            mergeLabelTarget(cfg, blockId, label, locals, stack, blockInLocals,
                                    blockInStacks, reachableBlock, queue, inQueue);
                        }
                        fellThrough = false;
                    }
                    case Opcodes.LOOKUPSWITCH -> {
                        popSlots(stack, 1);
                        LookupSwitchInsnNode ls = (LookupSwitchInsnNode) insn;
                        mergeLabelTarget(cfg, blockId, ls.dflt, locals, stack, blockInLocals,
                                blockInStacks, reachableBlock, queue, inQueue);
                        for (LabelNode label : ls.labels) {
                            mergeLabelTarget(cfg, blockId, label, locals, stack, blockInLocals,
                                    blockInStacks, reachableBlock, queue, inQueue);
                        }
                        fellThrough = false;
                    }
                    case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN,
                            Opcodes.ARETURN, Opcodes.RETURN, Opcodes.ATHROW ->
                        fellThrough = false;
                    case Opcodes.GETSTATIC -> {
                        Type ft = Type.getType(((FieldInsnNode) insn).desc);
                        stack.add(ft.getSize() == 2 ? StackSlot.TOP_WIDE : StackSlot.TOP_SINGLE);
                    }
                    case Opcodes.PUTSTATIC -> popSlots(stack, 1);
                    case Opcodes.GETFIELD -> {
                        popSlots(stack, 1);
                        Type ft = Type.getType(((FieldInsnNode) insn).desc);
                        stack.add(ft.getSize() == 2 ? StackSlot.TOP_WIDE : StackSlot.TOP_SINGLE);
                    }
                    case Opcodes.PUTFIELD -> popSlots(stack, 2);
                    case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKESTATIC,
                            Opcodes.INVOKEINTERFACE -> {
                        MethodInsnNode call = (MethodInsnNode) insn;
                        Type[] callArgs = Type.getArgumentTypes(call.desc);
                        ConstSet[] observed = new ConstSet[callArgs.length];
                        for (int a = callArgs.length - 1; a >= 0; a--) {
                            StackSlot popped = popOne(stack);
                            observed[a] = isIntFamilyType(callArgs[a])
                                    ? popped.value()
                                    : ConstSet.TOP;
                        }
                        if (op != Opcodes.INVOKESTATIC) {
                            popSlots(stack, 1);
                        }
                        Type retType = Type.getReturnType(call.desc);
                        if (retType.getSort() != Type.VOID) {
                            BinaryIntHelper helper = op == Opcodes.INVOKESTATIC
                                    ? pureBinaryHelpers.get(new MethodHierarchy.MemberKey(
                                            call.owner, call.name, call.desc))
                                    : null;
                            if (helper != null && observed.length == 2) {
                                ConstSet lhs = helper.swappedArgs() ? observed[1] : observed[0];
                                ConstSet rhs = helper.swappedArgs() ? observed[0] : observed[1];
                                stack.add(
                                        StackSlot.ofConst(evalIntBinOp(helper.opcode(), lhs, rhs)));
                            } else {
                                stack.add(retType.getSize() == 2
                                        ? StackSlot.TOP_WIDE
                                        : StackSlot.TOP_SINGLE);
                            }
                        }
                        CallObservation prior = callsByInsn.get(idx);
                        if (prior == null) {
                            callsByInsn.put(idx, new CallObservation(call, observed));
                        } else {
                            for (int a = 0; a < callArgs.length; a++) {
                                prior.argValues[a] = prior.argValues[a].merge(observed[a]);
                            }
                        }
                    }
                    case Opcodes.INVOKEDYNAMIC -> {
                        InvokeDynamicInsnNode indy = (InvokeDynamicInsnNode) insn;
                        popSlots(stack, Type.getArgumentTypes(indy.desc).length);
                        Type retType = Type.getReturnType(indy.desc);
                        if (retType.getSort() != Type.VOID) {
                            stack.add(retType.getSize() == 2
                                    ? StackSlot.TOP_WIDE
                                    : StackSlot.TOP_SINGLE);
                        }
                    }
                    case Opcodes.NEW -> stack.add(StackSlot.TOP_SINGLE);
                    case Opcodes.MULTIANEWARRAY -> {
                        popSlots(stack, ((MultiANewArrayInsnNode) insn).dims);
                        stack.add(StackSlot.TOP_SINGLE);
                    }
                    case Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> popSlots(stack, 1);
                    default -> {
                    }
                }
            }
            if (fellThrough && blockId + 1 < blockCount) {
                mergeIntoBlock(blockId + 1, false, locals, stack, blockInLocals, blockInStacks,
                        reachableBlock, queue, inQueue);
            }
        }

        Map<Integer, Integer> foldedBranches = new HashMap<>();
        for (Map.Entry<Integer, Integer> entry : branchOutcomes.entrySet()) {
            if (entry.getValue() != 0) {
                foldedBranches.put(entry.getKey(), entry.getValue());
            }
        }
        safeDivRems.removeAll(unsafeDivRems);
        return new SimulationOutput(new ArrayList<>(callsByInsn.values()), foldedBranches,
                safeDivRems);
    }

    private static void mergeLabelTarget(MethodCfg cfg, int fromBlockId, LabelNode label,
            ConstSet[] locals, List<StackSlot> stack, ConstSet[][] blockInLocals,
            List<List<StackSlot>> blockInStacks, boolean[] reachableBlock, Deque<Integer> queue,
            boolean[] inQueue) {
        Integer target = cfg.labelToBlock.get(label);
        if (target != null) {
            mergeIntoBlock(target, target <= fromBlockId, locals, stack, blockInLocals,
                    blockInStacks, reachableBlock, queue, inQueue);
        }
    }

    private static void mergeIntoBlock(int target, boolean widenOnBackEdge, ConstSet[] locals,
            List<StackSlot> stack, ConstSet[][] blockInLocals, List<List<StackSlot>> blockInStacks,
            boolean[] reachableBlock, Deque<Integer> queue, boolean[] inQueue) {
        if (!reachableBlock[target]) {
            reachableBlock[target] = true;
            blockInLocals[target] = locals.clone();
            blockInStacks.set(target, new ArrayList<>(stack));
            if (!inQueue[target]) {
                inQueue[target] = true;
                queue.add(target);
            }
            return;
        }
        boolean changed = false;
        ConstSet[] existingLocals = blockInLocals[target];
        for (int i = 0; i < existingLocals.length; i++) {
            ConstSet merged = existingLocals[i].merge(locals[i]);
            if (!merged.equals(existingLocals[i])) {
                existingLocals[i] = widenOnBackEdge ? ConstSet.TOP : merged;
                changed = true;
            }
        }
        List<StackSlot> existingStack = blockInStacks.get(target);
        int commonSize = Math.min(existingStack.size(), stack.size());
        for (int i = 0; i < commonSize; i++) {
            StackSlot a = existingStack.get(i);
            StackSlot b = stack.get(i);
            ConstSet mergedVal = a.value().merge(b.value());
            int mergedOrigin = a.originLocalSlot() == b.originLocalSlot()
                    ? a.originLocalSlot()
                    : -1;
            if (!mergedVal.equals(a.value()) || mergedOrigin != a.originLocalSlot()) {
                ConstSet nextVal = widenOnBackEdge && !mergedVal.equals(a.value())
                        ? ConstSet.TOP
                        : mergedVal;
                existingStack.set(i, new StackSlot(nextVal, a.wide() || b.wide(), mergedOrigin));
                changed = true;
            }
        }
        if (changed && !inQueue[target]) {
            inQueue[target] = true;
            queue.add(target);
        }
    }

    private static void recordBranchOutcome(Map<Integer, Integer> outcomes, int idx, int outcome) {
        Integer prior = outcomes.get(idx);
        if (prior == null) {
            outcomes.put(idx, outcome);
        } else if (prior != outcome) {
            outcomes.put(idx, 0);
        }
    }

    private static boolean isJagexDummyDeadBlock(AbstractInsnNode start, LabelNode stopAt) {
        if (start == null) {
            return false;
        }
        List<AbstractInsnNode> seq = new ArrayList<>();
        AbstractInsnNode cursor = start;
        while (cursor != null && !cursor.equals(stopAt) && seq.size() < 16) {
            if (cursor instanceof LabelNode) {
                cursor = cursor.getNext();
                continue;
            }
            if (DeobInsnUtils.isMetadata(cursor)) {
                cursor = cursor.getNext();
                continue;
            }
            seq.add(cursor);
            int op = cursor.getOpcode();
            if (op == Opcodes.RETURN || op == Opcodes.IRETURN || op == Opcodes.LRETURN
                    || op == Opcodes.FRETURN || op == Opcodes.DRETURN || op == Opcodes.ARETURN
                    || op == Opcodes.ATHROW || op == Opcodes.GOTO) {
                break;
            }
            cursor = cursor.getNext();
        }
        if (seq.isEmpty()) {
            return false;
        }

        int lastOp = seq.get(seq.size() - 1).getOpcode();
        if (lastOp == Opcodes.RETURN
                && (seq.size() == 1 || isMonitorExitPrefix(seq, 0, seq.size() - 1))) {
            return true;
        }
        if (lastOp == Opcodes.IRETURN || lastOp == Opcodes.LRETURN || lastOp == Opcodes.FRETURN
                || lastOp == Opcodes.DRETURN || lastOp == Opcodes.ARETURN) {
            int valIdx = seq.size() - 2;
            if (valIdx >= 0 && isSimpleConst(seq.get(valIdx))
                    && (valIdx == 0 || isMonitorExitPrefix(seq, 0, valIdx))) {
                return true;
            }
            if (seq.size() == 4 && isSimpleConst(seq.get(0)) && seq.get(1) instanceof VarInsnNode s
                    && isStoreOpcode(s.getOpcode()) && isMonitorExitPrefix(seq, 2, 3)) {
                return true;
            }
            return false;
        }
        if (lastOp == Opcodes.ATHROW) {
            return seq.size() <= 6;
        }

        List<AbstractInsnNode> body = (lastOp == Opcodes.GOTO || lastOp == Opcodes.RETURN)
                ? seq.subList(0, seq.size() - 1)
                : seq;
        if (body.isEmpty()) {
            return false;
        }
        if (body.size() == 2 && isSimpleConst(body.get(0))
                && body.get(1).getOpcode() == Opcodes.PUTSTATIC) {
            return true;
        }
        if (body.size() == 3 && body.get(0) instanceof VarInsnNode v
                && v.getOpcode() == Opcodes.ALOAD && v.var == 0 && isSimpleConst(body.get(1))
                && body.get(2).getOpcode() == Opcodes.PUTFIELD) {
            return true;
        }
        int i = 0;
        if (i < body.size() && body.get(i) instanceof VarInsnNode v
                && v.getOpcode() == Opcodes.ALOAD && v.var == 0) {
            i++;
        }
        while (i < body.size() && isSimpleConst(body.get(i))) {
            i++;
        }
        if (i < body.size() && body.get(i) instanceof MethodInsnNode) {
            i++;
            if (i < body.size() && (body.get(i).getOpcode() == Opcodes.POP
                    || body.get(i).getOpcode() == Opcodes.POP2)) {
                i++;
            }
            if (i == body.size()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBooleanNegationTernary(AbstractInsnNode deadStart,
            AbstractInsnNode liveStart) {
        if (deadStart == null || liveStart == null) {
            return false;
        }
        int deadOp = deadStart.getOpcode();
        int liveOp = liveStart.getOpcode();
        if (!((deadOp == Opcodes.ICONST_0 && liveOp == Opcodes.ICONST_1)
                || (deadOp == Opcodes.ICONST_1 && liveOp == Opcodes.ICONST_0))) {
            return false;
        }
        AbstractInsnNode deadMerge = followSingleJumpOrNext(deadStart);
        AbstractInsnNode liveMerge = followSingleJumpOrNext(liveStart);
        return deadMerge != null && deadMerge.equals(liveMerge);
    }

    private static AbstractInsnNode followSingleJumpOrNext(AbstractInsnNode insn) {
        AbstractInsnNode next = DeobInsnUtils.nextReal(insn);
        if (next instanceof JumpInsnNode gotoInsn && gotoInsn.getOpcode() == Opcodes.GOTO) {
            return DeobInsnUtils.nextReal(gotoInsn.label);
        }
        return next;
    }

    private static boolean isMonitorExitPrefix(List<AbstractInsnNode> seq, int from, int to) {
        if (to - from == 2 && seq.get(from) instanceof VarInsnNode load
                && load.getOpcode() == Opcodes.ALOAD
                && seq.get(from + 1).getOpcode() == Opcodes.MONITOREXIT) {
            return true;
        }
        return to - from == 1 && seq.get(from).getOpcode() == Opcodes.MONITOREXIT;
    }

    private static boolean collectPureGuardTree(SourceValue value, AbstractInsnNode[] insns,
            Frame<SourceValue>[] frames, IdentityHashMap<AbstractInsnNode, Integer> consumerCounts,
            Set<Integer> paramSlots,
            Map<MethodHierarchy.MemberKey, BinaryIntHelper> pureBinaryHelpers,
            boolean[] touchesParam, Set<AbstractInsnNode> collected) {
        if (value == null || value.insns == null || value.insns.size() != 1) {
            return false;
        }
        AbstractInsnNode producer = value.insns.iterator().next();
        if (collected.contains(producer)) {
            return true;
        }
        if (consumerCounts.getOrDefault(producer, 0) > 1) {
            return false;
        }
        int op = producer.getOpcode();
        if (producer instanceof VarInsnNode v && v.getOpcode() == Opcodes.ILOAD) {
            if (paramSlots.contains(v.var)) {
                touchesParam[0] = true;
            }
            collected.add(producer);
            return true;
        }
        int inputs;
        if (producer instanceof MethodInsnNode call && op == Opcodes.INVOKESTATIC
                && pureBinaryHelpers.containsKey(
                        new MethodHierarchy.MemberKey(call.owner, call.name, call.desc))) {
            inputs = 2;
        } else {
            inputs = guardPureInputs(op);
        }
        if (inputs < 0) {
            return false;
        }
        int prodIdx = indexOfInsn(insns, producer);
        if (prodIdx < 0 || prodIdx >= frames.length || frames[prodIdx] == null) {
            return false;
        }
        Frame<SourceValue> frame = frames[prodIdx];
        if (frame.getStackSize() < inputs) {
            return false;
        }
        collected.add(producer);
        for (int i = 0; i < inputs; i++) {
            SourceValue sub = frame.getStack(frame.getStackSize() - inputs + i);
            if (!collectPureGuardTree(sub, insns, frames, consumerCounts, paramSlots,
                    pureBinaryHelpers, touchesParam, collected)) {
                return false;
            }
        }
        return true;
    }

    private static Map<MethodHierarchy.MemberKey, BinaryIntHelper> collectPureBinaryIntHelpers(
            Library library) {
        Map<MethodHierarchy.MemberKey, BinaryIntHelper> helpers = new HashMap<>();
        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            for (MethodNode method : node.methods) {
                if ((method.access & Opcodes.ACC_STATIC) == 0 || !"(II)I".equals(method.desc)
                        || !DeobInsnUtils.hasCode(method) || !method.tryCatchBlocks.isEmpty()) {
                    continue;
                }
                List<AbstractInsnNode> real = new ArrayList<>(5);
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (!DeobInsnUtils.isMetadata(insn)) {
                        real.add(insn);
                        if (real.size() > 4) {
                            break;
                        }
                    }
                }
                if (real.size() == 4 && real.get(0) instanceof VarInsnNode v0
                        && v0.getOpcode() == Opcodes.ILOAD && real.get(1) instanceof VarInsnNode v1
                        && v1.getOpcode() == Opcodes.ILOAD
                        && ((v0.var == 0 && v1.var == 1) || (v0.var == 1 && v1.var == 0))
                        && real.get(3).getOpcode() == Opcodes.IRETURN) {
                    int op = real.get(2).getOpcode();
                    if (op == Opcodes.IXOR || op == Opcodes.IAND || op == Opcodes.IOR
                            || op == Opcodes.IADD || op == Opcodes.ISUB) {
                        helpers.put(
                                new MethodHierarchy.MemberKey(node.name, method.name, method.desc),
                                new BinaryIntHelper(op, v0.var == 1));
                    }
                }
            }
        }
        return helpers;
    }

    private static int guardPureInputs(int op) {
        return switch (op) {
            case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                    Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5, Opcodes.BIPUSH,
                    Opcodes.SIPUSH, Opcodes.LDC ->
                0;
            case Opcodes.INEG, Opcodes.I2B, Opcodes.I2C, Opcodes.I2S -> 1;
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM, Opcodes.ISHL,
                    Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR ->
                2;
            default -> -1;
        };
    }

    private Set<MethodHierarchy.MemberKey> collectPinnedRoots(Library library,
            MethodHierarchy hierarchy, Set<String> reflectedClasses,
            Set<String> reflectedMethodNames) {
        Set<MethodHierarchy.MemberKey> pinned = new HashSet<>();
        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            for (MethodNode method : classNode.methods) {
                MethodHierarchy.MemberKey key = new MethodHierarchy.MemberKey(classNode.name,
                        method.name, method.desc);
                boolean isVirtual = isVirtualMethod(method);
                MethodHierarchy.MemberKey root = isVirtual ? hierarchy.findRoot(key) : key;
                boolean pin = false;
                if ("<clinit>".equals(method.name)) {
                    pin = true;
                } else if ((method.access & Opcodes.ACC_NATIVE) != 0) {
                    pin = true;
                } else if (SHARED_SIGNLINK_OWNERS.contains(classNode.name)
                        && (method.access & Opcodes.ACC_PRIVATE) == 0) {
                    pin = true;
                } else if (MappingValidator.PINNED_ENTRY_CLASSES.contains(classNode.name)
                        && (MappingValidator.PINNED_ENTRY_METHODS.contains(method.name)
                                || "<init>".equals(method.name))) {
                    pin = true;
                } else if (this.abiGuard.isProtectedMethod(library.name(), classNode.name,
                        method.name, method.desc, method.access)) {
                    pin = true;
                } else if ("<init>".equals(method.name) && (reflectedClasses
                        .contains(classNode.name)
                        || this.abiGuard.isProtectedClass(library.name(), classNode.name)
                        || MappingRepository.SHARED_SIGNLINK_CLASSES.contains(classNode.name))) {
                    pin = true;
                } else if (reflectedMethodNames.contains(method.name)) {
                    pin = true;
                } else if (isVirtual) {
                    for (MethodHierarchy.MemberKey member : hierarchy.partitionOf(key)) {
                        if (!library.contains(member.owner())
                                || SHARED_SIGNLINK_OWNERS.contains(member.owner())) {
                            pin = true;
                            break;
                        }
                    }
                }
                if (pin) {
                    pinned.add(root);
                }
            }
        }
        return pinned;
    }

    private static Map<MethodHierarchy.MemberKey, Set<MethodHierarchy.MemberKey>> buildPartitionsByRoot(
            Library library, MethodHierarchy hierarchy) {
        Map<MethodHierarchy.MemberKey, Set<MethodHierarchy.MemberKey>> map = new HashMap<>();
        for (ClassEntry entry : library.entries()) {
            ClassNode classNode = entry.classNode();
            for (MethodNode method : classNode.methods) {
                MethodHierarchy.MemberKey key = new MethodHierarchy.MemberKey(classNode.name,
                        method.name, method.desc);
                if (isVirtualMethod(method)) {
                    MethodHierarchy.MemberKey root = hierarchy.findRoot(key);
                    map.computeIfAbsent(root, ignored -> new LinkedHashSet<>()).add(key);
                } else {
                    map.put(key, Set.of(key));
                }
            }
        }
        return map;
    }

    private static MethodHierarchy.MemberKey resolveCalleeRoot(Library library,
            MethodHierarchy hierarchy, Map<String, List<String>> supersByClass,
            MethodInsnNode call) {
        if (!library.contains(call.owner)) {
            return null;
        }
        if (call.getOpcode() == Opcodes.INVOKESTATIC || call.getOpcode() == Opcodes.INVOKESPECIAL) {
            String cursor = call.owner;
            Set<String> visited = new HashSet<>();
            while (cursor != null && visited.add(cursor) && library.contains(cursor)) {
                ClassNode node = library.require(cursor).classNode();
                MethodNode found = findMethod(node, call.name, call.desc);
                if (found != null) {
                    MethodHierarchy.MemberKey key = new MethodHierarchy.MemberKey(cursor, call.name,
                            call.desc);
                    return isVirtualMethod(found) ? hierarchy.findRoot(key) : key;
                }
                cursor = node.superName;
            }
            return null;
        }
        MethodHierarchy.MemberKey root = hierarchy.resolveInHierarchy(call.owner, call.name,
                call.desc);
        if (root != null) {
            return root;
        }
        Deque<String> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        queue.add(call.owner);
        visited.add(call.owner);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (library.contains(current)) {
                MethodNode found = findMethod(library.require(current).classNode(), call.name,
                        call.desc);
                if (found != null) {
                    MethodHierarchy.MemberKey key = new MethodHierarchy.MemberKey(current,
                            call.name, call.desc);
                    return isVirtualMethod(found) ? hierarchy.findRoot(key) : key;
                }
            }
            for (String sup : supersByClass.getOrDefault(current, List.of())) {
                if (visited.add(sup) && library.contains(sup)) {
                    queue.add(sup);
                }
            }
        }
        return null;
    }

    private static void markUsedParameters(MethodNode method, Type[] argTypes, boolean[] used) {
        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
        Map<Integer, Integer> slotToParam = new HashMap<>();
        int slot = isStatic ? 0 : 1;
        for (int i = 0; i < argTypes.length; i++) {
            slotToParam.put(slot, i);
            slot += argTypes[i].getSize();
        }
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof VarInsnNode varInsn) {
                int op = varInsn.getOpcode();
                if (op == Opcodes.ILOAD || op == Opcodes.LLOAD || op == Opcodes.FLOAD
                        || op == Opcodes.DLOAD || op == Opcodes.ALOAD) {
                    Integer paramIdx = slotToParam.get(varInsn.var);
                    if (paramIdx != null) {
                        used[paramIdx] = true;
                    }
                }
            } else if (insn instanceof IincInsnNode iinc) {
                Integer paramIdx = slotToParam.get(iinc.var);
                if (paramIdx != null) {
                    used[paramIdx] = true;
                }
            }
        }
    }

    private static ConstSet evalIntUnary(int op, ConstSet value) {
        if (!value.isFiniteNonEmpty()) {
            return ConstSet.TOP;
        }
        int[] out = new int[value.values.length];
        for (int i = 0; i < value.values.length; i++) {
            int x = value.values[i];
            out[i] = switch (op) {
                case Opcodes.INEG -> -x;
                case Opcodes.I2B -> (byte) x;
                case Opcodes.I2C -> (char) x;
                case Opcodes.I2S -> (short) x;
                default -> x;
            };
        }
        return sortAndDeduplicate(out, out.length);
    }

    private static ConstSet evalIntBinOp(int op, ConstSet left, ConstSet right) {
        if (!left.isFiniteNonEmpty() || !right.isFiniteNonEmpty()) {
            return ConstSet.TOP;
        }
        long products = (long) left.values.length * right.values.length;
        if (products > MAX_BINOP_PRODUCTS) {
            return ConstSet.TOP;
        }
        int[] out = new int[(int) products];
        int k = 0;
        for (int a : left.values) {
            for (int b : right.values) {
                if ((op == Opcodes.IDIV || op == Opcodes.IREM) && b == 0) {
                    return ConstSet.TOP;
                }
                out[k++] = switch (op) {
                    case Opcodes.IADD -> a + b;
                    case Opcodes.ISUB -> a - b;
                    case Opcodes.IMUL -> a * b;
                    case Opcodes.IDIV -> a / b;
                    case Opcodes.IREM -> a % b;
                    case Opcodes.ISHL -> a << b;
                    case Opcodes.ISHR -> a >> b;
                    case Opcodes.IUSHR -> a >>> b;
                    case Opcodes.IAND -> a & b;
                    case Opcodes.IOR -> a | b;
                    case Opcodes.IXOR -> a ^ b;
                    default -> 0;
                };
            }
        }
        return sortAndDeduplicate(out, k);
    }

    private static ConstSet sortAndDeduplicate(int[] raw, int length) {
        Arrays.sort(raw, 0, length);
        int unique = 0;
        for (int i = 0; i < length; i++) {
            if (unique == 0 || raw[i] != raw[unique - 1]) {
                raw[unique++] = raw[i];
                if (unique > MAX_CONST_SET_SIZE) {
                    return ConstSet.TOP;
                }
            }
        }
        return ConstSet.ofSortedUnique(Arrays.copyOf(raw, unique));
    }

    private static int evalBranch1(int op, ConstSet val) {
        if (!val.isFiniteNonEmpty()) {
            return 0;
        }
        boolean sawTrue = false;
        boolean sawFalse = false;
        for (int x : val.values) {
            boolean taken = switch (op) {
                case Opcodes.IFEQ -> x == 0;
                case Opcodes.IFNE -> x != 0;
                case Opcodes.IFLT -> x < 0;
                case Opcodes.IFGE -> x >= 0;
                case Opcodes.IFGT -> x > 0;
                case Opcodes.IFLE -> x <= 0;
                default -> false;
            };
            if (taken) {
                sawTrue = true;
            } else {
                sawFalse = true;
            }
            if (sawTrue && sawFalse) {
                return 0;
            }
        }
        return sawTrue ? 1 : -1;
    }

    private static int evalBranch2(int op, ConstSet left, ConstSet right) {
        if (!left.isFiniteNonEmpty() || !right.isFiniteNonEmpty()) {
            return 0;
        }
        boolean sawTrue = false;
        boolean sawFalse = false;
        for (int a : left.values) {
            for (int b : right.values) {
                boolean taken = switch (op) {
                    case Opcodes.IF_ICMPEQ -> a == b;
                    case Opcodes.IF_ICMPNE -> a != b;
                    case Opcodes.IF_ICMPLT -> a < b;
                    case Opcodes.IF_ICMPGE -> a >= b;
                    case Opcodes.IF_ICMPGT -> a > b;
                    case Opcodes.IF_ICMPLE -> a <= b;
                    default -> false;
                };
                if (taken) {
                    sawTrue = true;
                } else {
                    sawFalse = true;
                }
                if (sawTrue && sawFalse) {
                    return 0;
                }
            }
        }
        return sawTrue ? 1 : -1;
    }

    private static IdentityHashMap<AbstractInsnNode, Integer> countSourceConsumers(
            AbstractInsnNode[] insns, Frame<SourceValue>[] frames) {
        IdentityHashMap<AbstractInsnNode, Integer> counts = new IdentityHashMap<>();
        for (int i = 0; i < insns.length; i++) {
            Frame<SourceValue> frame = i < frames.length ? frames[i] : null;
            if (frame == null) {
                continue;
            }
            int op = insns[i].getOpcode();
            int stackSize = frame.getStackSize();
            if (op == Opcodes.POP2) {
                int consumed = (stackSize >= 1 && frame.getStack(stackSize - 1).getSize() == 2)
                        ? 1
                        : 2;
                addConsumers(frame, stackSize, consumed, counts, 1);
                continue;
            }
            if (op == Opcodes.DUP || op == Opcodes.DUP_X1 || op == Opcodes.DUP_X2
                    || op == Opcodes.DUP2 || op == Opcodes.DUP2_X1 || op == Opcodes.DUP2_X2
                    || op == Opcodes.SWAP) {
                int consumed = (op == Opcodes.DUP) ? 1 : Math.min(3, stackSize);
                addConsumers(frame, stackSize, consumed, counts, 2);
                continue;
            }
            int popped = poppedElements(insns[i]);
            if (popped > 0) {
                addConsumers(frame, stackSize, popped, counts, 1);
            }
        }
        return counts;
    }

    private static void addConsumers(Frame<SourceValue> frame, int stackSize, int count,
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

    private static int poppedElements(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op < 0) {
            return 0;
        }
        return switch (op) {
            case Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE, Opcodes.ASTORE,
                    Opcodes.POP, Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG,
                    Opcodes.I2L, Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D,
                    Opcodes.F2I, Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F,
                    Opcodes.I2B, Opcodes.I2C, Opcodes.I2S, Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT,
                    Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE, Opcodes.IFNULL, Opcodes.IFNONNULL,
                    Opcodes.TABLESWITCH, Opcodes.LOOKUPSWITCH, Opcodes.IRETURN, Opcodes.LRETURN,
                    Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN, Opcodes.ATHROW,
                    Opcodes.PUTSTATIC, Opcodes.GETFIELD, Opcodes.NEWARRAY, Opcodes.ANEWARRAY,
                    Opcodes.ARRAYLENGTH, Opcodes.CHECKCAST, Opcodes.INSTANCEOF,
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
            case Opcodes.INVOKEDYNAMIC ->
                Type.getArgumentTypes(((InvokeDynamicInsnNode) insn).desc).length;
            case Opcodes.MULTIANEWARRAY -> ((MultiANewArrayInsnNode) insn).dims;
            default -> 0;
        };
    }

    private static Set<String> collectReflectedClasses(Library library) {
        Set<String> reflected = new HashSet<>();
        for (ClassEntry entry : library.entries()) {
            for (MethodNode method : entry.classNode().methods) {
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String literal) {
                        String internal = literal.replace('.', '/');
                        if (library.contains(internal)) {
                            reflected.add(internal);
                        }
                    }
                }
            }
        }
        return reflected;
    }

    private static Set<String> collectReflectedMethodNames(Library library) {
        Set<String> names = new HashSet<>();
        for (ClassEntry entry : library.entries()) {
            for (MethodNode method : entry.classNode().methods) {
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode call && "java/lang/Class".equals(call.owner)
                            && ("getMethod".equals(call.name)
                                    || "getDeclaredMethod".equals(call.name))) {
                        AbstractInsnNode prev = DeobInsnUtils.previousReal(call);
                        if (prev instanceof LdcInsnNode ldc && ldc.cst instanceof String literal) {
                            names.add(literal);
                        }
                        AbstractInsnNode prev2 = DeobInsnUtils.previousReal(prev);
                        if (prev2 instanceof LdcInsnNode ldc && ldc.cst instanceof String literal) {
                            names.add(literal);
                        }
                    }
                }
            }
        }
        return names;
    }

    private static Map<String, List<String>> buildSuperMap(Library library) {
        Map<String, List<String>> supers = new LinkedHashMap<>();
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

    private static Map<String, List<String>> buildSubMap(Library library,
            Map<String, List<String>> supersByClass) {
        Map<String, List<String>> subs = new HashMap<>();
        for (ClassEntry entry : library.entries()) {
            String child = entry.internalName();
            for (String sup : supersByClass.getOrDefault(child, List.of())) {
                subs.computeIfAbsent(sup, ignored -> new ArrayList<>()).add(child);
            }
        }
        return subs;
    }

    private static Set<Integer> collectParamSlots(MethodNode method) {
        Set<Integer> slots = new HashSet<>();
        int slot = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            if (isIntFamilyType(arg)) {
                slots.add(slot);
            }
            slot += arg.getSize();
        }
        return slots;
    }

    private static int computeMinimumLocals(MethodNode method) {
        int min = (method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            min += arg.getSize();
        }
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof VarInsnNode v) {
                int w = (v.getOpcode() == Opcodes.LLOAD || v.getOpcode() == Opcodes.DLOAD
                        || v.getOpcode() == Opcodes.LSTORE || v.getOpcode() == Opcodes.DSTORE)
                                ? 2
                                : 1;
                if (v.var + w > min) {
                    min = v.var + w;
                }
            } else if (insn instanceof IincInsnNode ii && ii.var + 1 > min) {
                min = ii.var + 1;
            }
        }
        return min;
    }

    private static boolean isVirtualMethod(MethodNode method) {
        return (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0
                && !"<init>".equals(method.name) && !"<clinit>".equals(method.name);
    }

    private static boolean isIntFamilyType(Type type) {
        int sort = type.getSort();
        return sort == Type.BOOLEAN || sort == Type.BYTE || sort == Type.SHORT || sort == Type.CHAR
                || sort == Type.INT;
    }

    private static boolean isDummyCandidateType(Type type) {
        int sort = type.getSort();
        return sort == Type.BOOLEAN || sort == Type.BYTE || sort == Type.SHORT || sort == Type.INT;
    }

    private static boolean isPrimitiveDescriptor(String desc) {
        return desc.length() == 1 && "ZBSCIJFD".indexOf(desc.charAt(0)) >= 0;
    }

    private static boolean isSimplePrimitiveConst(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if ((op >= Opcodes.ICONST_M1 && op <= Opcodes.DCONST_1) || op == Opcodes.BIPUSH
                || op == Opcodes.SIPUSH) {
            return true;
        }
        return insn instanceof LdcInsnNode ldc && ldc.cst instanceof Number;
    }

    private static boolean isSimpleConst(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        return op == Opcodes.ACONST_NULL || (op >= Opcodes.ICONST_M1 && op <= Opcodes.DCONST_1)
                || op == Opcodes.BIPUSH || op == Opcodes.SIPUSH || op == Opcodes.LDC;
    }

    private static boolean isStoreOpcode(int op) {
        return op == Opcodes.ISTORE || op == Opcodes.LSTORE || op == Opcodes.FSTORE
                || op == Opcodes.DSTORE || op == Opcodes.ASTORE;
    }

    private static StackSlot popOne(List<StackSlot> stack) {
        return stack.isEmpty() ? StackSlot.TOP_SINGLE : stack.remove(stack.size() - 1);
    }

    private static void popSlots(List<StackSlot> stack, int count) {
        for (int i = 0; i < count && !stack.isEmpty(); i++) {
            stack.remove(stack.size() - 1);
        }
    }

    private static MethodNode findMethod(ClassNode node, String name, String desc) {
        for (MethodNode method : node.methods) {
            if (name.equals(method.name) && desc.equals(method.desc)) {
                return method;
            }
        }
        return null;
    }

    private static int indexOfInsn(AbstractInsnNode[] insns, AbstractInsnNode target) {
        for (int i = 0; i < insns.length; i++) {
            if (insns[i].equals(target)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isAttached(MethodNode method, AbstractInsnNode insn) {
        return insn.getPrevious() != null || insn.getNext() != null
                || insn.equals(method.instructions.getFirst());
    }

    private static boolean allAttached(MethodNode method, Set<AbstractInsnNode> nodes) {
        for (AbstractInsnNode node : nodes) {
            if (!isAttached(method, node)) {
                return false;
            }
        }
        return true;
    }

    private static List<AbstractInsnNode> snapshotInstructions(MethodNode method) {
        List<AbstractInsnNode> list = new ArrayList<>(method.instructions.size());
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            list.add(insn);
        }
        return list;
    }

    private static Set<AbstractInsnNode> newIdentitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
