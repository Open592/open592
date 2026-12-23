package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.decompile.CompileResult;
import org.open592.pipeline.decompile.DecompileOptions;
import org.open592.pipeline.decompile.SourceCompiler;
import org.open592.pipeline.decompile.VineflowerDecompiler;
import org.open592.pipeline.deob.BitShiftTransformer;
import org.open592.pipeline.deob.BitwiseComparisonTransformer;
import org.open592.pipeline.deob.ClassLiteralTransformer;
import org.open592.pipeline.deob.ControlFlowTransformer;
import org.open592.pipeline.deob.CounterFieldTransformer;
import org.open592.pipeline.deob.DeadAllocationTransformer;
import org.open592.pipeline.deob.DeadCodeTransformer;
import org.open592.pipeline.deob.ExceptionObfuscationTransformer;
import org.open592.pipeline.deob.ExceptionTracingTransformer;
import org.open592.pipeline.deob.MonitorTransformer;
import org.open592.pipeline.deob.OpaquePredicateTransformer;
import org.open592.pipeline.deob.RedundantGotoTransformer;
import org.open592.pipeline.deob.ShadowingDisambiguatorTransformer;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.pipeline.transform.JsrInlinerTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformPipeline;
import org.open592.pipeline.transform.TransformResult;
import org.open592.pipeline.transform.TransformerLab;

/**
 * Unit tests verifying each behavior-preserving Stage 3 ZKM 4.5.0 bytecode deobfuscation pass on
 * synthetic bytecode fixtures, asserting ASM validity and exact runtime equivalence on JDK 27.
 */
public final class ZkmDeobfuscationTest {

