package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.open592.pipeline.decompile.DecompileOptions;
import org.open592.pipeline.decompile.VineflowerDecompiler;
import org.open592.pipeline.mapping.MappingHarvester;
import org.open592.pipeline.mapping.MappingRemapperTransformer;
import org.open592.pipeline.mapping.MappingRepository;
import org.open592.pipeline.mapping.MappingSet;
import org.open592.pipeline.mapping.MappingValidationException;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformerLab;

/**
 * Unit tests covering {@link MappingSet} deterministic YAML round-trip serialization,
 * {@link MappingRemapperTransformer} hierarchy-aware method propagation and {@code NativeAbiGuard}
 * rejection, and {@link MappingHarvester}.
 */
public final class MappingEngineTest {

    /**
     * Verifies {@link MappingSet} writes deterministically sorted YAML and round-trips losslessly.
     *
     * @param tempDir temporary test directory
     * @throws Exception if file I/O fails
     */
    @Test
    public void roundTripsMappingSetYamlDeterministically(@TempDir Path tempDir) throws Exception {
        MappingSet original = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("rd", "LocType", "nxt:config/LocType", "World scenery object definition.")
                .putClass("iv", "Packet", "nxt:jagex3/Packet", "Wire buffer codec.")
                .putField(new MappingSet.FieldMapping("iv", "rb", "I", "pos", "nxt:jagex3/Packet",
                        "Current buffer offset."))
                .putField(new MappingSet.FieldMapping("rd", "o", "Lgk;", "CANCEL", "LocalizedText",
                        "nxt:jag::game::LocalisedText", "Cancel action label."))
                .putMethod(new MappingSet.MethodMapping("iv", "a", "(I)I", "g1", Map.of(0, "guard"),
                        "nxt:jagex3/Packet", "Reads an unsigned byte."))
                .putMethod(new MappingSet.MethodMapping("rd", "f", "(I)I", "compute", "MathUtil",
                        Map.of(0, "value"), "test:reloc", "Relocated static helper."))
                .build();

        Path yamlFile = tempDir.resolve("client.yaml");
        original.writeYaml(yamlFile);
        String firstDump = Files.readString(yamlFile, StandardCharsets.UTF_8);

        MappingSet reloaded = MappingSet.loadYaml(yamlFile, BytecodeModel.LIB_CLIENT);
        assertEquals(original.classes(), reloaded.classes());
        assertEquals(original.fields(), reloaded.fields());
        assertEquals(original.methods(), reloaded.methods());
        assertEquals(firstDump, reloaded.toYaml());
    }

    /**
     * Verifies {@link MappingRemapperTransformer} propagates virtual method renames across
     * superclasses and subclasses, remaps call sites and fields, and produces valid bytecode.
     *
     * @throws Exception if reflection invocation fails
     */
    @Test
    public void propagatesMethodRenamesAcrossOverrideHierarchies() throws Exception {
        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(synthesizeBaseClass());
        lib.putBytes(synthesizeSubClass());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        MappingSet mappings = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("aa", "BaseNode", "test:hierarchy", "Base node.")
                .putClass("bb", "SubNode", "test:hierarchy", "Sub node.")
                .putField(new MappingSet.FieldMapping("aa", "f", "I", "value", "test:hierarchy",
                        "Node value."))
                .putMethod(new MappingSet.MethodMapping("aa", "m", "(I)I", "compute",
                        Map.of(0, "delta"), "test:hierarchy", "Computes value."))
                .build();

        new MappingRemapperTransformer(mappings).transform(model, TransformContext.defaults());
        assertTrue(new TransformerLab().validateModel(model).isValid());
        assertTrue(lib.contains("BaseNode"));
        assertTrue(lib.contains("SubNode"));

        ClassEntry subEntry = lib.require("SubNode");
        assertTrue(subEntry.classNode().methods.stream()
                .anyMatch(m -> "compute".equals(m.name) && "(I)I".equals(m.desc)));

        Map<String, byte[]> compiled = Map.of("BaseNode",
                lib.require("BaseNode").toBytecode(model.classPath()), "SubNode",
                subEntry.toBytecode(model.classPath()));
        ClassLoader loader = new InMemoryClassLoader(compiled);
        Class<?> subClass = loader.loadClass("SubNode");
        Object instance = subClass.getDeclaredConstructor().newInstance();
        assertEquals(15, subClass.getMethod("invokeSelf", int.class).invoke(instance, 5));
    }

