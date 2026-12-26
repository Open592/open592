package org.open592.pipeline.mapping;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;

final class StaticMemberRelocator {

    record FieldRelocation(String sourceOwner, String currentName, String mappedDescriptor,
            String targetOwner, String finalName) {
    }

    record MethodRelocation(String sourceOwner, String currentName, String mappedDescriptor,
            String targetOwner, String finalName) {
    }

    private StaticMemberRelocator() {
    }

    static int relocate(Library library, List<FieldRelocation> fieldRelocations,
            List<MethodRelocation> methodRelocations, NativeAbiGuard abiGuard,
            List<String> modifiedClasses) {
        if (fieldRelocations.isEmpty() && methodRelocations.isEmpty()) {
            return 0;
        }

        Set<String> modified = new LinkedHashSet<>();
        int totalSites = 0;

        Set<String> targetOwners = new TreeSet<>();
        for (FieldRelocation fr : fieldRelocations) {
            targetOwners.add(fr.targetOwner());
        }
        for (MethodRelocation mr : methodRelocations) {
            targetOwners.add(mr.targetOwner());
        }
        for (String targetOwner : targetOwners) {
            if (!library.contains(targetOwner)) {
                library.put(synthesizeUtilityClass(library.name(), targetOwner));
                modified.add(library.name() + "!" + targetOwner);
                totalSites++;
            }
        }

        List<FieldRelocation> sortedFields = new ArrayList<>(fieldRelocations);
        sortedFields.sort(Comparator.comparing(FieldRelocation::targetOwner)
                .thenComparing(FieldRelocation::finalName)
                .thenComparing(FieldRelocation::mappedDescriptor));
        for (FieldRelocation relocation : sortedFields) {
            totalSites += relocateStaticField(library, relocation, modified);
        }

        List<MethodRelocation> sortedMethods = new ArrayList<>(methodRelocations);
        sortedMethods.sort(Comparator.comparing(MethodRelocation::targetOwner)
                .thenComparing(MethodRelocation::finalName)
                .thenComparing(MethodRelocation::mappedDescriptor));
        for (MethodRelocation relocation : sortedMethods) {
            totalSites += relocateStaticMethod(library, relocation, abiGuard, modified);
        }

        modifiedClasses.addAll(modified);
        return totalSites;
    }

    static boolean canExtractClinitInitializer(ClassNode sourceNode, FieldNode field) {
        MethodNode clinit = MappingValidator.findMethod(sourceNode, "<clinit>", "()V");
        if (clinit == null) {
            return true;
        }
        List<FieldInsnNode> puts = findPutStatics(clinit, sourceNode.name, field.name, field.desc);
        if (puts.isEmpty()) {
            return true;
        }
        if (puts.size() > 1) {
            return false;
        }
        return matchClinitInitSequence(puts.getFirst()) != null;
    }

