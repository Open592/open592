package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;

/** Unit tests for {@link NativeAbiGuard}. */
public final class NativeAbiGuardTest {

    /** Verifies NativeAbiGuard protects native methods, qa callbacks, and nativeid/peer fields. */
    @Test
    public void detectsRenamedNativesMissingCallbacksAndRemovedHandleFields() {
        BytecodeModel model = buildSyntheticAbiModel();
        NativeAbiGuard guard = new NativeAbiGuard();
        NativeAbiGuard.Snapshot baseline = guard.capture(model);

        assertTrue(guard.verify(model, baseline).isEmpty());
        assertTrue(guard.isProtectedClass(BytecodeModel.LIB_CLIENT, "jaggl/OpenGL"));
        assertTrue(guard.isProtectedClass(BytecodeModel.LIB_CLIENT, "qa"));
        assertTrue(guard.isProtectedClass(BytecodeModel.LIB_CLIENT, "jaggl/memory/NativeBuffer"));
        assertTrue(guard.isProtectedClass(BytecodeModel.LIB_APPLETVIEWER,
                "nativeadvert/browsercontrol"));
        assertTrue(guard.isProtectedField(BytecodeModel.LIB_CLIENT, "qa", "nativeid", "J"));
        assertTrue(guard.isProtectedField(BytecodeModel.LIB_CLIENT, "jaggl/OpenGL", "peer", "J"));
        assertTrue(guard.isProtectedMethod(BytecodeModel.LIB_CLIENT, "qa", "SA",
                "()Ljava/lang/Object;", Opcodes.ACC_PRIVATE));

        BytecodeModel mutatedNative = model.copy();
        mutatedNative.requireLibrary(BytecodeModel.LIB_CLIENT).require("jaggl/OpenGL")
                .classNode().methods.getFirst().name = "renamedGlFlush";
        NativeAbiGuard.ViolationException nativeError = assertThrows(
                NativeAbiGuard.ViolationException.class,
                () -> guard.verifyOrThrow(mutatedNative, baseline));
        assertFalse(nativeError.violations().isEmpty());

        BytecodeModel mutatedCallback = model.copy();
        mutatedCallback.requireLibrary(BytecodeModel.LIB_CLIENT).require("qa").classNode().methods
                .removeIf(method -> "SA".equals(method.name));
        assertThrows(NativeAbiGuard.ViolationException.class,
                () -> guard.verifyOrThrow(mutatedCallback, baseline));

        BytecodeModel mutatedField = model.copy();
        mutatedField.requireLibrary(BytecodeModel.LIB_CLIENT).require("qa").classNode().fields
                .removeIf(field -> "nativeid".equals(field.name));
        assertThrows(NativeAbiGuard.ViolationException.class,
                () -> guard.verifyOrThrow(mutatedField, baseline));

        BytecodeModel mutatedViewer = model.copy();
        mutatedViewer.requireLibrary(BytecodeModel.LIB_APPLETVIEWER)
                .require("nativeadvert/browsercontrol").classNode().methods
                .removeIf(method -> "destroy0".equals(method.name));
        assertThrows(NativeAbiGuard.ViolationException.class,
                () -> guard.verifyOrThrow(mutatedViewer, baseline));
    }

    private static BytecodeModel buildSyntheticAbiModel() {
        BytecodeModel model = BytecodeModel.empty();
        Library client = new Library(BytecodeModel.LIB_CLIENT);
        client.putBytes(synthesizeOpenGl());
        client.putBytes(synthesizeQa());
        model.addLibrary(client);

        Library viewer = new Library(BytecodeModel.LIB_APPLETVIEWER);
        viewer.putBytes(synthesizeBrowserControl());
        model.addLibrary(viewer);
        return model;
    }

    private static byte[] synthesizeOpenGl() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "jaggl/OpenGL", null, "java/lang/Object", null);
        cw.visitField(0, "peer", "J", null, null).visitEnd();
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "glFlush",
                "()V", null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] synthesizeQa() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_FINAL, "qa", null, "java/lang/Object", null);
        cw.visitField(0, "nativeid", "J", null, null).visitEnd();
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_NATIVE, "EA", "()V",
                null, null).visitEnd();

        var r = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "R", "(S)Z", null, null);
        r.visitCode();
        r.visitInsn(Opcodes.ICONST_0);
        r.visitInsn(Opcodes.IRETURN);
        r.visitMaxs(1, 2);
        r.visitEnd();

        var sa = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "sa", "(S)Z", null, null);
        sa.visitCode();
        sa.visitInsn(Opcodes.ICONST_0);
        sa.visitInsn(Opcodes.IRETURN);
        sa.visitMaxs(1, 2);
        sa.visitEnd();

        var ha = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "ha", "()V", null, null);
        ha.visitCode();
        ha.visitInsn(Opcodes.RETURN);
        ha.visitMaxs(0, 1);
        ha.visitEnd();

        var bigSa = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "SA",
                "()Ljava/lang/Object;", null, null);
        bigSa.visitCode();
        bigSa.visitInsn(Opcodes.ACONST_NULL);
        bigSa.visitInsn(Opcodes.ARETURN);
        bigSa.visitMaxs(1, 1);
        bigSa.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] synthesizeBrowserControl() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "nativeadvert/browsercontrol", null,
                "java/lang/Object", null);
        cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE,
                "browsercontrol0", "(Ljava/awt/Canvas;Ljava/lang/String;)Z", null, null).visitEnd();
        cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "navigate0",
                "(Ljava/lang/String;)V", null, null).visitEnd();
        cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "resize0",
                "(II)V", null, null).visitEnd();
        cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "destroy0",
                "()V", null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