    /**
     * Verifies {@link ExceptionTracingTransformer} and {@link ExceptionObfuscationTransformer}
     * remove synthetic RuntimeException wrappers and bare ATHROW handlers while keeping real catch
     * handlers intact.
     */
    @Test
    public void removesExceptionTracingAndObfuscationHandlersButPreservesRealCatches() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "TraceSample", null, "java/lang/Object", null);

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "work", "(I)I",
                null, null);
        mv.visitCode();
        Label tryStart = new Label();
        Label ioTryStart = new Label();
        Label ioTryEnd = new Label();
        Label ioHandler = new Label();
        Label tryEnd = new Label();
        Label obfHandler = new Label();
        Label traceHandler = new Label();

        mv.visitTryCatchBlock(ioTryStart, ioTryEnd, ioHandler, "java/lang/IllegalStateException");
        mv.visitTryCatchBlock(tryStart, tryEnd, obfHandler, "java/lang/Throwable");
        mv.visitTryCatchBlock(tryStart, tryEnd, traceHandler, "java/lang/RuntimeException");

        mv.visitLabel(tryStart);
        mv.visitLabel(ioTryStart);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitLabel(ioTryEnd);
        mv.visitInsn(Opcodes.IRETURN);

        mv.visitLabel(ioHandler);
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(tryEnd);

        mv.visitLabel(obfHandler);
        mv.visitInsn(Opcodes.ATHROW);

        mv.visitLabel(traceHandler);
        mv.visitVarInsn(Opcodes.ASTORE, 1);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuffer");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("TraceSample.work(");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuffer", "<init>",
                "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuffer", "append",
                "(I)Ljava/lang/StringBuffer;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuffer", "toString",
                "()Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "rq", "a",
                "(Ljava/lang/Throwable;Ljava/lang/String;)Ljava/lang/RuntimeException;", false);
        mv.visitInsn(Opcodes.ATHROW);

        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        BytecodeModel model = modelOf(cw.toByteArray());
        TransformPipeline pipeline = new TransformPipeline(
                List.of(new ExceptionObfuscationTransformer(), new ExceptionTracingTransformer(),
                        new DeadCodeTransformer()),
                new NativeAbiGuard());
        TransformPipeline.Report report = pipeline.run(model, TransformContext.defaults());
        assertTrue(report.totalSitesPatched() >= 2);

        MethodNode work = model.requireLibrary(BytecodeModel.LIB_CLIENT).require("TraceSample")
                .classNode().methods.getFirst();
        assertEquals(1, work.tryCatchBlocks.size());
        assertEquals("java/lang/IllegalStateException", work.tryCatchBlocks.getFirst().type);
        assertTrue(new TransformerLab().validateModel(model).isValid());
    }

    /**
     * Verifies {@link OpaquePredicateTransformer} removes ZKM flow obstructors and folds opaque
     * jumps while preserving exact runtime behavior.
     *
     * @throws Exception if reflection invocation fails
     */
    @Test
    public void foldsZkmOpaquePredicatesAndRemovesObstructorField() throws Exception {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "OpaqueSample", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "ob", "Z", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "guard", "I", null, null).visitEnd();

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "classify",
                "(I)I", null, null);
        mv.visitCode();
        Label elseLabel = new Label();
        Label endLabel = new Label();
        Label skipInit = new Label();
        Label toggleTrue = new Label();
        Label storeOb = new Label();

        mv.visitFieldInsn(Opcodes.GETSTATIC, "OpaqueSample", "ob", "Z");
        mv.visitVarInsn(Opcodes.ISTORE, 1);

        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitJumpInsn(Opcodes.IFLE, elseLabel);
        mv.visitIntInsn(Opcodes.BIPUSH, 10);
        mv.visitVarInsn(Opcodes.ISTORE, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitJumpInsn(Opcodes.IFEQ, endLabel);

        mv.visitLabel(elseLabel);
        mv.visitIntInsn(Opcodes.BIPUSH, 20);
        mv.visitVarInsn(Opcodes.ISTORE, 2);

        mv.visitLabel(endLabel);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "OpaqueSample", "guard", "I");
        mv.visitJumpInsn(Opcodes.IFEQ, skipInit);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitJumpInsn(Opcodes.IFEQ, toggleTrue);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitJumpInsn(Opcodes.GOTO, storeOb);
        mv.visitLabel(toggleTrue);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitLabel(storeOb);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, "OpaqueSample", "ob", "Z");
        mv.visitLabel(skipInit);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        BytecodeModel model = modelOf(cw.toByteArray());
        TransformPipeline pipeline = new TransformPipeline(List.of(new OpaquePredicateTransformer(),
                new DeadCodeTransformer(), new RedundantGotoTransformer()), new NativeAbiGuard());
        pipeline.run(model, TransformContext.defaults());
        assertTrue(new TransformerLab().validateModel(model).isValid());

        ClassEntry entry = model.requireLibrary(BytecodeModel.LIB_CLIENT).require("OpaqueSample");
        assertTrue(entry.classNode().fields.isEmpty());

        Class<?> loaded = loadSingleClass("OpaqueSample", entry.toBytecode(model.classPath()));
        assertEquals(10, loaded.getMethod("classify", int.class).invoke(null, 5));
        assertEquals(20, loaded.getMethod("classify", int.class).invoke(null, -3));
    }

    /**
     * Verifies {@link ControlFlowTransformer} and {@link RedundantGotoTransformer} linearize
     * scrambled basic blocks while preserving exception handlers and exact runtime behavior.
     *
     * @throws Exception if reflection invocation fails
     */
    @Test
    public void reordersScrambledControlFlowAndRemovesRedundantGotos() throws Exception {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "ScrambledCfgSample", null, "java/lang/Object",
                null);

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "compute",
                "(I)I", null, null);
        mv.visitCode();
        Label blockA = new Label();
        Label blockB = new Label();
        Label blockC = new Label();
        Label tryStart = new Label();
        Label tryEnd = new Label();
        Label catchBlock = new Label();

        mv.visitTryCatchBlock(tryStart, tryEnd, catchBlock, "java/lang/ArithmeticException");

        mv.visitJumpInsn(Opcodes.GOTO, blockA);

        mv.visitLabel(blockC);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitInsn(Opcodes.IRETURN);

        mv.visitLabel(blockB);
        mv.visitLabel(tryStart);
        mv.visitIntInsn(Opcodes.BIPUSH, 100);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitVarInsn(Opcodes.ISTORE, 1);
        mv.visitLabel(tryEnd);
        mv.visitJumpInsn(Opcodes.GOTO, blockC);

        mv.visitLabel(blockA);
        mv.visitJumpInsn(Opcodes.GOTO, blockB);

        mv.visitLabel(catchBlock);
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitInsn(Opcodes.IRETURN);

        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        BytecodeModel model = modelOf(cw.toByteArray());
        TransformPipeline pipeline = new TransformPipeline(List.of(new ControlFlowTransformer(),
                new RedundantGotoTransformer(), new DeadCodeTransformer()), new NativeAbiGuard());
        TransformPipeline.Report report = pipeline.run(model, TransformContext.defaults());
        assertTrue(report.totalSitesPatched() > 0);
        assertTrue(new TransformerLab().validateModel(model).isValid());

        ClassEntry entry = model.requireLibrary(BytecodeModel.LIB_CLIENT)
                .require("ScrambledCfgSample");
        MethodNode compute = entry.classNode().methods.getFirst();
        int gotoCount = 0;
        for (AbstractInsnNode insn = compute.instructions.getFirst(); insn != null; insn = insn
                .getNext()) {
            if (insn instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.GOTO) {
                gotoCount++;
            }
        }
        assertEquals(0, gotoCount);

        Class<?> loaded = loadSingleClass("ScrambledCfgSample",
                entry.toBytecode(model.classPath()));
        assertEquals(25, loaded.getMethod("compute", int.class).invoke(null, 4));
        assertEquals(-1, loaded.getMethod("compute", int.class).invoke(null, 0));
    }

    /**
     * Verifies {@link BitwiseComparisonTransformer} simplifies all {@code (x ^ -1)} binary and
     * zero-comparison idioms while preserving exact 32-bit signed semantics across boundary values.
     *
     * @throws Exception if reflection invocation fails
     */
    @Test
    public void simplifiesBitwiseComplementComparisonsWithExact32BitSemantics() throws Exception {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "BitwiseSample", null, "java/lang/Object", null);

        emitBinaryComplementMethod(cw, "cmpLt", Opcodes.IF_ICMPLT);
        emitBinaryComplementMethod(cw, "cmpLe", Opcodes.IF_ICMPLE);
        emitConstComplementMethod(cw, "cmpConstEq", Opcodes.IF_ICMPEQ, ~60);
        emitZeroComplementMethod(cw, "cmpZeroEq", Opcodes.IFEQ);
        emitZeroComplementMethod(cw, "cmpZeroLe", Opcodes.IFLE);
        emitZeroComplementMethod(cw, "cmpZeroGt", Opcodes.IFGT);
        emitZeroComplementMethod(cw, "cmpZeroLt", Opcodes.IFLT);
        cw.visitEnd();

        BytecodeModel model = modelOf(cw.toByteArray());
        TransformResult result = new BitwiseComparisonTransformer().transform(model,
                TransformContext.defaults());
        assertEquals(7, result.sitesPatched());
        assertTrue(new TransformerLab().validateModel(model).isValid());

        ClassEntry entry = model.requireLibrary(BytecodeModel.LIB_CLIENT).require("BitwiseSample");
        for (MethodNode method : entry.classNode().methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                assertFalse(insn.getOpcode() == Opcodes.IXOR,
                        "Expected all IXOR complements simplified in " + method.name);
            }
        }

        Class<?> loaded = loadSingleClass("BitwiseSample", entry.toBytecode(model.classPath()));
        int[] edgeValues = {Integer.MIN_VALUE, -61, -2, -1, 0, 1, 60, Integer.MAX_VALUE};
        for (int a : edgeValues) {
            assertEquals(~a == ~60, loaded.getMethod("cmpConstEq", int.class).invoke(null, a));
            assertEquals(~a == 0, loaded.getMethod("cmpZeroEq", int.class).invoke(null, a));
            assertEquals(~a <= 0, loaded.getMethod("cmpZeroLe", int.class).invoke(null, a));
            assertEquals(~a > 0, loaded.getMethod("cmpZeroGt", int.class).invoke(null, a));
            assertEquals(~a < 0, loaded.getMethod("cmpZeroLt", int.class).invoke(null, a));
            for (int b : edgeValues) {
                assertEquals(~a < ~b,
                        loaded.getMethod("cmpLt", int.class, int.class).invoke(null, a, b));
                assertEquals(~a <= ~b,
                        loaded.getMethod("cmpLe", int.class, int.class).invoke(null, a, b));
            }
        }
    }

    /**
     * Verifies {@link BitShiftTransformer} normalizes obfuscated int and long shift constants
     * without changing JVMS runtime values.
     *
     * @throws Exception if reflection invocation fails
     */
    @Test
    public void normalizesBitShiftConstantsWithExactJvmSemantics() throws Exception {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "ShiftSample", null, "java/lang/Object", null);

        MethodVisitor intMv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "shiftInt",
                "(I)I", null, null);
        intMv.visitCode();
        intMv.visitVarInsn(Opcodes.ILOAD, 0);
        intMv.visitLdcInsn(1359108752);
        intMv.visitInsn(Opcodes.ISHL);
        intMv.visitInsn(Opcodes.IRETURN);
        intMv.visitMaxs(0, 0);
        intMv.visitEnd();

        MethodVisitor longMv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "shiftLong",
                "(J)J", null, null);
        longMv.visitCode();
        longMv.visitVarInsn(Opcodes.LLOAD, 0);
        longMv.visitLdcInsn(195);
        longMv.visitInsn(Opcodes.LUSHR);
        longMv.visitInsn(Opcodes.LRETURN);
        longMv.visitMaxs(0, 0);
        longMv.visitEnd();
        cw.visitEnd();

        BytecodeModel model = modelOf(cw.toByteArray());
        TransformResult result = new BitShiftTransformer().transform(model,
                TransformContext.defaults());
        assertEquals(2, result.sitesPatched());
        assertTrue(new TransformerLab().validateModel(model).isValid());

        ClassEntry entry = model.requireLibrary(BytecodeModel.LIB_CLIENT).require("ShiftSample");
        Class<?> loaded = loadSingleClass("ShiftSample", entry.toBytecode(model.classPath()));
        int intShift = 1359108752;
        int longShift = 195;
        assertEquals(42 << (intShift & 31),
                loaded.getMethod("shiftInt", int.class).invoke(null, 42));
        assertEquals(0x123456789ABCDEF0L >>> (longShift & 63),
                loaded.getMethod("shiftLong", long.class).invoke(null, 0x123456789ABCDEF0L));
    }

    /**
     * Verifies {@link CounterFieldTransformer}, {@link MonitorTransformer},
     * {@link ClassLiteralTransformer}, and {@link ShadowingDisambiguatorTransformer} clean their
     * target patterns cleanly and compile under JDK 27.
     *
     * @param tempDir temporary test workspace
     * @throws Exception if decompilation or compilation fails
     */
    @Test
    public void cleansCountersMonitorsClassLiteralsAndShadowing(@TempDir Path tempDir)
            throws Exception {
        ClassWriter targetClass = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        targetClass.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "a", null, "java/lang/Object", null);
        targetClass.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "val", "I", null, 7)
                .visitEnd();
        targetClass.visitEnd();

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "CombinedCleanSample", null, "java/lang/Object",
                null);
        cw.visitField(Opcodes.ACC_STATIC, "deadCounter", "I", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_STATIC, "liveCounter", "I", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_STATIC, "a", "I", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_STATIC, "classCache", "Ljava/lang/Class;", null, null).visitEnd();

        MethodVisitor classHelper = cw.visitMethod(Opcodes.ACC_STATIC, "classHelper",
                "(Ljava/lang/String;)Ljava/lang/Class;", null, null);
        classHelper.visitCode();
        classHelper.visitVarInsn(Opcodes.ALOAD, 0);
        classHelper.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName",
                "(Ljava/lang/String;)Ljava/lang/Class;", false);
        classHelper.visitInsn(Opcodes.ARETURN);
        classHelper.visitMaxs(0, 0);
        classHelper.visitEnd();

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "runWork",
                "(Ljava/lang/Object;)I", null, null);
        mv.visitCode();
        Label cacheHit = new Label();
        Label cacheDone = new Label();
        mv.visitFieldInsn(Opcodes.GETSTATIC, "CombinedCleanSample", "deadCounter", "I");
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, "CombinedCleanSample", "deadCounter", "I");

        mv.visitFieldInsn(Opcodes.GETSTATIC, "CombinedCleanSample", "liveCounter", "I");
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, "CombinedCleanSample", "liveCounter", "I");

        mv.visitFieldInsn(Opcodes.GETSTATIC, "CombinedCleanSample", "classCache",
                "Ljava/lang/Class;");
        mv.visitJumpInsn(Opcodes.IFNONNULL, cacheHit);
        mv.visitLdcInsn("java.lang.String");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "CombinedCleanSample", "classHelper",
                "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitInsn(Opcodes.DUP);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, "CombinedCleanSample", "classCache",
                "Ljava/lang/Class;");
        mv.visitJumpInsn(Opcodes.GOTO, cacheDone);
        mv.visitLabel(cacheHit);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "CombinedCleanSample", "classCache",
                "Ljava/lang/Class;");
        mv.visitLabel(cacheDone);
        mv.visitInsn(Opcodes.POP);

        mv.visitFieldInsn(Opcodes.GETSTATIC, "a", "val", "I");
        mv.visitFieldInsn(Opcodes.GETSTATIC, "CombinedCleanSample", "liveCounter", "I");
        mv.visitInsn(Opcodes.IADD);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "CombinedCleanSample", "a", "I");
        mv.visitInsn(Opcodes.IADD);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(targetClass.toByteArray());
        lib.putBytes(cw.toByteArray());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        TransformPipeline pipeline = new TransformPipeline(List.of(new JsrInlinerTransformer(),
                new MonitorTransformer(), new ClassLiteralTransformer(),
                new CounterFieldTransformer(), new ShadowingDisambiguatorTransformer()),
                new NativeAbiGuard());
        pipeline.run(model, TransformContext.defaults());
        assertTrue(new TransformerLab().validateModel(model).isValid());

        ClassEntry cleaned = lib.require("CombinedCleanSample");
        assertTrue(
                cleaned.classNode().fields.stream().noneMatch(f -> "deadCounter".equals(f.name)));
        assertTrue(cleaned.classNode().fields.stream().anyMatch(f -> "liveCounter".equals(f.name)));
        assertTrue(cleaned.classNode().fields.stream().noneMatch(f -> "classCache".equals(f.name)));
        assertTrue(cleaned.classNode().fields.stream().anyMatch(f -> "f_a".equals(f.name)));

        Path srcDir = tempDir.resolve("src");
        Path classesDir = tempDir.resolve("classes");
        new VineflowerDecompiler(null).decompile(model, BytecodeModel.LIB_CLIENT, srcDir,
                DecompileOptions.defaults());
        CompileResult compile = new SourceCompiler(null).compileDirectory(srcDir, classesDir,
                List.of());
        assertTrue(compile.success(), () -> "Compile diagnostics: " + compile.diagnostics());
    }

    /**
     * Verifies {@link ShadowingDisambiguatorTransformer} disambiguates same-name, same-arity
     * numeric primitive overloads across an inheritance hierarchy so Vineflower-omitted widening
     * casts (such as {@code int} to {@code float}) cannot silently bind to the wrong overload.
     *
     * @param tempDir temporary test workspace
     * @throws Exception if decompilation, compilation, or reflection fails
     */
    @Test
    public void disambiguatesNumericPrimitiveOverloadsAcrossHierarchy(@TempDir Path tempDir)
            throws Exception {
        ClassWriter parentCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        parentCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "BaseBuf", null, "java/lang/Object", null);
        MethodVisitor parentInit = parentCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null,
                null);
        parentInit.visitCode();
        parentInit.visitVarInsn(Opcodes.ALOAD, 0);
        parentInit.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V",
                false);
        parentInit.visitInsn(Opcodes.RETURN);
        parentInit.visitMaxs(0, 0);
        parentInit.visitEnd();
        MethodVisitor parentPutInt = parentCw.visitMethod(Opcodes.ACC_PUBLIC, "a", "(II)I", null,
                null);
        parentPutInt.visitCode();
        parentPutInt.visitIntInsn(Opcodes.BIPUSH, 10);
        parentPutInt.visitInsn(Opcodes.IRETURN);
        parentPutInt.visitMaxs(0, 0);
        parentPutInt.visitEnd();
        parentCw.visitEnd();

        ClassWriter childCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        childCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "FloatBuf", null, "BaseBuf", null);
        MethodVisitor childInit = childCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null,
                null);
        childInit.visitCode();
        childInit.visitVarInsn(Opcodes.ALOAD, 0);
        childInit.visitMethodInsn(Opcodes.INVOKESPECIAL, "BaseBuf", "<init>", "()V", false);
        childInit.visitInsn(Opcodes.RETURN);
        childInit.visitMaxs(0, 0);
        childInit.visitEnd();
        MethodVisitor childPutFloat = childCw.visitMethod(Opcodes.ACC_PUBLIC, "a", "(FI)I", null,
                null);
        childPutFloat.visitCode();
        childPutFloat.visitIntInsn(Opcodes.BIPUSH, 20);
        childPutFloat.visitInsn(Opcodes.IRETURN);
        childPutFloat.visitMaxs(0, 0);
        childPutFloat.visitEnd();
        childCw.visitEnd();

        ClassWriter callerCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        callerCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "BufCaller", null, "java/lang/Object",
                null);
        MethodVisitor callFloat = callerCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "callFloatWithInt", "(I)I", null, null);
        callFloat.visitCode();
        callFloat.visitTypeInsn(Opcodes.NEW, "FloatBuf");
        callFloat.visitInsn(Opcodes.DUP);
        callFloat.visitMethodInsn(Opcodes.INVOKESPECIAL, "FloatBuf", "<init>", "()V", false);
        callFloat.visitVarInsn(Opcodes.ILOAD, 0);
        callFloat.visitInsn(Opcodes.I2F);
        callFloat.visitInsn(Opcodes.ICONST_1);
        callFloat.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "FloatBuf", "a", "(FI)I", false);
        callFloat.visitInsn(Opcodes.IRETURN);
        callFloat.visitMaxs(0, 0);
        callFloat.visitEnd();
        callerCw.visitEnd();

        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(parentCw.toByteArray());
        lib.putBytes(childCw.toByteArray());
        lib.putBytes(callerCw.toByteArray());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        TransformPipeline pipeline = new TransformPipeline(
                List.of(new ShadowingDisambiguatorTransformer()), new NativeAbiGuard());
        pipeline.run(model, TransformContext.defaults());
        assertTrue(new TransformerLab().validateModel(model).isValid());

        Path srcDir = tempDir.resolve("src");
        Path classesDir = tempDir.resolve("classes");
        new VineflowerDecompiler(null).decompile(model, BytecodeModel.LIB_CLIENT, srcDir,
                DecompileOptions.defaults());
        CompileResult compile = new SourceCompiler(null).compileDirectory(srcDir, classesDir,
                List.of());
        assertTrue(compile.success(), () -> "Compile diagnostics: " + compile.diagnostics());

        Map<String, byte[]> compiled = Map.of("BaseBuf",
                java.nio.file.Files.readAllBytes(classesDir.resolve("BaseBuf.class")), "FloatBuf",
                java.nio.file.Files.readAllBytes(classesDir.resolve("FloatBuf.class")), "BufCaller",
                java.nio.file.Files.readAllBytes(classesDir.resolve("BufCaller.class")));
        Class<?> callerClass = new MapClassLoader(compiled).loadClass("BufCaller");
        assertEquals(20, callerClass.getMethod("callFloatWithInt", int.class).invoke(null, 5));
    }

    /**
     * Verifies {@link DeadAllocationTransformer} eliminates discarded allocations of provably pure
     * constructors (both bare and {@code DUP}/{@code POP} forms) and drops empty {@code <clinit>}
     * methods while preserving live assigned allocations and side-effecting constructors.
     *
     * @throws Exception if reflection invocation fails
     */
    @Test
    public void removesDiscardedPureAllocationsAndPreservesSideEffects() throws Exception {
        ClassWriter pureCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        pureCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "PureText", null,
                "java/lang/Object", null);
        pureCw.visitField(Opcodes.ACC_PRIVATE, "texts", "[Ljava/lang/String;", null, null)
                .visitEnd();
        MethodVisitor pureInit = pureCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>",
                "(Ljava/lang/String;Ljava/lang/String;)V", null, null);
        pureInit.visitCode();
        pureInit.visitVarInsn(Opcodes.ALOAD, 0);
        pureInit.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        pureInit.visitVarInsn(Opcodes.ALOAD, 0);
        pureInit.visitInsn(Opcodes.ICONST_2);
        pureInit.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        pureInit.visitInsn(Opcodes.DUP);
        pureInit.visitInsn(Opcodes.ICONST_0);
        pureInit.visitVarInsn(Opcodes.ALOAD, 1);
        pureInit.visitInsn(Opcodes.AASTORE);
        pureInit.visitInsn(Opcodes.DUP);
        pureInit.visitInsn(Opcodes.ICONST_1);
        pureInit.visitVarInsn(Opcodes.ALOAD, 2);
        pureInit.visitInsn(Opcodes.AASTORE);
        pureInit.visitFieldInsn(Opcodes.PUTFIELD, "PureText", "texts", "[Ljava/lang/String;");
        pureInit.visitInsn(Opcodes.RETURN);
        pureInit.visitMaxs(0, 0);
        pureInit.visitEnd();
        pureCw.visitEnd();

        ClassWriter impureCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        impureCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "ImpureTracker", null,
                "java/lang/Object", null);
        impureCw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "constructed", "I", null, null)
                .visitEnd();
        MethodVisitor impureInit = impureCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(I)V", null,
                null);
        impureInit.visitCode();
        impureInit.visitVarInsn(Opcodes.ALOAD, 0);
        impureInit.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V",
                false);
        impureInit.visitFieldInsn(Opcodes.GETSTATIC, "ImpureTracker", "constructed", "I");
        impureInit.visitVarInsn(Opcodes.ILOAD, 1);
        impureInit.visitInsn(Opcodes.IADD);
        impureInit.visitFieldInsn(Opcodes.PUTSTATIC, "ImpureTracker", "constructed", "I");
        impureInit.visitInsn(Opcodes.RETURN);
        impureInit.visitMaxs(0, 0);
        impureInit.visitEnd();
        impureCw.visitEnd();

        ClassWriter orphanOnlyCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        orphanOnlyCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "OrphanOnly", null, "java/lang/Object",
                null);
        MethodVisitor orphanClinit = orphanOnlyCw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V",
                null, null);
        orphanClinit.visitCode();
        orphanClinit.visitTypeInsn(Opcodes.NEW, "PureText");
        orphanClinit.visitLdcInsn("Dead EN");
        orphanClinit.visitLdcInsn("Dead DE");
        orphanClinit.visitMethodInsn(Opcodes.INVOKESPECIAL, "PureText", "<init>",
                "(Ljava/lang/String;Ljava/lang/String;)V", false);
        orphanClinit.visitInsn(Opcodes.RETURN);
        orphanClinit.visitMaxs(0, 0);
        orphanClinit.visitEnd();
        orphanOnlyCw.visitEnd();

        ClassWriter mixedCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        mixedCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "MixedHolder", null, "java/lang/Object",
                null);
        mixedCw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "KEPT", "LPureText;", null,
                null).visitEnd();
        MethodVisitor mixedClinit = mixedCw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null,
                null);
        mixedClinit.visitCode();
        mixedClinit.visitTypeInsn(Opcodes.NEW, "PureText");
        mixedClinit.visitInsn(Opcodes.DUP);
        mixedClinit.visitLdcInsn("Kept EN");
        mixedClinit.visitLdcInsn("Kept DE");
        mixedClinit.visitMethodInsn(Opcodes.INVOKESPECIAL, "PureText", "<init>",
                "(Ljava/lang/String;Ljava/lang/String;)V", false);
        mixedClinit.visitFieldInsn(Opcodes.PUTSTATIC, "MixedHolder", "KEPT", "LPureText;");
        mixedClinit.visitTypeInsn(Opcodes.NEW, "PureText");
        mixedClinit.visitInsn(Opcodes.DUP);
        mixedClinit.visitLdcInsn("Popped EN");
        mixedClinit.visitLdcInsn("Popped DE");
        mixedClinit.visitMethodInsn(Opcodes.INVOKESPECIAL, "PureText", "<init>",
                "(Ljava/lang/String;Ljava/lang/String;)V", false);
        mixedClinit.visitInsn(Opcodes.POP);
        mixedClinit.visitTypeInsn(Opcodes.NEW, "ImpureTracker");
        mixedClinit.visitIntInsn(Opcodes.BIPUSH, 7);
        mixedClinit.visitMethodInsn(Opcodes.INVOKESPECIAL, "ImpureTracker", "<init>", "(I)V",
                false);
        mixedClinit.visitInsn(Opcodes.RETURN);
        mixedClinit.visitMaxs(0, 0);
        mixedClinit.visitEnd();
        mixedCw.visitEnd();

        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(pureCw.toByteArray());
        lib.putBytes(impureCw.toByteArray());
        lib.putBytes(orphanOnlyCw.toByteArray());
        lib.putBytes(mixedCw.toByteArray());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        TransformPipeline pipeline = new TransformPipeline(List.of(new DeadAllocationTransformer()),
                new NativeAbiGuard());
        TransformPipeline.Report report = pipeline.run(model, TransformContext.defaults());
        assertEquals(2, report.totalSitesPatched());
        assertTrue(new TransformerLab().validateModel(model).isValid());

        ClassEntry orphanEntry = lib.require("OrphanOnly");
        assertTrue(
                orphanEntry.classNode().methods.stream().noneMatch(m -> "<clinit>".equals(m.name)));

        Map<String, byte[]> compiled = Map.of("PureText",
                lib.require("PureText").toBytecode(model.classPath()), "ImpureTracker",
                lib.require("ImpureTracker").toBytecode(model.classPath()), "MixedHolder",
                lib.require("MixedHolder").toBytecode(model.classPath()));
        MapClassLoader loader = new MapClassLoader(compiled);
        Class<?> mixedClass = loader.loadClass("MixedHolder");
        assertTrue(mixedClass.getField("KEPT").get(null) != null);
        Class<?> impureClass = loader.loadClass("ImpureTracker");
        assertEquals(7, impureClass.getField("constructed").getInt(null));
    }

    private static void emitBinaryComplementMethod(ClassWriter cw, String name, int jumpOp) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, "(II)Z",
                null, null);
        mv.visitCode();
        Label trueLabel = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitInsn(Opcodes.IXOR);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitInsn(Opcodes.IXOR);
        mv.visitJumpInsn(jumpOp, trueLabel);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(trueLabel);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitConstComplementMethod(ClassWriter cw, String name, int jumpOp,
            int rhsConst) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, "(I)Z",
                null, null);
        mv.visitCode();
        Label trueLabel = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitInsn(Opcodes.IXOR);
        mv.visitIntInsn(Opcodes.BIPUSH, rhsConst);
        mv.visitJumpInsn(jumpOp, trueLabel);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(trueLabel);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitZeroComplementMethod(ClassWriter cw, String name, int jumpOp) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, "(I)Z",
                null, null);
        mv.visitCode();
        Label trueLabel = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitInsn(Opcodes.IXOR);
        mv.visitJumpInsn(jumpOp, trueLabel);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(trueLabel);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static BytecodeModel modelOf(byte[] classBytes) {
        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(classBytes);
        return BytecodeModel.fromLibrary(lib);
    }

    private static Class<?> loadSingleClass(String name, byte[] bytes)
            throws ClassNotFoundException {
        return new MapClassLoader(Map.of(name, bytes)).loadClass(name);
    }

    private static final class MapClassLoader extends ClassLoader {

        private final Map<String, byte[]> classes;

        private MapClassLoader(Map<String, byte[]> classes) {
            super(ZkmDeobfuscationTest.class.getClassLoader());
            this.classes = classes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = this.classes.get(name);
            if (bytes != null) {
                return defineClass(name, bytes, 0, bytes.length);
            }
            return super.findClass(name);
        }
    }
}
