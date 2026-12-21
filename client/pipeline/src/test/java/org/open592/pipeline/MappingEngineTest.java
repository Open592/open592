package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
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
                .putMethod(new MappingSet.MethodMapping("iv", "a", "(I)I", "g1", Map.of(0, "guard"),
                        "nxt:jagex3/Packet", "Reads an unsigned byte."))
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
