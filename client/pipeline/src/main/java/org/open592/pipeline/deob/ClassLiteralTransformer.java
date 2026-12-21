package org.open592.pipeline.deob;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.BytecodeTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;

/**
 * Rewrites legacy Java 1.1–1.4 synthetic {@code class$} helper invocations and cached {@code Class}
 * fields ({@code cache != null ? cache : (cache = class$("Foo"))}) into standard Java 5+
 * {@code LDC Type} class literals ({@code Foo.class}), removing unused synthetic helpers and
 * upgrading modified classes to at least classfile version 49 ({@code V1_5}).
 */
public final class ClassLiteralTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "deob.class-literal";

    private record HelperKey(String owner, String name, String desc) {
    }

    /** Creates a new class-literal modernization transformer. */
    public ClassLiteralTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Rewrites legacy Java 1.4 class$ reflective helpers into Java 5+ LDC Type class"
                + " literals.";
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
                int classHits = transformClass(entry.classNode());
                if (classHits > 0) {
                    sitesPatched += classHits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static int transformClass(ClassNode classNode) {
        Set<HelperKey> helpers = new HashSet<>();
        for (MethodNode method : classNode.methods) {
            if (isSyntheticClassForNameHelper(method)) {
                helpers.add(new HelperKey(classNode.name, method.name, method.desc));
            }
        }
        if (helpers.isEmpty()) {
            return 0;
        }

        int hits = 0;
        Set<String> replacedCacheFields = new HashSet<>();
        for (MethodNode method : classNode.methods) {
            if (!DeobInsnUtils.hasCode(method)
                    || helpers.contains(new HelperKey(classNode.name, method.name, method.desc))) {
                continue;
            }
            hits += rewriteCachedClassLiterals(classNode.name, method, helpers,
                    replacedCacheFields);
            hits += rewriteDirectHelperCalls(classNode.name, method, helpers);
        }

        if (hits == 0) {
            return 0;
        }

        if ((classNode.version & 0xFFFF) < Opcodes.V1_5) {
            classNode.version = Opcodes.V1_5;
        }

        Set<String> stillReferencedFields = new HashSet<>();
        Set<HelperKey> stillReferencedHelpers = new HashSet<>();
        for (MethodNode method : classNode.methods) {
            if (helpers.contains(new HelperKey(classNode.name, method.name, method.desc))) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (insn instanceof FieldInsnNode fieldInsn
                        && classNode.name.equals(fieldInsn.owner)) {
                    stillReferencedFields.add(fieldInsn.name + ":" + fieldInsn.desc);
                } else if (insn instanceof MethodInsnNode call
                        && call.getOpcode() == Opcodes.INVOKESTATIC
                        && classNode.name.equals(call.owner)
                        && "(Ljava/lang/String;)Ljava/lang/Class;".equals(call.desc)) {
                    stillReferencedHelpers.add(new HelperKey(call.owner, call.name, call.desc));
                }
            }
        }

        classNode.fields.removeIf(field -> "Ljava/lang/Class;".equals(field.desc)
                && replacedCacheFields.contains(field.name)
                && !stillReferencedFields.contains(field.name + ":" + field.desc));

        classNode.methods.removeIf(
                method -> helpers.contains(new HelperKey(classNode.name, method.name, method.desc))
                        && !stillReferencedHelpers
                                .contains(new HelperKey(classNode.name, method.name, method.desc)));

        return hits;
    }

    private static int rewriteCachedClassLiterals(String owner, MethodNode method,
            Set<HelperKey> helpers, Set<String> replacedCacheFields) {
        int hits = 0;
        boolean changed;
        do {
            changed = false;
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (!(insn instanceof FieldInsnNode get1) || get1.getOpcode() != Opcodes.GETSTATIC
                        || !owner.equals(get1.owner) || !"Ljava/lang/Class;".equals(get1.desc)) {
                    continue;
                }
                if (tryRewriteIfNonNullForm(owner, method, get1, helpers, replacedCacheFields)
                        || tryRewriteIfNullForm(owner, method, get1, helpers,
                                replacedCacheFields)) {
                    hits++;
                    changed = true;
                    break;
                }
            }
        } while (changed);
        return hits;
    }

    private static boolean tryRewriteIfNonNullForm(String owner, MethodNode method,
            FieldInsnNode get1, Set<HelperKey> helpers, Set<String> replacedCacheFields) {
        AbstractInsnNode n1 = DeobInsnUtils.nextReal(get1);
        if (!(n1 instanceof JumpInsnNode ifNonNull) || ifNonNull.getOpcode() != Opcodes.IFNONNULL) {
            return false;
        }
        AbstractInsnNode n2 = DeobInsnUtils.nextReal(ifNonNull);
        if (!(n2 instanceof LdcInsnNode ldc) || !(ldc.cst instanceof String binaryName)) {
            return false;
        }
        AbstractInsnNode n3 = DeobInsnUtils.nextReal(ldc);
        if (!(n3 instanceof MethodInsnNode call) || !isHelperCall(owner, call, helpers)) {
            return false;
        }
        AbstractInsnNode n4 = DeobInsnUtils.nextReal(call);
        if (n4 == null || n4.getOpcode() != Opcodes.DUP) {
            return false;
        }
        AbstractInsnNode n5 = DeobInsnUtils.nextReal(n4);
        if (!(n5 instanceof FieldInsnNode put) || put.getOpcode() != Opcodes.PUTSTATIC
                || !sameField(get1, put)) {
            return false;
        }
        AbstractInsnNode n6 = DeobInsnUtils.nextReal(put);
        if (!(n6 instanceof JumpInsnNode gotoDone) || gotoDone.getOpcode() != Opcodes.GOTO) {
            return false;
        }
        AbstractInsnNode n7 = DeobInsnUtils.nextReal(gotoDone);
        if (!(n7 instanceof FieldInsnNode get2) || get2.getOpcode() != Opcodes.GETSTATIC
                || !sameField(get1, get2)) {
            return false;
        }
        if (!get2.equals(DeobInsnUtils.nextReal(ifNonNull.label))) {
            return false;
        }
        AbstractInsnNode afterGet2 = DeobInsnUtils.nextReal(get2);
        if (afterGet2 == null || !afterGet2.equals(DeobInsnUtils.nextReal(gotoDone.label))) {
            return false;
        }

        Type targetType = binaryNameToAsmType(binaryName);
        if (targetType == null) {
            return false;
        }
        method.instructions.set(get1, new LdcInsnNode(targetType));
        method.instructions.remove(ifNonNull);
        method.instructions.remove(ldc);
        method.instructions.remove(call);
        method.instructions.remove(n4);
        method.instructions.remove(put);
        method.instructions.remove(gotoDone);
        method.instructions.remove(get2);
        replacedCacheFields.add(get1.name);
        return true;
    }

    private static boolean tryRewriteIfNullForm(String owner, MethodNode method, FieldInsnNode get1,
            Set<HelperKey> helpers, Set<String> replacedCacheFields) {
        AbstractInsnNode n1 = DeobInsnUtils.nextReal(get1);
        if (!(n1 instanceof JumpInsnNode ifNull) || ifNull.getOpcode() != Opcodes.IFNULL) {
            return false;
        }
        AbstractInsnNode n2 = DeobInsnUtils.nextReal(ifNull);
        if (!(n2 instanceof FieldInsnNode get2) || get2.getOpcode() != Opcodes.GETSTATIC
                || !sameField(get1, get2)) {
            return false;
        }
        AbstractInsnNode n3 = DeobInsnUtils.nextReal(get2);
        if (!(n3 instanceof JumpInsnNode gotoDone) || gotoDone.getOpcode() != Opcodes.GOTO) {
            return false;
        }
        AbstractInsnNode n4 = DeobInsnUtils.nextReal(gotoDone);
        if (!(n4 instanceof LdcInsnNode ldc) || !(ldc.cst instanceof String binaryName)) {
            return false;
        }
        if (!ldc.equals(DeobInsnUtils.nextReal(ifNull.label))) {
            return false;
        }
        AbstractInsnNode n5 = DeobInsnUtils.nextReal(ldc);
        if (!(n5 instanceof MethodInsnNode call) || !isHelperCall(owner, call, helpers)) {
            return false;
        }
        AbstractInsnNode n6 = DeobInsnUtils.nextReal(call);
        if (n6 == null || n6.getOpcode() != Opcodes.DUP) {
            return false;
        }
        AbstractInsnNode n7 = DeobInsnUtils.nextReal(n6);
        if (!(n7 instanceof FieldInsnNode put) || put.getOpcode() != Opcodes.PUTSTATIC
                || !sameField(get1, put)) {
            return false;
        }
        AbstractInsnNode afterPut = DeobInsnUtils.nextReal(put);
        if (afterPut == null || !afterPut.equals(DeobInsnUtils.nextReal(gotoDone.label))) {
            return false;
        }

        Type targetType = binaryNameToAsmType(binaryName);
        if (targetType == null) {
            return false;
        }
        method.instructions.set(get1, new LdcInsnNode(targetType));
        method.instructions.remove(ifNull);
        method.instructions.remove(get2);
        method.instructions.remove(gotoDone);
        method.instructions.remove(ldc);
        method.instructions.remove(call);
        method.instructions.remove(n6);
        method.instructions.remove(put);
        replacedCacheFields.add(get1.name);
        return true;
    }

    private static int rewriteDirectHelperCalls(String owner, MethodNode method,
            Set<HelperKey> helpers) {
        int hits = 0;
        List<AbstractInsnNode> snapshot = new ArrayList<>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            snapshot.add(insn);
        }
        for (AbstractInsnNode insn : snapshot) {
            if (!(insn instanceof LdcInsnNode ldc) || !(ldc.cst instanceof String binaryName)) {
                continue;
            }
            AbstractInsnNode next = DeobInsnUtils.nextReal(ldc);
            if (!(next instanceof MethodInsnNode call) || !isHelperCall(owner, call, helpers)
                    || DeobInsnUtils.hasLabelBetween(ldc, call)) {
                continue;
            }
            Type targetType = binaryNameToAsmType(binaryName);
            if (targetType == null) {
                continue;
            }
            ldc.cst = targetType;
            method.instructions.remove(call);
            hits++;
        }
        return hits;
    }

    private static boolean isSyntheticClassForNameHelper(MethodNode method) {
        if ((method.access & Opcodes.ACC_STATIC) == 0
                || !"(Ljava/lang/String;)Ljava/lang/Class;".equals(method.desc)
                || !DeobInsnUtils.hasCode(method)) {
            return false;
        }
        AbstractInsnNode first = DeobInsnUtils.firstReal(method);
        if (!(first instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD
                || load.var != 0) {
            return false;
        }
        AbstractInsnNode second = DeobInsnUtils.nextReal(load);
        if (!(second instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
                || !"java/lang/Class".equals(call.owner) || !"forName".equals(call.name)
                || !"(Ljava/lang/String;)Ljava/lang/Class;".equals(call.desc)) {
            return false;
        }
        AbstractInsnNode third = DeobInsnUtils.nextReal(call);
        return third != null && third.getOpcode() == Opcodes.ARETURN;
    }

    private static boolean isHelperCall(String owner, MethodInsnNode call, Set<HelperKey> helpers) {
        return call.getOpcode() == Opcodes.INVOKESTATIC && owner.equals(call.owner)
                && "(Ljava/lang/String;)Ljava/lang/Class;".equals(call.desc)
                && helpers.contains(new HelperKey(call.owner, call.name, call.desc));
    }

    private static boolean sameField(FieldInsnNode a, FieldInsnNode b) {
        return a.owner.equals(b.owner) && a.name.equals(b.name) && a.desc.equals(b.desc);
    }

    private static Type binaryNameToAsmType(String binaryName) {
        if (binaryName == null || binaryName.isEmpty()) {
            return null;
        }
        String internal = binaryName.replace('.', '/');
        if (internal.startsWith("[")) {
            return Type.getType(internal);
        }
        return Type.getObjectType(internal);
    }
}