    /**
     * Verifies {@link MappingRemapperTransformer} rejects any mapping touching protected JNI
     * classes, native descriptor types, {@code nativeid} fields, {@code qa} callbacks, or pinned
     * entry points.
     */
    @Test
    public void rejectsProtectedNativeSymbolsAndPinnedEntryPoints() {
        BytecodeModel model = synthesizeNativeProtectedModel();

        MappingSet renameNativeClass = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("qa", "Sw3dToolkit", "bad", "").build();
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(renameNativeClass).transform(model.copy(),
                        TransformContext.defaults()));

        MappingSet renameNativeDescType = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("ya", "Toolkit", "bad", "").build();
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(renameNativeDescType).transform(model.copy(),
                        TransformContext.defaults()));

        MappingSet renameNativeIdField = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putField(new MappingSet.FieldMapping("qa", "nativeid", "J", "handle", "bad", ""))
                .build();
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(renameNativeIdField).transform(model.copy(),
                        TransformContext.defaults()));

        MappingSet renameQaCallback = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putMethod(new MappingSet.MethodMapping("qa", "SA", "()Ljava/lang/Object;",
                        "getObj", Map.of(), "bad", ""))
                .build();
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(renameQaCallback).transform(model.copy(),
                        TransformContext.defaults()));

        MappingSet renameEntryPoint = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("client", "GameClient", "bad", "").build();
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(renameEntryPoint).transform(model.copy(),
                        TransformContext.defaults()));

        MappingRepository mismatchedSignLink = MappingRepository.of(Map.of(BytecodeModel.LIB_CLIENT,
                MappingSet.builder(BytecodeModel.LIB_CLIENT).putClass("et", "SignLink", "", "")
                        .build(),
                BytecodeModel.LIB_SIGNLINK, MappingSet.builder(BytecodeModel.LIB_SIGNLINK)
                        .putClass("et", "DifferentName", "", "").build()));
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(mismatchedSignLink).transform(model.copy(),
                        TransformContext.defaults()));
    }

    /**
     * Verifies {@link MappingHarvester} extracts {@code @OriginalClass} names and Javadoc from Java
     * sources and merges valid non-conflicting entries while rejecting conflicts and JNI
     * violations.
     *
     * @param tempDir temporary test workspace
     * @throws Exception if file I/O fails
     */
    @Test
    public void harvestsValidCandidatesAndRejectsConflictsAndAbiViolations(@TempDir Path tempDir)
            throws Exception {
        BytecodeModel model = synthesizeNativeProtectedModel();
        Path sourcesDir = Files.createDirectories(tempDir.resolve("src"));
        Files.writeString(sourcesDir.resolve("LocType.java"), """
                /** World scenery object configuration. */
                @OriginalClass("client!rd")
                public final class LocType {
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(sourcesDir.resolve("Sw3dBad.java"), """
                /** Illegal rename of native class. */
                @OriginalClass("client!qa")
                public final class Sw3dBad {
                }
                """, StandardCharsets.UTF_8);

        MappingSet existing = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("iv", "Packet", "nxt:Packet", "Packet codec.").build();
        MappingHarvester harvester = new MappingHarvester();
        MappingSet extracted = harvester.extractFromSources(sourcesDir, BytecodeModel.LIB_CLIENT,
                existing);
        assertEquals(2, extracted.classes().size());

        MappingSet candidates = extracted.toBuilder()
                .putClass("iv", "ConflictingBuffer", "bad", "Conflicts with Packet.").build();
        MappingHarvester.HarvestResult result = harvester.mergeCandidates(model, existing,
                candidates);

        assertEquals(1, result.acceptedEntries());
        assertEquals(2, result.rejectedReasons().size());
        assertEquals("LocType", result.mergedSet().findClass("rd").orElseThrow().mappedName());
        assertEquals("Packet", result.mergedSet().findClass("iv").orElseThrow().mappedName());
        assertFalse(result.mergedSet().findClass("qa").isPresent());
    }

    /**
     * Verifies {@code move_to} relocates static constant fields (extracting {@code <clinit>},
     * stripping null teardown writes, marking {@code final}) into an existing mapped class and
     * relocates static methods and mutable globals into a synthesized target class while preserving
     * runtime behavior.
     *
     * @throws Exception if reflection invocation fails
     */
    @Test
    public void relocatesStaticFieldsAndMethodsViaMoveTo() throws Exception {
        ClassWriter textCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        textCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "gk", null,
                "java/lang/Object", null);
        textCw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "value", "Ljava/lang/String;",
                null, null).visitEnd();
        MethodVisitor textInit = textCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>",
                "(Ljava/lang/String;)V", null, null);
        textInit.visitCode();
        textInit.visitVarInsn(Opcodes.ALOAD, 0);
        textInit.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        textInit.visitVarInsn(Opcodes.ALOAD, 0);
        textInit.visitVarInsn(Opcodes.ALOAD, 1);
        textInit.visitFieldInsn(Opcodes.PUTFIELD, "gk", "value", "Ljava/lang/String;");
        textInit.visitInsn(Opcodes.RETURN);
        textInit.visitMaxs(0, 0);
        textInit.visitEnd();
        textCw.visitEnd();

        ClassWriter hostCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        hostCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "jk", null,
                "java/lang/Object", null);
        hostCw.visitField(Opcodes.ACC_STATIC, "o", "Lgk;", null, null).visitEnd();
        hostCw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "bias", "I", null, null)
                .visitEnd();
        MethodVisitor clinit = hostCw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null,
                null);
        clinit.visitCode();
        clinit.visitTypeInsn(Opcodes.NEW, "gk");
        clinit.visitInsn(Opcodes.DUP);
        clinit.visitLdcInsn("Cancel");
        clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, "gk", "<init>", "(Ljava/lang/String;)V",
                false);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, "jk", "o", "Lgk;");
        clinit.visitIntInsn(Opcodes.BIPUSH, 5);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, "jk", "bias", "I");
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();

        MethodVisitor cleanup = hostCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "cleanup", "()V", null, null);
        cleanup.visitCode();
        cleanup.visitInsn(Opcodes.ACONST_NULL);
        cleanup.visitFieldInsn(Opcodes.PUTSTATIC, "jk", "o", "Lgk;");
        cleanup.visitInsn(Opcodes.RETURN);
        cleanup.visitMaxs(0, 0);
        cleanup.visitEnd();

        MethodVisitor helper = hostCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "a",
                "(I)I", null, null);
        helper.visitCode();
        helper.visitVarInsn(Opcodes.ILOAD, 0);
        helper.visitFieldInsn(Opcodes.GETSTATIC, "jk", "bias", "I");
        helper.visitInsn(Opcodes.IADD);
        helper.visitInsn(Opcodes.IRETURN);
        helper.visitMaxs(0, 0);
        helper.visitEnd();
        hostCw.visitEnd();

        ClassWriter callerCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        callerCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "Caller", null, "java/lang/Object", null);
        MethodVisitor readText = callerCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "readCancel", "()Ljava/lang/String;", null, null);
        readText.visitCode();
        readText.visitFieldInsn(Opcodes.GETSTATIC, "jk", "o", "Lgk;");
        readText.visitFieldInsn(Opcodes.GETFIELD, "gk", "value", "Ljava/lang/String;");
        readText.visitInsn(Opcodes.ARETURN);
        readText.visitMaxs(0, 0);
        readText.visitEnd();
        MethodVisitor callHelper = callerCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "callHelper", "(I)I", null, null);
        callHelper.visitCode();
        callHelper.visitVarInsn(Opcodes.ILOAD, 0);
        callHelper.visitMethodInsn(Opcodes.INVOKESTATIC, "jk", "a", "(I)I", false);
        callHelper.visitInsn(Opcodes.IRETURN);
        callHelper.visitMaxs(0, 0);
        callHelper.visitEnd();
        callerCw.visitEnd();

        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(textCw.toByteArray());
        lib.putBytes(hostCw.toByteArray());
        lib.putBytes(callerCw.toByteArray());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        MappingSet mappings = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("gk", "LocalizedText", "test", "Text table.")
                .putClass("jk", "ModeGame", "test", "Mode descriptor.")
                .putField(new MappingSet.FieldMapping("jk", "o", "Lgk;", "CANCEL", "LocalizedText",
                        "test", "Cancel text."))
                .putMethod(new MappingSet.MethodMapping("jk", "a", "(I)I", "addBias", "PlayerInfo",
                        Map.of(0, "input"), "test", "Adds private host bias."))
                .build();

        new MappingRemapperTransformer(mappings).transform(model, TransformContext.defaults());
        assertTrue(new TransformerLab().validateModel(model).isValid());
        assertTrue(lib.contains("LocalizedText"));
        assertTrue(lib.contains("ModeGame"));
        assertTrue(lib.contains("PlayerInfo"));

        ClassEntry ltEntry = lib.require("LocalizedText");
        assertTrue(ltEntry.classNode().fields.stream()
                .anyMatch(f -> "CANCEL".equals(f.name) && (f.access & Opcodes.ACC_FINAL) != 0));
        ClassEntry modeEntry = lib.require("ModeGame");
        assertTrue(modeEntry.classNode().fields.stream().noneMatch(f -> "CANCEL".equals(f.name)));
        assertTrue(modeEntry.classNode().methods.stream().noneMatch(m -> "addBias".equals(m.name)));
        ClassEntry piEntry = lib.require("PlayerInfo");
        assertTrue(piEntry.classNode().methods.stream().anyMatch(m -> "addBias".equals(m.name)));

        Map<String, byte[]> compiled = Map.of("LocalizedText",
                ltEntry.toBytecode(model.classPath()), "ModeGame",
                modeEntry.toBytecode(model.classPath()), "PlayerInfo",
                piEntry.toBytecode(model.classPath()), "Caller",
                lib.require("Caller").toBytecode(model.classPath()));
        ClassLoader loader = new InMemoryClassLoader(compiled);
        Class<?> modeClass = loader.loadClass("ModeGame");
        modeClass.getMethod("cleanup").invoke(null);
        Class<?> callerClass = loader.loadClass("Caller");
        assertEquals("Cancel", callerClass.getMethod("readCancel").invoke(null));
        assertEquals(12, callerClass.getMethod("callHelper", int.class).invoke(null, 7));
    }

    /**
     * Verifies {@link MappingRemapperTransformer} rejects invalid {@code move_to} relocations
     * (non-static members, protected JNI targets, or original-name targets when renamed).
     */
    @Test
    public void rejectsIllegalMoveToRelocations() {
        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(synthesizeBaseClass());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        MappingSet moveInstanceField = MappingSet.builder(BytecodeModel.LIB_CLIENT).putField(
                new MappingSet.FieldMapping("aa", "f", "I", "value", "OtherHolder", "bad", ""))
                .build();
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(moveInstanceField).transform(model.copy(),
                        TransformContext.defaults()));

        MappingSet moveInstanceMethod = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putMethod(new MappingSet.MethodMapping("aa", "m", "(I)I", "compute", "OtherHolder",
                        Map.of(), "bad", ""))
                .build();
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(moveInstanceMethod).transform(model.copy(),
                        TransformContext.defaults()));
    }

    /**
     * Verifies constructor ({@code <init>}) and method argument renaming (via
     * {@code LocalVariableTable} and {@code MethodParameters}), override parameter-name
     * propagation, and side-effect-safe declarative {@code param_order} permutation on both pure
     * and side-effecting call sites.
     *
     * @param tempDir temporary test directory
     * @throws Exception if decompilation or reflection invocation fails
     */
    @Test
    public void renamesAndReordersConstructorAndMethodArgumentsPreservingEvaluationOrder(
            @TempDir Path tempDir) throws Exception {
        ClassWriter itemCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        itemCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "it", null, "java/lang/Object", null);
        itemCw.visitField(Opcodes.ACC_PUBLIC, "label", "Ljava/lang/String;", null, null).visitEnd();
        itemCw.visitField(Opcodes.ACC_PUBLIC, "count", "I", null, null).visitEnd();
        MethodVisitor ctor = itemCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>",
                "(ILjava/lang/String;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 2);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, "it", "label", "Ljava/lang/String;");
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ILOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, "it", "count", "I");
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        MethodVisitor combine = itemCw.visitMethod(Opcodes.ACC_PUBLIC, "f", "(II)I", null, null);
        combine.visitCode();
        combine.visitVarInsn(Opcodes.ILOAD, 1);
        combine.visitIntInsn(Opcodes.BIPUSH, 10);
        combine.visitInsn(Opcodes.IMUL);
        combine.visitVarInsn(Opcodes.ILOAD, 2);
        combine.visitInsn(Opcodes.IADD);
        combine.visitInsn(Opcodes.IRETURN);
        combine.visitMaxs(0, 0);
        combine.visitEnd();
        MethodVisitor partial = itemCw.visitMethod(Opcodes.ACC_PUBLIC, "p", "(II)I", null, null);
        partial.visitCode();
        partial.visitVarInsn(Opcodes.ILOAD, 1);
        partial.visitVarInsn(Opcodes.ILOAD, 2);
        partial.visitInsn(Opcodes.IADD);
        partial.visitInsn(Opcodes.IRETURN);
        partial.visitMaxs(0, 0);
        partial.visitEnd();
        itemCw.visitEnd();

        ClassWriter callerCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        callerCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "Caller", null, "java/lang/Object", null);
        callerCw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "seq", "I", null, null)
                .visitEnd();
        MethodVisitor nextVal = callerCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "next", "()I", null, null);
        nextVal.visitCode();
        nextVal.visitFieldInsn(Opcodes.GETSTATIC, "Caller", "seq", "I");
        nextVal.visitInsn(Opcodes.ICONST_1);
        nextVal.visitInsn(Opcodes.IADD);
        nextVal.visitInsn(Opcodes.DUP);
        nextVal.visitFieldInsn(Opcodes.PUTSTATIC, "Caller", "seq", "I");
        nextVal.visitInsn(Opcodes.IRETURN);
        nextVal.visitMaxs(0, 0);
        nextVal.visitEnd();
        MethodVisitor runTest = callerCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "runOrdered", "()Ljava/lang/String;", null, null);
        runTest.visitCode();
        runTest.visitInsn(Opcodes.ICONST_0);
        runTest.visitFieldInsn(Opcodes.PUTSTATIC, "Caller", "seq", "I");
        runTest.visitTypeInsn(Opcodes.NEW, "it");
        runTest.visitInsn(Opcodes.DUP);
        runTest.visitIntInsn(Opcodes.BIPUSH, 42);
        runTest.visitLdcInsn("sword");
        runTest.visitMethodInsn(Opcodes.INVOKESPECIAL, "it", "<init>", "(ILjava/lang/String;)V",
                false);
        runTest.visitVarInsn(Opcodes.ASTORE, 0);
        runTest.visitVarInsn(Opcodes.ALOAD, 0);
        runTest.visitMethodInsn(Opcodes.INVOKESTATIC, "Caller", "next", "()I", false);
        runTest.visitMethodInsn(Opcodes.INVOKESTATIC, "Caller", "next", "()I", false);
        runTest.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "it", "f", "(II)I", false);
        runTest.visitVarInsn(Opcodes.ISTORE, 1);
        runTest.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        runTest.visitInsn(Opcodes.DUP);
        runTest.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V",
                false);
        runTest.visitVarInsn(Opcodes.ALOAD, 0);
        runTest.visitFieldInsn(Opcodes.GETFIELD, "it", "label", "Ljava/lang/String;");
        runTest.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        runTest.visitLdcInsn(":");
        runTest.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        runTest.visitVarInsn(Opcodes.ALOAD, 0);
        runTest.visitFieldInsn(Opcodes.GETFIELD, "it", "count", "I");
        runTest.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(I)Ljava/lang/StringBuilder;", false);
        runTest.visitLdcInsn(":");
        runTest.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        runTest.visitVarInsn(Opcodes.ILOAD, 1);
        runTest.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(I)Ljava/lang/StringBuilder;", false);
        runTest.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
                "()Ljava/lang/String;", false);
        runTest.visitInsn(Opcodes.ARETURN);
        runTest.visitMaxs(0, 0);
        runTest.visitEnd();
        callerCw.visitEnd();

        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(itemCw.toByteArray());
        lib.putBytes(callerCw.toByteArray());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        MappingSet mappings = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("it", "ItemEntry", "test", "Item entry.")
                .putMethod(new MappingSet.MethodMapping("it", "<init>", "(ILjava/lang/String;)V",
                        "<init>", "", Map.of(0, "quantity", 1, "itemName"), List.of(1, 0), "test",
                        "Creates an item entry."))
                .putMethod(new MappingSet.MethodMapping("it", "f", "(II)I", "combine", "",
                        Map.of(0, "tens", 1, "ones"), List.of(1, 0), "test",
                        "Combines swapped digits."))
                .putMethod(new MappingSet.MethodMapping("it", "p", "(II)I", "addPartial", "",
                        Map.of(1, "right"), List.of(), "test", "Adds with partial arg naming."))
                .build();

        String yaml = mappings.toYaml();
        MappingSet roundTripped = MappingSet.parseYaml(yaml, BytecodeModel.LIB_CLIENT);
        assertEquals(List.of(1, 0),
                roundTripped.findMethod("it", "<init>", "(ILjava/lang/String;)V").orElseThrow()
                        .parameterOrder());

        new MappingRemapperTransformer(roundTripped).transform(model, TransformContext.defaults());
        assertTrue(new TransformerLab().validateModel(model).isValid());

        Path srcDir = tempDir.resolve("src");
        Path classesDir = tempDir.resolve("classes");
        new VineflowerDecompiler(null).decompile(model, BytecodeModel.LIB_CLIENT, srcDir,
                DecompileOptions.defaults());
        String itemSrc = Files.readString(srcDir.resolve("ItemEntry.java"), StandardCharsets.UTF_8);
        assertTrue(itemSrc.contains("public ItemEntry(String itemName, int quantity)"),
                () -> "Unexpected ItemEntry source:\n" + itemSrc);
        assertTrue(itemSrc.contains("public int combine(int ones, int tens)"),
                () -> "Unexpected ItemEntry source:\n" + itemSrc);
        assertTrue(itemSrc.contains("public int addPartial(int var1, int right)"),
                () -> "Unexpected ItemEntry partial arg source:\n" + itemSrc);
        assertTrue(new org.open592.pipeline.decompile.SourceCompiler(null)
                .compileDirectory(srcDir, classesDir, List.of()).success());

        Map<String, byte[]> compiled = Map.of("ItemEntry",
                lib.require("ItemEntry").toBytecode(model.classPath()), "Caller",
                lib.require("Caller").toBytecode(model.classPath()));
        Class<?> callerClass = new InMemoryClassLoader(compiled).loadClass("Caller");
        assertEquals("sword:42:12", callerClass.getMethod("runOrdered").invoke(null));
    }

    /**
     * Verifies {@link MappingRemapperTransformer} preserves multi-dimensional array descriptors
     * ({@code [[L...;}) when relocating static fields via {@code move_to}.
     */
    @Test
    public void relocatesMultiDimensionalArrayStaticFieldPreservingDimensions() {
        ClassWriter widgetCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        widgetCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "wg", null, "java/lang/Object", null);
        widgetCw.visitEnd();

        ClassWriter holderCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        holderCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "hd", null, "java/lang/Object", null);
        holderCw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "v", "[[Lwg;", null, null)
                .visitEnd();
        MethodVisitor reader = holderCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "get",
                "()[[Lwg;", null, null);
        reader.visitCode();
        reader.visitFieldInsn(Opcodes.GETSTATIC, "hd", "v", "[[Lwg;");
        reader.visitInsn(Opcodes.ARETURN);
        reader.visitMaxs(0, 0);
        reader.visitEnd();
        holderCw.visitEnd();

        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(widgetCw.toByteArray());
        lib.putBytes(holderCw.toByteArray());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        MappingSet mappings = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("wg", "Widget", "test", "Widget component.")
                .putField(new MappingSet.FieldMapping("hd", "v", "[[Lwg;", "widgets", "Widget",
                        "test", "Loaded 2D widget table."))
                .build();

        new MappingRemapperTransformer(mappings).transform(model, TransformContext.defaults());
        assertTrue(new TransformerLab().validateModel(model).isValid());
        assertTrue(lib.require("Widget").classNode().fields.stream()
                .anyMatch(f -> "widgets".equals(f.name) && "[[LWidget;".equals(f.desc)));
        assertTrue(lib.require("hd").classNode().fields.stream()
                .noneMatch(f -> "widgets".equals(f.name)));
    }

    /**
     * Verifies {@link MappingRemapperTransformer} extracts and relocates {@code MULTIANEWARRAY}
     * {@code <clinit>} initializers when moving 2D primitive arrays via {@code move_to}.
     */
    @Test
    public void relocatesMultiANewArrayStaticFieldInitializer() throws Exception {
        ClassWriter holderCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        holderCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "hd", null, "java/lang/Object", null);
        holderCw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "d", "[[I", null, null)
                .visitEnd();
        MethodVisitor clinit = holderCw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null,
                null);
        clinit.visitCode();
        clinit.visitIntInsn(Opcodes.BIPUSH, 8);
        clinit.visitIntInsn(Opcodes.BIPUSH, 12);
        clinit.visitMultiANewArrayInsn("[[I", 2);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, "hd", "d", "[[I");
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();

        MethodVisitor reader = holderCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "dims",
                "()I", null, null);
        reader.visitCode();
        reader.visitFieldInsn(Opcodes.GETSTATIC, "hd", "d", "[[I");
        reader.visitInsn(Opcodes.DUP);
        reader.visitInsn(Opcodes.ARRAYLENGTH);
        reader.visitInsn(Opcodes.SWAP);
        reader.visitInsn(Opcodes.ICONST_0);
        reader.visitInsn(Opcodes.AALOAD);
        reader.visitInsn(Opcodes.ARRAYLENGTH);
        reader.visitInsn(Opcodes.IMUL);
        reader.visitInsn(Opcodes.IRETURN);
        reader.visitMaxs(0, 0);
        reader.visitEnd();
        holderCw.visitEnd();

        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(holderCw.toByteArray());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        MappingSet mappings = MappingSet
                .builder(BytecodeModel.LIB_CLIENT).putField(new MappingSet.FieldMapping("hd", "d",
                        "[[I", "distMap", "RouteFinding", "test", "Relocated 2D BFS grid."))
                .build();

        new MappingRemapperTransformer(mappings).transform(model, TransformContext.defaults());
        assertTrue(new TransformerLab().validateModel(model).isValid());
        assertTrue(lib.require("RouteFinding").classNode().fields.stream()
                .anyMatch(f -> "distMap".equals(f.name) && "[[I".equals(f.desc)));

        Map<String, byte[]> compiled = Map.of("RouteFinding",
                lib.require("RouteFinding").toBytecode(model.classPath()), "hd",
                lib.require("hd").toBytecode(model.classPath()));
        Class<?> holderClass = new InMemoryClassLoader(compiled).loadClass("hd");
        assertEquals(96, holderClass.getMethod("dims").invoke(null));
    }

    /**
     * Verifies {@link MappingRemapperTransformer} rejects duplicate parameter names and invalid
     * {@code param_order} permutations.
     */
    @Test
    public void rejectsDuplicateParameterNamesAndInvalidParamOrder() {
        Library lib = new Library(BytecodeModel.LIB_CLIENT);
        lib.putBytes(synthesizeBaseClass());
        BytecodeModel model = BytecodeModel.fromLibrary(lib);

        MappingSet invalidOrder = MappingSet
                .builder(BytecodeModel.LIB_CLIENT).putMethod(new MappingSet.MethodMapping("aa", "m",
                        "(I)I", "compute", "", Map.of(0, "delta"), List.of(0, 1), "bad", ""))
                .build();
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(invalidOrder).transform(model.copy(),
                        TransformContext.defaults()));

        ClassWriter twoArgCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        twoArgCw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "Pair", null, "java/lang/Object", null);
        MethodVisitor pairMethod = twoArgCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "sum", "(II)I", null, null);
        pairMethod.visitCode();
        pairMethod.visitVarInsn(Opcodes.ILOAD, 0);
        pairMethod.visitVarInsn(Opcodes.ILOAD, 1);
        pairMethod.visitInsn(Opcodes.IADD);
        pairMethod.visitInsn(Opcodes.IRETURN);
        pairMethod.visitMaxs(0, 0);
        pairMethod.visitEnd();
        twoArgCw.visitEnd();

        Library pairLib = new Library(BytecodeModel.LIB_CLIENT);
        pairLib.putBytes(twoArgCw.toByteArray());
        BytecodeModel pairModel = BytecodeModel.fromLibrary(pairLib);

        MappingSet duplicateArgs = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putMethod(new MappingSet.MethodMapping("Pair", "sum", "(II)I", "sum", "",
                        Map.of(0, "same", 1, "same"), List.of(), "bad", ""))
                .build();
        assertThrows(MappingValidationException.class,
                () -> new MappingRemapperTransformer(duplicateArgs).transform(pairModel,
                        TransformContext.defaults()));
    }

    private static byte[] synthesizeBaseClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "aa", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PUBLIC, "f", "I", null, null).visitEnd();

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitIntInsn(Opcodes.BIPUSH, 10);
        init.visitFieldInsn(Opcodes.PUTFIELD, "aa", "f", "I");
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, "m", "(I)I", null, null);
        m.visitCode();
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitFieldInsn(Opcodes.GETFIELD, "aa", "f", "I");
        m.visitVarInsn(Opcodes.ILOAD, 1);
        m.visitInsn(Opcodes.IADD);
        m.visitInsn(Opcodes.IRETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] synthesizeSubClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "bb", null, "aa", null);

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "aa", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, "m", "(I)I", null, null);
        m.visitCode();
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitVarInsn(Opcodes.ILOAD, 1);
        m.visitMethodInsn(Opcodes.INVOKESPECIAL, "aa", "m", "(I)I", false);
        m.visitInsn(Opcodes.IRETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        MethodVisitor inv = cw.visitMethod(Opcodes.ACC_PUBLIC, "invokeSelf", "(I)I", null, null);
        inv.visitCode();
        inv.visitVarInsn(Opcodes.ALOAD, 0);
        inv.visitVarInsn(Opcodes.ILOAD, 1);
        inv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "aa", "m", "(I)I", false);
        inv.visitInsn(Opcodes.IRETURN);
        inv.visitMaxs(0, 0);
        inv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static BytecodeModel synthesizeNativeProtectedModel() {
        Library lib = new Library(BytecodeModel.LIB_CLIENT);

        ClassWriter ya = new ClassWriter(0);
        ya.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "ya", null,
                "java/lang/Object", null);
        ya.visitEnd();
        lib.putBytes(ya.toByteArray());

        ClassWriter qa = new ClassWriter(0);
        qa.visit(Opcodes.V1_4, Opcodes.ACC_FINAL, "qa", null, "ya", null);
        qa.visitField(0, "nativeid", "J", null, null).visitEnd();
        qa.visitMethod(Opcodes.ACC_FINAL | Opcodes.ACC_NATIVE, "O", "(Lya;II)V", null, null)
                .visitEnd();
        emitDummyMethod(qa, "R", "(S)Z", Opcodes.ICONST_0, Opcodes.IRETURN);
        emitDummyMethod(qa, "sa", "(S)Z", Opcodes.ICONST_0, Opcodes.IRETURN);
        emitDummyMethod(qa, "ha", "()V", -1, Opcodes.RETURN);
        emitDummyMethod(qa, "SA", "()Ljava/lang/Object;", Opcodes.ACONST_NULL, Opcodes.ARETURN);
        qa.visitEnd();
        lib.putBytes(qa.toByteArray());

        for (String name : new String[]{"client", "rd", "iv", "et"}) {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
            cw.visitEnd();
            lib.putBytes(cw.toByteArray());
        }

        return BytecodeModel.fromLibrary(lib);
    }

    private static void emitDummyMethod(ClassWriter cw, String name, String desc, int valueOp,
            int returnOp) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE, name, desc, null, null);
        mv.visitCode();
        if (valueOp >= 0) {
            mv.visitInsn(valueOp);
        }
        mv.visitInsn(returnOp);
        mv.visitMaxs(1, 2);
        mv.visitEnd();
    }

    private static final class InMemoryClassLoader extends ClassLoader {

        private final Map<String, byte[]> classes;

        private InMemoryClassLoader(Map<String, byte[]> classes) {
            super(MappingEngineTest.class.getClassLoader());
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
