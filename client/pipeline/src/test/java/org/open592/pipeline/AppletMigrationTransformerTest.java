package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.transform.AppletMigrationTransformer;
import org.open592.pipeline.transform.JsObjectMigrationTransformer;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformPipeline;
import org.open592.pipeline.transform.TransformerLab;
import org.open592.runtime.applet.CompatApplet;
import org.open592.runtime.applet.DesktopAppletHost;
import org.open592.runtime.logging.ConsoleLogMode;
import org.open592.runtime.logging.LogConfig;
import org.open592.runtime.logging.LogContext;
import org.open592.runtime.logging.LogLevel;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.logging.MemorySink;
import org.open592.runtime.platform.HostBrowserBridge;

/**
 * Verifies synthetic legacy {@code java/applet/Applet} and {@code netscape/javascript/JSObject}
 * classes migrate cleanly to {@link CompatApplet} and {@link HostBrowserBridge} and load/execute
 * directly on JDK 27.
 */
public final class AppletMigrationTransformerTest {

    /** Migrates a synthetic Applet + JSObject class and executes it on JDK 27. */
    @Test
    public void migratesLegacyAppletAndJsObjectToLoadableJdk27Class() throws Exception {
        byte[] syntheticBytes = synthesizeLegacyAppletClass();
        Library library = new Library("client");
        library.putBytes(syntheticBytes);
        BytecodeModel model = BytecodeModel.fromLibrary(library);

        TransformPipeline pipeline = new TransformPipeline(
                List.of(new AppletMigrationTransformer(), new JsObjectMigrationTransformer()),
                new org.open592.pipeline.model.NativeAbiGuard());
        TransformPipeline.Report report = pipeline.run(model, TransformContext.defaults());
        assertTrue(report.totalSitesPatched() > 0);

        TransformerLab lab = new TransformerLab();
        TransformerLab.ValidationReport validation = lab.validateModel(model);
        assertTrue(validation.isValid(), () -> "Validation errors: " + validation.errors());

        byte[] migratedBytes = library.require("SyntheticLegacyApplet")
                .toBytecode(model.classPath());
        SingleClassLoader loader = new SingleClassLoader("SyntheticLegacyApplet", migratedBytes);
        Class<?> migratedClass = loader.loadClass("SyntheticLegacyApplet");
        assertEquals(CompatApplet.class, migratedClass.getSuperclass());

        CompatApplet applet = (CompatApplet) migratedClass.getDeclaredConstructor().newInstance();
        List<String> openedDocs = new ArrayList<>();
        MemorySink sink = new MemorySink();
        Logger logger = new Logger(
                new LogConfig("client", LogLevel.INFO, Map.of(), null, LogConfig.DEFAULT_MAX_BYTES,
                        0, ConsoleLogMode.OFF),
                "test", List.of(sink), LogContext.EMPTY, 1L, "localhost");
        HostBrowserBridge bridge = new HostBrowserBridge(new HostBrowserBridge.Listener() {
        }, uri -> {
        }, logger);
        HostBrowserBridge.registerWindow(applet, bridge);

        try (DesktopAppletHost host = DesktopAppletHost.builder()
                .codeBase(URI.create("http://127.0.0.1:8000/"))
                .documentBase(URI.create("http://127.0.0.1:8000/"))
                .parameters(Map.of("worldid", "592"))
                .navigationHandler((url, target) -> openedDocs.add(target + ":" + url)).build()) {
            host.attach(applet);
            Object worldParam = migratedClass.getMethod("readWorldParam").invoke(applet);
            assertEquals("592", worldParam);

            migratedClass.getMethod("notifyMember").invoke(applet);
            assertTrue(bridge.isMember());

            migratedClass.getMethod("navigateSelf").invoke(applet);
            assertEquals(List.of("_self:http://127.0.0.1:8000/"), openedDocs);
            assertNotNull(applet.getAppletContext());
        } finally {
            HostBrowserBridge.unregisterWindow(applet);
        }
    }

    private static byte[] synthesizeLegacyAppletClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "SyntheticLegacyApplet", null,
                "java/applet/Applet", null);

        MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/applet/Applet", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        MethodVisitor readParam = cw.visitMethod(Opcodes.ACC_PUBLIC, "readWorldParam",
                "()Ljava/lang/String;", null, null);
        readParam.visitCode();
        readParam.visitVarInsn(Opcodes.ALOAD, 0);
        readParam.visitLdcInsn("worldid");
        readParam.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "SyntheticLegacyApplet", "getParameter",
                "(Ljava/lang/String;)Ljava/lang/String;", false);
        readParam.visitInsn(Opcodes.ARETURN);
        readParam.visitMaxs(0, 0);
        readParam.visitEnd();

        MethodVisitor notifyMember = cw.visitMethod(Opcodes.ACC_PUBLIC, "notifyMember", "()V", null,
                null);
        notifyMember.visitCode();
        notifyMember.visitVarInsn(Opcodes.ALOAD, 0);
        notifyMember.visitMethodInsn(Opcodes.INVOKESTATIC, "netscape/javascript/JSObject",
                "getWindow", "(Ljava/applet/Applet;)Lnetscape/javascript/JSObject;", false);
        notifyMember.visitLdcInsn("zap");
        notifyMember.visitInsn(Opcodes.ACONST_NULL);
        notifyMember.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "netscape/javascript/JSObject", "call",
                "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        notifyMember.visitInsn(Opcodes.POP);
        notifyMember.visitInsn(Opcodes.RETURN);
        notifyMember.visitMaxs(0, 0);
        notifyMember.visitEnd();

        MethodVisitor navigateSelf = cw.visitMethod(Opcodes.ACC_PUBLIC, "navigateSelf", "()V", null,
                null);
        navigateSelf.visitCode();
        navigateSelf.visitVarInsn(Opcodes.ALOAD, 0);
        navigateSelf.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "SyntheticLegacyApplet",
                "getAppletContext", "()Ljava/applet/AppletContext;", false);
        navigateSelf.visitVarInsn(Opcodes.ALOAD, 0);
        navigateSelf.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "SyntheticLegacyApplet",
                "getDocumentBase", "()Ljava/net/URL;", false);
        navigateSelf.visitLdcInsn("_self");
        navigateSelf.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/applet/AppletContext",
                "showDocument", "(Ljava/net/URL;Ljava/lang/String;)V", true);
        navigateSelf.visitInsn(Opcodes.RETURN);
        navigateSelf.visitMaxs(0, 0);
        navigateSelf.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static final class SingleClassLoader extends ClassLoader {

        private final String targetName;
        private final byte[] bytes;

        private SingleClassLoader(String targetName, byte[] bytes) {
            super(AppletMigrationTransformerTest.class.getClassLoader());
            this.targetName = targetName;
            this.bytes = bytes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (this.targetName.equals(name)) {
                return defineClass(name, this.bytes, 0, this.bytes.length);
            }
            return super.findClass(name);
        }
    }
}
