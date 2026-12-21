package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.RsaKeyPatchTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformResult;
import org.open592.runtime.platform.ClientLaunchConfig;

/** Unit tests verifying {@link RsaKeyPatchTransformer} against synthetic 592 RSA initializers. */
public final class RsaKeyPatchTransformerTest {

    /**
     * Verifies both the exponent and modulus {@code BigInteger} literals are patched to the
     * configured server keypair and left untouched when {@code preserveOriginalRsaKey()} is active.
     */
    @Test
    public void patchesRsaConstantsWhenConfigured() {
        Library library = new Library(BytecodeModel.LIB_CLIENT);
        library.putBytes(
                buildStaticBigIntegerClass("ed", "L", RsaKeyPatchTransformer.ORIGINAL_EXPONENT));
        library.putBytes(
                buildStaticBigIntegerClass("pn", "g", RsaKeyPatchTransformer.ORIGINAL_MODULUS));
        BytecodeModel model = BytecodeModel.fromLibrary(library);

        RsaKeyPatchTransformer transformer = new RsaKeyPatchTransformer();
        TransformResult result = transformer.transform(model,
                new TransformContext(null, ClientLaunchConfig.localDefault()));

        assertEquals(2, result.sitesPatched());
        assertEquals(2, result.classesModified());
        assertTrue(result.modifiedClasses().contains("client!ed"));
        assertTrue(result.modifiedClasses().contains("client!pn"));

        Library preservedLibrary = new Library(BytecodeModel.LIB_CLIENT);
        preservedLibrary.putBytes(
                buildStaticBigIntegerClass("ed", "L", RsaKeyPatchTransformer.ORIGINAL_EXPONENT));
        BytecodeModel preservedModel = BytecodeModel.fromLibrary(preservedLibrary);
        TransformResult noOpResult = transformer.transform(preservedModel, new TransformContext(
                null, ClientLaunchConfig.builder().preserveOriginalRsaKey().build()));
        assertEquals(0, noOpResult.sitesPatched());
    }

    private static byte[] buildStaticBigIntegerClass(String className, String fieldName,
            String decimalLiteral) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V1_5, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, className, null,
                "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_STATIC, fieldName, "Ljava/math/BigInteger;", null, null)
                .visitEnd();

        MethodVisitor clinit = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null,
                null);
        clinit.visitCode();
        clinit.visitTypeInsn(Opcodes.NEW, "java/math/BigInteger");
        clinit.visitInsn(Opcodes.DUP);
        clinit.visitLdcInsn(decimalLiteral);
        clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/math/BigInteger", "<init>",
                "(Ljava/lang/String;)V", false);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, className, fieldName, "Ljava/math/BigInteger;");
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();

        writer.visitEnd();
        return writer.toByteArray();
    }
}
