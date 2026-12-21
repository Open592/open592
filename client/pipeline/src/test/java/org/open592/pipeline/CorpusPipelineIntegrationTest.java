package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.open592.pipeline.decompile.DecompileOptions;
import org.open592.pipeline.decompile.DecompileResult;
import org.open592.pipeline.decompile.VineflowerDecompiler;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.pipeline.stage0.ContainerReader;
import org.open592.pipeline.stage0.InputManifest;
import org.open592.pipeline.stage0.VerifiedCorpus;
import org.open592.pipeline.transform.ClassSlice;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformPipeline;
import org.open592.pipeline.transform.TransformerLab;
import org.open592.runtime.applet.CompatApplet;
import org.open592.runtime.logging.ConsoleLogMode;
import org.open592.runtime.logging.LogConfig;
import org.open592.runtime.logging.LogContext;
import org.open592.runtime.logging.LogLevel;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.logging.MemorySink;
import org.open592.runtime.pack200.Pack200Archive;
import org.open592.runtime.platform.ClientLaunchConfig;

/**
 * End-to-end integration test gated on the local immutable {@code open592-nonfree} corpus,
 * verifying Stage 0 SHA-256 allowlists, Stage 1–2 multi-component isolation and JNI ABI baselines,
 * Stage 3 transforms + ASM validation + determinism, and Stage 4 Vineflower 1.12.0 decompilation on
 * a real revision 592 class slice.
 */
public final class CorpusPipelineIntegrationTest {