    private static int relocateStaticField(Library library, FieldRelocation relocation,
            Set<String> modified) {
        if (relocation.sourceOwner().equals(relocation.targetOwner())
                && relocation.currentName().equals(relocation.finalName())) {
            return 0;
        }

        ClassNode sourceNode = library.require(relocation.sourceOwner()).classNode();
        ClassNode targetNode = library.require(relocation.targetOwner()).classNode();
        FieldNode field = MappingValidator.findField(sourceNode, relocation.currentName(),
                relocation.mappedDescriptor());
        if (field == null) {
            throw new IllegalStateException("Relocated field missing: " + relocation.sourceOwner()
                    + "." + relocation.currentName() + " " + relocation.mappedDescriptor());
        }

        sourceNode.fields.remove(field);
        field.access &= ~Opcodes.ACC_PRIVATE;
        field.name = relocation.finalName();
        targetNode.fields.add(field);
        modified.add(library.name() + "!" + sourceNode.name);
        modified.add(library.name() + "!" + targetNode.name);
        int sites = 1;

        boolean hadClinitInit = false;
        MethodNode sourceClinit = MappingValidator.findMethod(sourceNode, "<clinit>", "()V");
        if (sourceClinit != null) {
            List<FieldInsnNode> puts = findPutStatics(sourceClinit, relocation.sourceOwner(),
                    relocation.currentName(), relocation.mappedDescriptor());
            if (puts.size() > 1) {
                throw new IllegalStateException("Multiple <clinit> writes for relocated field "
                        + relocation.sourceOwner() + "." + relocation.currentName());
            }
            if (puts.size() == 1) {
                FieldInsnNode putStatic = puts.getFirst();
                List<AbstractInsnNode> initSeq = matchClinitInitSequence(putStatic);
                if (initSeq == null) {
                    throw new IllegalStateException(
                            "Unsupported <clinit> initializer for relocated field "
                                    + relocation.sourceOwner() + "." + relocation.currentName());
                }
                for (AbstractInsnNode insn : initSeq) {
                    sourceClinit.instructions.remove(insn);
                }
                sourceClinit.tryCatchBlocks.removeIf(StaticMemberRelocator::isTryCatchBodyEmpty);
                if (isEmptyClinit(sourceClinit)) {
                    sourceNode.methods.remove(sourceClinit);
                }

                putStatic.owner = relocation.targetOwner();
                putStatic.name = relocation.finalName();
                appendToClinit(targetNode, initSeq);
                hadClinitInit = true;
                sites++;
            }
        }

        boolean referenceType = relocation.mappedDescriptor().startsWith("L")
                || relocation.mappedDescriptor().startsWith("[");
        boolean stripNullClears = hadClinitInit && referenceType
                && allNonClinitWritesAreNullClears(library, relocation);
        if (stripNullClears) {
            field.access |= Opcodes.ACC_FINAL;
        }

        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            boolean classTouched = false;
            for (MethodNode method : node.methods) {
                if (targetNode.name.equals(node.name) && "<clinit>".equals(method.name)
                        && "()V".equals(method.desc)) {
                    continue;
                }
                AbstractInsnNode cursor = method.instructions.getFirst();
                while (cursor != null) {
                    AbstractInsnNode next = cursor.getNext();
                    if (cursor instanceof FieldInsnNode fi
                            && relocation.sourceOwner().equals(fi.owner)
                            && relocation.currentName().equals(fi.name)
                            && relocation.mappedDescriptor().equals(fi.desc)) {
                        if (fi.getOpcode() == Opcodes.GETSTATIC) {
                            fi.owner = relocation.targetOwner();
                            fi.name = relocation.finalName();
                            sites++;
                            classTouched = true;
                        } else if (fi.getOpcode() == Opcodes.PUTSTATIC) {
                            if (stripNullClears) {
                                AbstractInsnNode prev = previousReal(fi);
                                method.instructions.remove(prev);
                                method.instructions.remove(fi);
                                method.tryCatchBlocks
                                        .removeIf(StaticMemberRelocator::isTryCatchBodyEmpty);
                            } else {
                                fi.owner = relocation.targetOwner();
                                fi.name = relocation.finalName();
                            }
                            sites++;
                            classTouched = true;
                        }
                    }
                    cursor = next;
                }
            }
            if (classTouched) {
                modified.add(library.name() + "!" + node.name);
            }
        }

