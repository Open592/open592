package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.JsrInlinerTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;
import org.open592.pipeline.transform.TransformerLab;

/** Unit tests for {@link JsrInlinerTransformer}. */
public final class JsrInlinerTransformerTest {

    /** Inlines a Java 1.1 JSR/RET subroutine and verifies bytecode validity and runtime result. */
    @Test
    public void inlinesJsrRetSubroutinesAndPreservesBehavior() throws Exception {
        byte[] legacyJsrClass = synthesizeJsrClass();
        Library library = new Library("client");
        ClassEntry entry = library.putBytes(legacyJsrClass);
        assertTrue(JsrInlinerTransformer.containsJsrOrRet(entry.classNode()));

        BytecodeModel model = BytecodeModel.fromLibrary(library);
        TransformResult result = new JsrInlinerTransformer().transform(model,
                TransformContext.defaults());
        assertEquals(1, result.classesModified());
        assertEquals(1, result.sitesPatched());
        assertFalse(JsrInlinerTransformer.containsJsrOrRet(entry.classNode()));

        byte[] inlinedBytes = entry.toBytecode(model.classPath());
        TransformerLab.ValidationReport validation = new TransformerLab()
                .validateBytecode(inlinedBytes);
        assertTrue(validation.isValid(), () -> "Validation errors: " + validation.errors());

        Class<?> loaded = new InMemoryLoader("SyntheticJsrSample", inlinedBytes)
                .loadClass("SyntheticJsrSample");
        Object value = loaded.getMethod("compute", int.class).invoke(null, 20);
        assertEquals(42, value);
    }

    private static byte[] synthesizeJsrClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_1, Opcodes.ACC_PUBLIC, "SyntheticJsrSample", null, "java/lang/Object",
                null);

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "compute",
                "(I)I", null, null);
        mv.visitCode();
        Label subroutine = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitJumpInsn(Opcodes.JSR, subroutine);
        mv.visitJumpInsn(Opcodes.JSR, subroutine);
        mv.visitInsn(Opcodes.IRETURN);

        mv.visitLabel(subroutine);
        mv.visitVarInsn(Opcodes.ASTORE, 1);
        mv.visitIntInsn(Opcodes.BIPUSH, 11);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.RET, 1);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static final class InMemoryLoader extends ClassLoader {

        private final String className;
        private final byte[] bytes;

        private InMemoryLoader(String className, byte[] bytes) {
            super(JsrInlinerTransformerTest.class.getClassLoader());
            this.className = className;
            this.bytes = bytes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (this.className.equals(name)) {
                return defineClass(name, this.bytes, 0, this.bytes.length);
            }
            return super.findClass(name);
        }
    }
}
