package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.open592.pipeline.decompile.CompileResult;
import org.open592.pipeline.decompile.SourceCompiler;
import org.open592.pipeline.stage0.ContainerReader;

/** Unit tests for {@link SourceCompiler}. */
public final class SourceCompilerTest {

    /**
     * Compiles a generated Java 27 CompatApplet source and packages a deterministic JAR.
     *
     * @param tempDir temporary test directory
     * @throws Exception if compilation or JAR inspection fails
     */
    @Test
    public void compilesJava27SourcesAgainstRuntimeModulesAndPackagesJar(@TempDir Path tempDir)
            throws Exception {
        Path sourcesDir = Files.createDirectories(tempDir.resolve("src"));
        Path classesDir = tempDir.resolve("classes");
        Path jarPath = tempDir.resolve("sample.jar");

        String source = """
                import org.open592.runtime.applet.CompatApplet;
                import org.open592.runtime.platform.HostPlatform;

                public final class SampleClient extends CompatApplet {
                    public boolean isModern() {
                        return HostPlatform.isModernJavaVersion("27.0.1.1");
                    }
                }
                """;
        Files.writeString(sourcesDir.resolve("SampleClient.java"), source, StandardCharsets.UTF_8);

        SourceCompiler compiler = new SourceCompiler(null);
        CompileResult result = compiler.compileDirectory(sourcesDir, classesDir, List.of());
        assertTrue(result.success(), () -> "Diagnostics: " + result.diagnostics());
        assertEquals(1, result.sourceFileCount());
        assertEquals(0, result.errorCount());

        compiler.packageClassesJar(classesDir, jarPath, null);
        assertEquals(1, new ContainerReader(null).readJarClasses(jarPath).size());
    }
}