        return sites;
    }

    private static int relocateStaticMethod(Library library, MethodRelocation relocation,
            NativeAbiGuard abiGuard, Set<String> modified) {
        if (relocation.sourceOwner().equals(relocation.targetOwner())
                && relocation.currentName().equals(relocation.finalName())) {
            return 0;
        }

        ClassNode sourceNode = library.require(relocation.sourceOwner()).classNode();
        ClassNode targetNode = library.require(relocation.targetOwner()).classNode();
        MethodNode method = MappingValidator.findMethod(sourceNode, relocation.currentName(),
                relocation.mappedDescriptor());
        if (method == null) {
            throw new IllegalStateException("Relocated method missing: " + relocation.sourceOwner()
                    + "." + relocation.currentName() + relocation.mappedDescriptor());
        }

        widenAccessedPrivateMembersOnSource(library.name(), sourceNode, method, abiGuard);

        sourceNode.methods.remove(method);
        method.access &= ~Opcodes.ACC_PRIVATE;
        method.name = relocation.finalName();
        if ((targetNode.version & 0xFFFF) < (sourceNode.version & 0xFFFF)) {
            targetNode.version = sourceNode.version;
        }
        targetNode.methods.add(method);
        modified.add(library.name() + "!" + sourceNode.name);
        modified.add(library.name() + "!" + targetNode.name);
        int sites = 1;

        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            boolean classTouched = false;
            for (MethodNode caller : node.methods) {
                for (AbstractInsnNode insn = caller.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode call
                            && call.getOpcode() == Opcodes.INVOKESTATIC
                            && relocation.sourceOwner().equals(call.owner)
                            && relocation.currentName().equals(call.name)
                            && relocation.mappedDescriptor().equals(call.desc)) {
                        call.owner = relocation.targetOwner();
                        call.name = relocation.finalName();
                        sites++;
                        classTouched = true;
                    }
                }
            }
            if (classTouched) {
                modified.add(library.name() + "!" + node.name);
            }
        }

        return sites;
    }

    private static void widenAccessedPrivateMembersOnSource(String libName, ClassNode sourceNode,
            MethodNode movedMethod, NativeAbiGuard abiGuard) {
        Map<String, FieldNode> privateFields = new HashMap<>();
        for (FieldNode f : sourceNode.fields) {
            if ((f.access & Opcodes.ACC_PRIVATE) != 0) {
                privateFields.put(f.name + " " + f.desc, f);
            }
        }
        Map<String, MethodNode> privateMethods = new HashMap<>();
        for (MethodNode m : sourceNode.methods) {
            if (!(movedMethod.name.equals(m.name) && movedMethod.desc.equals(m.desc))
                    && (m.access & Opcodes.ACC_PRIVATE) != 0) {
                privateMethods.put(m.name + m.desc, m);
            }
        }

        for (AbstractInsnNode insn = movedMethod.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof FieldInsnNode fi && sourceNode.name.equals(fi.owner)) {
                FieldNode target = privateFields.get(fi.name + " " + fi.desc);
                if (target != null
                        && !abiGuard.isProtectedField(libName, sourceNode.name, fi.name, fi.desc)) {
                    target.access &= ~Opcodes.ACC_PRIVATE;
                }
            } else if (insn instanceof MethodInsnNode mi && sourceNode.name.equals(mi.owner)) {
                MethodNode target = privateMethods.get(mi.name + mi.desc);
                if (target != null && !abiGuard.isProtectedMethod(libName, sourceNode.name, mi.name,
                        mi.desc, target.access)) {
                    target.access &= ~Opcodes.ACC_PRIVATE;
                    if (mi.getOpcode() == Opcodes.INVOKESPECIAL && !"<init>".equals(mi.name)
                            && (target.access & Opcodes.ACC_STATIC) == 0) {
                        mi.setOpcode(Opcodes.INVOKEVIRTUAL);
                    }
                }
            }
        }
    }

    private static boolean allNonClinitWritesAreNullClears(Library library,
            FieldRelocation relocation) {
        for (ClassEntry entry : library.entries()) {
            ClassNode node = entry.classNode();
            for (MethodNode method : node.methods) {
                if (relocation.targetOwner().equals(node.name) && "<clinit>".equals(method.name)
                        && "()V".equals(method.desc)) {
                    continue;
                }
                for (AbstractInsnNode insn = method.instructions
                        .getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTSTATIC
                            && relocation.sourceOwner().equals(fi.owner)
                            && relocation.currentName().equals(fi.name)
                            && relocation.mappedDescriptor().equals(fi.desc)) {
                        AbstractInsnNode prev = previousReal(fi);
                        if (prev == null || prev.getOpcode() != Opcodes.ACONST_NULL
                                || hasLabelBetween(prev, fi)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static List<FieldInsnNode> findPutStatics(MethodNode method, String owner, String name,
            String desc) {
        List<FieldInsnNode> result = new ArrayList<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTSTATIC
                    && owner.equals(fi.owner) && name.equals(fi.name) && desc.equals(fi.desc)) {
                result.add(fi);
            }
        }
        return result;
    }

    private static List<AbstractInsnNode> matchClinitInitSequence(FieldInsnNode putStatic) {
        AbstractInsnNode prev = previousReal(putStatic);
        if (prev == null || hasLabelBetween(prev, putStatic)) {
            return null;
        }

        if (isPureConstantPush(prev)) {
            return List.of(prev, putStatic);
        }

        if (prev.getOpcode() == Opcodes.NEWARRAY || prev.getOpcode() == Opcodes.ANEWARRAY) {
            AbstractInsnNode lenInsn = previousReal(prev);
            if (lenInsn != null && !hasLabelBetween(lenInsn, prev) && isPureConstantPush(lenInsn)) {
                return List.of(lenInsn, prev, putStatic);
            }
            return null;
        }

        if (prev instanceof MultiANewArrayInsnNode multi && multi.dims >= 1) {
            List<AbstractInsnNode> reversed = new ArrayList<>(multi.dims + 2);
            reversed.add(putStatic);
            reversed.add(multi);
            AbstractInsnNode cursor = multi;
            for (int i = 0; i < multi.dims; i++) {
                AbstractInsnNode dimInsn = previousReal(cursor);
                if (dimInsn == null || hasLabelBetween(dimInsn, cursor)
                        || !isPureConstantPush(dimInsn)) {
                    return null;
                }
                reversed.add(dimInsn);
                cursor = dimInsn;
            }
            List<AbstractInsnNode> forward = new ArrayList<>(reversed.size());
            for (int i = reversed.size() - 1; i >= 0; i--) {
                forward.add(reversed.get(i));
            }
            return List.copyOf(forward);
        }

        if (prev instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL
                && "<init>".equals(call.name)) {
            int argCount = Type.getArgumentTypes(call.desc).length;
            List<AbstractInsnNode> reversed = new ArrayList<>(argCount + 4);
            reversed.add(putStatic);
            reversed.add(call);

            AbstractInsnNode cursor = call;
            for (int i = 0; i < argCount; i++) {
                AbstractInsnNode arg = previousReal(cursor);
                if (arg == null || hasLabelBetween(arg, cursor) || !isPureConstantPush(arg)) {
                    return null;
                }
                reversed.add(arg);
                cursor = arg;
            }

            AbstractInsnNode dupInsn = previousReal(cursor);
            if (dupInsn == null || dupInsn.getOpcode() != Opcodes.DUP
                    || hasLabelBetween(dupInsn, cursor)) {
                return null;
            }
            reversed.add(dupInsn);

            AbstractInsnNode newInsn = previousReal(dupInsn);
            if (!(newInsn instanceof TypeInsnNode typeInsn) || typeInsn.getOpcode() != Opcodes.NEW
                    || !call.owner.equals(typeInsn.desc) || hasLabelBetween(newInsn, dupInsn)) {
                return null;
            }
            reversed.add(newInsn);

            List<AbstractInsnNode> forward = new ArrayList<>(reversed.size());
            for (int i = reversed.size() - 1; i >= 0; i--) {
                forward.add(reversed.get(i));
            }
            return List.copyOf(forward);
        }

        return null;
    }

    private static void appendToClinit(ClassNode targetNode, List<AbstractInsnNode> insns) {
        MethodNode clinit = MappingValidator.findMethod(targetNode, "<clinit>", "()V");
        if (clinit == null) {
            clinit = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
            InsnList list = new InsnList();
            for (AbstractInsnNode insn : insns) {
                list.add(insn);
            }
            list.add(new InsnNode(Opcodes.RETURN));
            clinit.instructions = list;
            clinit.maxStack = 8;
            clinit.maxLocals = 0;
            targetNode.methods.add(clinit);
            return;
        }

        AbstractInsnNode returnNode = null;
        for (AbstractInsnNode insn = clinit.instructions.getLast(); insn != null; insn = insn
                .getPrevious()) {
            if (insn.getOpcode() == Opcodes.RETURN) {
                returnNode = insn;
                break;
            }
        }
        if (returnNode == null) {
            throw new IllegalStateException("Target <clinit> missing RETURN: " + targetNode.name);
        }
        for (AbstractInsnNode insn : insns) {
            clinit.instructions.insertBefore(returnNode, insn);
        }
    }

    private static ClassEntry synthesizeUtilityClass(String libraryName, String internalName) {
        ClassNode node = new ClassNode(Opcodes.ASM9);
        node.version = Opcodes.V1_4;
        node.access = Opcodes.ACC_FINAL | Opcodes.ACC_SUPER;
        node.name = internalName;
        node.superName = "java/lang/Object";

        MethodNode init = new MethodNode(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null);
        init.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        init.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object",
                "<init>", "()V", false));
        init.instructions.add(new InsnNode(Opcodes.RETURN));
        init.maxStack = 1;
        init.maxLocals = 1;
        node.methods.add(init);

        return new ClassEntry(libraryName, node);
    }

    private static boolean isEmptyClinit(MethodNode clinit) {
        if (!clinit.tryCatchBlocks.isEmpty()) {
            return false;
        }
        AbstractInsnNode first = firstReal(clinit);
        return first != null && first.getOpcode() == Opcodes.RETURN && nextReal(first) == null;
    }

    private static boolean isTryCatchBodyEmpty(TryCatchBlockNode block) {
        AbstractInsnNode cursor = block.start;
        while (cursor != null && !cursor.equals(block.end)) {
            if (!isMetadata(cursor)) {
                return false;
            }
            cursor = cursor.getNext();
        }
        return true;
    }

    private static boolean isPureConstantPush(AbstractInsnNode insn) {
        return switch (insn.getOpcode()) {
            case Opcodes.ACONST_NULL, Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
                    Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                    Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.FCONST_0, Opcodes.FCONST_1,
                    Opcodes.FCONST_2, Opcodes.DCONST_0, Opcodes.DCONST_1, Opcodes.BIPUSH,
                    Opcodes.SIPUSH ->
                true;
            case Opcodes.LDC -> {
                if (insn instanceof LdcInsnNode ldc) {
                    Object cst = ldc.cst;
                    yield cst instanceof String || cst instanceof Integer || cst instanceof Long
                            || cst instanceof Float || cst instanceof Double;
                }
                yield false;
            }
            default -> false;
        };
    }

    private static boolean isMetadata(AbstractInsnNode insn) {
        int type = insn.getType();
        return type == AbstractInsnNode.LABEL || type == AbstractInsnNode.LINE
                || type == AbstractInsnNode.FRAME;
    }

    private static AbstractInsnNode firstReal(MethodNode method) {
        AbstractInsnNode cursor = method.instructions.getFirst();
        while (cursor != null && isMetadata(cursor)) {
            cursor = cursor.getNext();
        }
        return cursor;
    }

    private static AbstractInsnNode nextReal(AbstractInsnNode insn) {
        AbstractInsnNode cursor = insn.getNext();
        while (cursor != null && isMetadata(cursor)) {
            cursor = cursor.getNext();
        }
        return cursor;
    }

    private static AbstractInsnNode previousReal(AbstractInsnNode insn) {
        AbstractInsnNode cursor = insn.getPrevious();
        while (cursor != null && isMetadata(cursor)) {
            cursor = cursor.getPrevious();
        }
        return cursor;
    }

    private static boolean hasLabelBetween(AbstractInsnNode first, AbstractInsnNode second) {
        for (AbstractInsnNode cursor = first.getNext(); cursor != null
                && !cursor.equals(second); cursor = cursor.getNext()) {
            if (cursor instanceof LabelNode) {
                return true;
            }
        }
        return false;
    }
}