    /**
     * Runs Stage 0 verification, Stage 1–3 transforms, CheckClassAdapter validation, determinism,
     * and Vineflower 1.12.0 decompilation on the real revision 592 corpus when present.
     *
     * @param tempDir temporary output directory managed by JUnit
     * @throws Exception if any stage fails unexpectedly
     */
    @Test
    public void verifiesTransformsValidatesAndDecompilesReal592Slice(@TempDir Path tempDir)
            throws Exception {
        Optional<Path> nonfreeOpt = locateNonfreeCorpus();
        Assumptions.assumeTrue(nonfreeOpt.isPresent(),
                "Skipping corpus integration test: open592-nonfree not found.");
        Path nonfreeRoot = nonfreeOpt.get();

        MemorySink sink = new MemorySink();
        Logger logger = new Logger(
                new LogConfig("client-pipeline", LogLevel.INFO, Map.of(), null,
                        LogConfig.DEFAULT_MAX_BYTES, 0, ConsoleLogMode.OFF),
                "pipeline", List.of(sink), LogContext.EMPTY, 1L, "test-host");

        InputManifest manifest = InputManifest.loadStandardCorpus(nonfreeRoot);
        assertEquals(46, manifest.size());

        VerifiedCorpus corpus = manifest.verify(nonfreeRoot, logger);
        assertEquals(46, corpus.size());

        ContainerReader reader = new ContainerReader(logger);
        BytecodeModel fullModel = BytecodeModel.loadFromCorpus(corpus, reader,
                Pack200Archive::unpackStrippedGzip, logger);
        assertEquals(537, fullModel.requireLibrary(BytecodeModel.LIB_CLIENT).size());
        assertEquals(15, fullModel.requireLibrary(BytecodeModel.LIB_LOADER).size());
        assertEquals(5, fullModel.requireLibrary(BytecodeModel.LIB_SIGNLINK).size());
        assertEquals(1, fullModel.requireLibrary(BytecodeModel.LIB_UNPACK).size());
        assertEquals(20, fullModel.requireLibrary(BytecodeModel.LIB_UNPACKCLASS).size());
        assertEquals(26, fullModel.requireLibrary(BytecodeModel.LIB_APPLETVIEWER).size());

        NativeAbiGuard abiGuard = new NativeAbiGuard();
        NativeAbiGuard.Snapshot baseline = abiGuard.capture(fullModel);
        assertEquals(NativeAbiGuard.EXPECTED_CLIENT_NATIVE_CLASS_COUNT,
                baseline.clientNativeClassCount());
        assertEquals(NativeAbiGuard.EXPECTED_CLIENT_NATIVE_METHOD_COUNT,
                baseline.clientNativeMethodCount());
        assertEquals(NativeAbiGuard.EXPECTED_VIEWER_NATIVE_METHOD_COUNT,
                baseline.viewerNativeMethodCount());

        TransformerLab lab = new TransformerLab();
        ClassSlice clientSlice = lab.extractSlice(fullModel, BytecodeModel.LIB_CLIENT,
                List.of("o", "hn", "fd", "et", "qa", "ed", "pn"));
        TransformContext context = new TransformContext(logger, ClientLaunchConfig.localDefault());
        TransformerLab.ExperimentReport experiment = lab.runExperiment(clientSlice,
                TransformPipeline.standard(), context);

        assertTrue(experiment.validationReport().isValid(),
                () -> "ASM validation errors: " + experiment.validationReport().errors());
        assertTrue(experiment.determinismReport().deterministic(),
                () -> "Divergent classes: " + experiment.determinismReport().divergentClasses());
        assertTrue(experiment.transformReport().totalSitesPatched() > 0);

        Path sourcesDir = tempDir.resolve("sources");
        VineflowerDecompiler decompiler = new VineflowerDecompiler(logger);
        DecompileResult decompileResult = decompiler.decompile(experiment.transformedModel(),
                BytecodeModel.LIB_CLIENT, sourcesDir, DecompileOptions.builder()
                        .includeClasses(Set.of("o", "hn", "fd", "et", "ed", "pn")).build());
        assertEquals(6, decompileResult.classesDecompiled());

        String oSource = Files.readString(sourcesDir.resolve("o.java"), StandardCharsets.UTF_8);
        assertTrue(oSource.contains("CompatApplet"));
        assertTrue(oSource.contains("HostPlatform.isModernJavaVersion"));
        assertTrue(oSource.contains("ClientLaunchConfig.isAllowedHost"));
        assertFalse(oSource.contains("java.applet.Applet"));

        String hnSource = Files.readString(sourcesDir.resolve("hn.java"), StandardCharsets.UTF_8);
        assertTrue(hnSource.contains("HostBrowserBridge.getWindow"));
        assertFalse(hnSource.contains("netscape.javascript.JSObject"));

        String fdSource = Files.readString(sourcesDir.resolve("fd.java"), StandardCharsets.UTF_8);
        assertTrue(fdSource.contains("NativeLibraryResolver.loadJaggl"));
        assertFalse(fdSource.contains("libjaggl.jnilib"));

        String etSource = Files.readString(sourcesDir.resolve("et.java"), StandardCharsets.UTF_8);
        assertTrue(etSource.contains("NativeLibraryResolver.loadSw3d"));
        assertFalse(etSource.contains("sw3d.dll"));

        String edSource = Files.readString(sourcesDir.resolve("ed.java"), StandardCharsets.UTF_8);
        assertTrue(edSource.contains(ClientLaunchConfig.DEFAULT_DEV_RSA_PUBLIC_EXPONENT));

        String pnSource = Files.readString(sourcesDir.resolve("pn.java"), StandardCharsets.UTF_8);
        assertTrue(pnSource.contains(ClientLaunchConfig.DEFAULT_DEV_RSA_MODULUS));

        PipelineRunner runner = new PipelineRunner(logger, Pack200Archive::unpackStrippedGzip);
        PipelineReport buildReport = runner.build(nonfreeRoot, tempDir.resolve("build-out"),
                ClientLaunchConfig.localDefault(), false, null);
        assertTrue(Files.isRegularFile(buildReport.clientJarPath()));
        assertTrue(Files.isRegularFile(buildReport.clientJarPath()
                .resolveSibling(PipelineRunner.TRANSFORMED_SIGNLINK_JAR)));
        assertTrue(buildReport.validationReport().isValid());

        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{buildReport.clientJarPath().toUri().toURL()},
                CorpusPipelineIntegrationTest.class.getClassLoader())) {
            Class<?> clientClass = Class.forName("client", false, loader);
            assertTrue(CompatApplet.class.isAssignableFrom(clientClass));
            Class<?> shellClass = Class.forName("o", false, loader);
            assertEquals(CompatApplet.class, shellClass.getSuperclass());
        }

        ClassSlice loaderSlice = lab.extractSlice(fullModel, BytecodeModel.LIB_LOADER,
                List.of("et", "g"));
        TransformerLab.ExperimentReport loaderExperiment = lab.runExperiment(loaderSlice,
                TransformPipeline.standard(), context);
        assertTrue(loaderExperiment.validationReport().isValid(),
                () -> "Loader validation errors: " + loaderExperiment.validationReport().errors());
        Path loaderSourcesDir = tempDir.resolve("loader-sources");
        decompiler.decompile(loaderExperiment.transformedModel(), BytecodeModel.LIB_LOADER,
                loaderSourcesDir,
                DecompileOptions.builder().includeClasses(Set.of("et", "g")).build());
        String loaderEtSource = Files.readString(loaderSourcesDir.resolve("et.java"),
                StandardCharsets.UTF_8);
        assertTrue(loaderEtSource.contains("NativeLibraryResolver.loadJagmisc"));
        assertTrue(loaderEtSource.contains("NativeLibraryResolver.unloadClientLibraries"));
        assertFalse(loaderEtSource.contains("nativeLibraries"));
        assertFalse(loaderEtSource.contains("jagmisc64.dll"));

        String loaderGSource = Files.readString(loaderSourcesDir.resolve("g.java"),
                StandardCharsets.UTF_8);
        assertFalse(loaderGSource.contains("Win32GraphicsDevice"));
    }

    private static Optional<Path> locateNonfreeCorpus() {
        String envPath = System.getenv("OPEN592_NONFREE_DIR");
        if (envPath != null && !envPath.isBlank()) {
            Path envCandidate = Path.of(envPath).toAbsolutePath().normalize();
            if (isCorpusRoot(envCandidate)) {
                return Optional.of(envCandidate);
            }
        }
        List<Path> relativeCandidates = List.of(Path.of("../../../open592-nonfree"),
                Path.of("../../open592-nonfree"), Path.of("../open592-nonfree"));
        for (Path candidate : relativeCandidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (isCorpusRoot(normalized)) {
                return Optional.of(normalized);
            }
        }
        return Optional.empty();
    }

    private static boolean isCorpusRoot(Path dir) {
        return Files.isRegularFile(dir.resolve(InputManifest.CLIENT_FILES_MANIFEST))
                && Files.isRegularFile(dir.resolve(InputManifest.JAGEX_LAUNCHER_MANIFEST));
    }
}
