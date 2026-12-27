package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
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
import org.open592.pipeline.decompile.RecompileReport;
import org.open592.pipeline.decompile.VineflowerDecompiler;
import org.open592.pipeline.mapping.MappingRepository;
import org.open592.pipeline.mapping.MappingValidator;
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

    /**
     * Runs the complete Stage 3 ZKM deobfuscation, committed {@code client/mappings/} remapping and
     * {@code move_to} static member relocation, ASM validation, double-run determinism, Stage 4
     * Vineflower decompilation (537 corpus + synthesized {@code move_to} client classes and 7
     * SignLink classes), Stage 5 JavaParser AST post-processing + Javadoc injection, and Stage 6
     * JDK 27 recompilation against the real revision 592 corpus when present.
     *
     * @param tempDir temporary output directory managed by JUnit
     * @throws Exception if any stage fails unexpectedly
     */
    @Test
    public void deobfuscatesRemapsDecompilesAndRecompilesFull592ClientOnJdk27(@TempDir Path tempDir)
            throws Exception {
        Optional<Path> nonfreeOpt = locateNonfreeCorpus();
        Assumptions.assumeTrue(nonfreeOpt.isPresent(),
                "Skipping full 592 recompilation test: open592-nonfree not found.");
        Path nonfreeRoot = nonfreeOpt.get();

        Path mappingsDir = locateMappingsDir();
        MappingRepository mappings = MappingRepository.loadDirectory(mappingsDir);
        assertFalse(mappings.isEmpty());

        MemorySink sink = new MemorySink();
        Logger logger = new Logger(
                new LogConfig("client-pipeline", LogLevel.INFO, Map.of(), null,
                        LogConfig.DEFAULT_MAX_BYTES, 0, ConsoleLogMode.OFF),
                "pipeline", List.of(sink), LogContext.EMPTY, 1L, "test-host");

        PipelineRunner runner = new PipelineRunner(logger, Pack200Archive::unpackStrippedGzip);
        MappingValidator.Report mappingValidation = runner.validateMappings(nonfreeRoot, mappings);
        assertTrue(mappingValidation.isValid(),
                () -> "Mapping violations: " + mappingValidation.violations());

        VerifiedCorpus corpus = runner.verifyCorpus(nonfreeRoot);
        BytecodeModel fullModel = runner.loadModel(corpus);
        TransformerLab lab = new TransformerLab();
        TransformContext context = new TransformContext(logger, ClientLaunchConfig.localDefault());
        TransformerLab.DeterminismReport determinism = lab.verifyDeterminism(fullModel,
                TransformPipeline.deobfuscated(mappings), context);
        assertTrue(determinism.deterministic(),
                () -> "Non-deterministic classes: " + determinism.divergentClasses());

        RecompileReport recompiled = runner.recompile(nonfreeRoot, tempDir.resolve("recompiled"),
                ClientLaunchConfig.localDefault(), mappings);
        assertTrue(recompiled.bytecodeValidationReport().isValid());
        assertEquals(544, recompiled.clientDecompileResult().classesDecompiled());
        assertEquals(0, recompiled.clientDecompileResult().errorCount());
        assertEquals(7, recompiled.signLinkDecompileResult().classesDecompiled());
        assertEquals(0, recompiled.signLinkDecompileResult().errorCount());
        assertTrue(recompiled.clientAstReport().parseFailures().isEmpty());
        assertTrue(recompiled.signLinkAstReport().parseFailures().isEmpty());
        assertTrue(recompiled.clientAstReport().javadocsInjected() > 0);
        assertTrue(recompiled.clientCompileResult().success());
        assertEquals(0, recompiled.clientCompileResult().errorCount());
        assertTrue(recompiled.signLinkCompileResult().success());
        assertEquals(0, recompiled.signLinkCompileResult().errorCount());
        assertTrue(Files.isRegularFile(recompiled.clientRecompiledJar()));
        assertTrue(Files.isRegularFile(recompiled.signLinkRecompiledJar()));

        String packetSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/Packet.java"), StandardCharsets.UTF_8);
        assertFalse(packetSource.contains("new LocalizedText("));
        assertTrue(packetSource.contains("Packet(int capacity)"));
        assertTrue(packetSource.contains("Packet(byte[] data)"));
        assertTrue(packetSource.contains("final int g1()"));
        assertTrue(packetSource.contains("final void p1_alt1(int value)"));
        assertTrue(packetSource
                .contains("final void pArrayBuffer(byte[] src, int offset, int length)"));
        assertTrue(packetSource
                .contains("final void gArrayBuffer(byte[] dest, int offset, int length)"));
        assertTrue(
                packetSource.contains("final void tinyKeyDecrypt(int[] key, int start, int end)"));

        String localizedTextSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/LocalizedText.java"),
                StandardCharsets.UTF_8);
        assertTrue(localizedTextSource.contains("static final LocalizedText CANCEL ="));
        assertTrue(localizedTextSource.contains(
                "LocalizedText(String english, String german, String french, String portuguese)"));
        assertTrue(localizedTextSource.contains("final String get(int languageId)"));

        String playerInfoSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/PlayerInfo.java"),
                StandardCharsets.UTF_8);
        assertTrue(playerInfoSource.contains(
                "static final void decodePlayerInfo(IsaacPacket packet, int packetSize)"));
        assertTrue(playerInfoSource.contains("gpi1 pos:"));
        assertTrue(playerInfoSource.contains("PlayerEntity.playAnimation("));
        assertTrue(playerInfoSource.contains("player.setSpotAnim("));

        String seqTypeSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/SeqType.java"), StandardCharsets.UTF_8);
        assertTrue(seqTypeSource.contains("int[] frameDelays;"));
        assertTrue(seqTypeSource.contains("int[] frameIds;"));

        String spotAnimTypeSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/SpotAnimType.java"),
                StandardCharsets.UTF_8);
        assertTrue(spotAnimTypeSource.contains("int seqId;"));

        String pathingEntitySource = Files.readString(
                tempDir.resolve("recompiled/sources/client/PathingEntity.java"),
                StandardCharsets.UTF_8);
        assertTrue(pathingEntitySource.contains(
                "final void setSpotAnim(int rotation, int heightAndDelay, boolean secondarySlot, int spotAnimId)"));

        String varBitTypeListSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/VarBitTypeList.java"),
                StandardCharsets.UTF_8);
        assertTrue(varBitTypeListSource.contains("static VarBitTypeList instance;"));
        assertTrue(varBitTypeListSource.contains("fetchFile(groupId(id), fileId(id))"));

        String playerVarDomainSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/PlayerVarDomain.java"),
                StandardCharsets.UTF_8);
        assertTrue(
                playerVarDomainSource.contains("final class PlayerVarDomain implements VarDomain"));
        assertTrue(playerVarDomainSource.contains("static PlayerVarDomain instance;"));

        String chatMessageSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/ChatMessage.java"),
                StandardCharsets.UTF_8);
        assertTrue(chatMessageSource.contains("static final String[] messages = new String[100];"));
        assertTrue(chatMessageSource.contains("static final void addChatMessage("));

        String soundEffectSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/SoundEffect.java"),
                StandardCharsets.UTF_8);
        assertTrue(soundEffectSource
                .contains("static SoundEffect[] soundQueue = new SoundEffect[50];"));

        String collisionMapSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/CollisionMap.java"),
                StandardCharsets.UTF_8);
        assertTrue(collisionMapSource
                .contains("static final CollisionMap[] planes = new CollisionMap[4];"));
        assertTrue(collisionMapSource
                .contains("static final CollisionMap create(int width, int height)"));
        assertTrue(collisionMapSource.contains("final void addLoc("));
        assertTrue(collisionMapSource.contains("final void addWall("));

        String routeFindingSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/RouteFinding.java"),
                StandardCharsets.UTF_8);
        assertTrue(routeFindingSource.contains("static final int[][] dirMap = new int[128][128];"));
        assertTrue(
                routeFindingSource.contains("static final int[][] distMap = new int[128][128];"));
        assertTrue(routeFindingSource.contains("static final int findRoute("));
        assertTrue(routeFindingSource.contains("static final boolean routeFindSize1("));
        assertTrue(routeFindingSource.contains("static final boolean predictLocalRoute("));

        String clientConsoleSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/ClientConsole.java"),
                StandardCharsets.UTF_8);
        assertTrue(clientConsoleSource.contains("static boolean consoleOpen = false;"));
        assertTrue(clientConsoleSource.contains("static boolean displayFps = false;"));
        assertTrue(clientConsoleSource.contains("static final boolean isAllowed()"));
        assertTrue(clientConsoleSource.contains("static final void draw(ya toolkit)"));
        assertTrue(clientConsoleSource.contains("static final void print(String text)"));
        assertTrue(clientConsoleSource
                .contains("static final void executeCommand(String command, boolean fromShortcut"));
        assertTrue(clientConsoleSource.contains(
                "static final void sendTeleport(int plane, int localZMask, int worldZ, int worldX)"));

        String componentSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/Component.java"),
                StandardCharsets.UTF_8);
        assertTrue(componentSource.contains("int serverTriggers;"));

        String huffmanSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/Huffman.java"), StandardCharsets.UTF_8);
        assertTrue(huffmanSource.contains("Huffman(byte[] bitLengths)"));
        assertTrue(huffmanSource.contains(
                "final int compress(byte[] src, int srcOffset, int length, byte[] dest, int destOffset)"));
        assertTrue(huffmanSource.contains(
                "final int decompress(byte[] src, int srcOffset, byte[] dest, int destOffset, int length)"));

        String js5Source = Files.readString(tempDir.resolve("recompiled/sources/client/Js5.java"),
                StandardCharsets.UTF_8);
        assertTrue(js5Source.contains(
                "Js5(Js5ResourceProvider provider, boolean discardPacked, int discardUnpacked)"));
        assertTrue(js5Source.contains("final boolean isFileReady(int groupId, int fileId)"));
        assertTrue(js5Source.contains("final byte[] fetchFile(int groupId, int fileId)"));

        String clientProtSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/ClientProt.java"),
                StandardCharsets.UTF_8);
        assertTrue(clientProtSource.contains("ClientProt(int opcode, int size)"));
        assertTrue(clientProtSource.contains("static final ClientProt MOVE_GAMECLICK ="));
        assertTrue(clientProtSource.contains("static final ClientProt OPPLAYER1 ="));

        String serverProtSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/ServerProt.java"),
                StandardCharsets.UTF_8);
        assertTrue(serverProtSource.contains("static final ServerProt REBUILD_NORMAL ="));
        assertTrue(serverProtSource.contains("static final ServerProt[] values()"));

        String zoneProtSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/ZoneProt.java"), StandardCharsets.UTF_8);
        assertTrue(zoneProtSource.contains("static final ZoneProt SOUND_AREA"));
        assertTrue(zoneProtSource.contains("static final ZoneProt[] values()"));

        String loginProtSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/LoginProt.java"),
                StandardCharsets.UTF_8);
        assertTrue(loginProtSource.contains("static final LoginProt GAMELOGIN ="));
        assertTrue(loginProtSource.contains("static final LoginProt[] values()"));

        String qcCommandSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/QuickChatDynamicCommand.java"),
                StandardCharsets.UTF_8);
        assertTrue(qcCommandSource.contains("static final QuickChatDynamicCommand LISTDIALOG ="));
        assertTrue(qcCommandSource
                .contains("static final QuickChatDynamicCommand forId(int id, int startIndex)"));

        String triggerTypeSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/ClientTriggerType.java"),
                StandardCharsets.UTF_8);
        assertTrue(
                triggerTypeSource.contains("final class ClientTriggerType implements TriggerType"));
        assertTrue(
                triggerTypeSource.contains("static final ClientTriggerType OPWORLDMAPELEMENT1 ="));

        String privateChatModeSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/PrivateChatMode.java"),
                StandardCharsets.UTF_8);
        assertTrue(privateChatModeSource.contains("static final PrivateChatMode FRIENDS ="));
        assertTrue(privateChatModeSource.contains("static final PrivateChatMode[] values()"));

        String delayedStateSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/DelayedStateChange.java"),
                StandardCharsets.UTF_8);
        assertTrue(delayedStateSource.contains("DelayedStateChange(int type, int targetId)"));
        assertTrue(delayedStateSource
                .contains("static final void setMapFlag(int localX, int localZ)"));
        assertTrue(delayedStateSource.contains("static final void applyMapFlagPrediction()"));
        assertFalse(delayedStateSource.contains("new LoginProt("));

        String hintArrowSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/HintArrow.java"),
                StandardCharsets.UTF_8);
        assertTrue(hintArrowSource
                .contains("static final HintArrow[] hintArrows = new HintArrow[8];"));

        String modeGameSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/ModeGame.java"), StandardCharsets.UTF_8);
        assertFalse(modeGameSource.contains("gpi1"));
        assertTrue(modeGameSource.contains("static final ModeGame RUNESCAPE ="));

        String bufferedRafSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/BufferedRandomAccessFile.java"),
                StandardCharsets.UTF_8);
        assertFalse(bufferedRafSource.contains("~this."));
        assertTrue(bufferedRafSource.contains("this.writeBufferPos != -1L"));

        String clientOptionsSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/ClientOptions.java"),
                StandardCharsets.UTF_8);
        assertFalse(clientOptionsSource.contains("!super.P ? 0 : 1"));
        assertTrue(clientOptionsSource.contains("super.P ? 1 : 0"));

        String glEmissiveSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/GlEmissiveMaterial.java"),
                StandardCharsets.UTF_8);
        assertFalse(glEmissiveSource.contains("var10000"));
        assertTrue(glEmissiveSource.contains("return GlSprite.a(var4, var3, 0);"));

        assertTrue(soundEffectSource.contains("if (var1.delay < (var1.type == 2 ? -1500 : -10))"));

        assertFalse(delayedStateSource.contains("<< 0"));
        assertTrue(delayedStateSource
                .contains("1.0F - (100 - var1) * (100 - var1) * (100 - var1) / 1000000.0F"));
        assertTrue(delayedStateSource.contains("switch(var0)"));

        String basTypeSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/BasType.java"), StandardCharsets.UTF_8);
        assertTrue(basTypeSource.contains("switch(opcode)"));
        assertTrue(basTypeSource.contains("case 1 ->"));
        assertFalse(basTypeSource.contains("opcode != 4"));
        assertTrue(basTypeSource.contains("boolean hasShadow;"));

        String playerEntitySource = Files.readString(
                tempDir.resolve("recompiled/sources/client/PlayerEntity.java"),
                StandardCharsets.UTF_8);
        assertTrue(playerEntitySource.contains("static PlayerEntity localPlayer;"));
        assertTrue(playerEntitySource
                .contains("static final PlayerEntity[] players = new PlayerEntity[2048];"));
        assertTrue(playerEntitySource.contains("PlayerAppearance appearance;"));
        assertTrue(playerEntitySource.contains("final void decodeAppearance(Packet packet,"));

        String safeModeRasterizerSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/SafeModeRasterizer.java"),
                StandardCharsets.UTF_8);
        assertTrue(safeModeRasterizerSource.contains("boolean steppedGouraud = true;"));

        String pickingBoundsSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/PickingBounds.java"),
                StandardCharsets.UTF_8);
        assertTrue(
                pickingBoundsSource.contains("final boolean contains(int screenX, int screenY)"));

        String glWaterSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/GlShaderWaterMaterial.java"),
                StandardCharsets.UTF_8);
        assertTrue(glWaterSource.contains("switch(var0)"));
        assertTrue(glWaterSource.contains("case 0 ->"));
        assertFalse(glWaterSource.contains("var2 != 0"));

        String locTypeSource = Files.readString(
                tempDir.resolve("recompiled/sources/client/LocType.java"), StandardCharsets.UTF_8);
        assertTrue(locTypeSource.contains("if (opcode == 1 || opcode == 5)"));
        assertFalse(locTypeSource.contains("opcode != 1 && opcode != 5"));
        assertTrue(locTypeSource.contains("boolean breakRouteFinding = false;"));

        try (URLClassLoader signlinkLoader = new URLClassLoader(
                new URL[]{recompiled.signLinkRecompiledJar().toUri().toURL()},
                CorpusPipelineIntegrationTest.class.getClassLoader());
                URLClassLoader clientLoader = new URLClassLoader(
                        new URL[]{recompiled.clientRecompiledJar().toUri().toURL()},
                        CorpusPipelineIntegrationTest.class.getClassLoader())) {
            Class<?> recompiledSignLink = Class.forName("SignLink", false, signlinkLoader);
            assertTrue(Runnable.class.isAssignableFrom(recompiledSignLink));

            Class<?> recompiledClient = Class.forName("client", false, clientLoader);
            Class<?> recompiledShell = Class.forName("GameShell", false, clientLoader);
            assertTrue(CompatApplet.class.isAssignableFrom(recompiledClient));
            assertEquals(recompiledShell, recompiledClient.getSuperclass());
            assertEquals(CompatApplet.class, recompiledShell.getSuperclass());
            Class<?> clientSignLink = Class.forName("SignLink", false, clientLoader);
            assertEquals(void.class,
                    recompiledClient.getMethod("providesignlink", clientSignLink).getReturnType());
            assertEquals("Packet", Class.forName("Packet", false, clientLoader).getName());
            assertEquals("LocType", Class.forName("LocType", false, clientLoader).getName());
            assertEquals("OpenGLToolkit",
                    Class.forName("OpenGLToolkit", false, clientLoader).getName());
            assertEquals("PlayerInfo", Class.forName("PlayerInfo", false, clientLoader).getName());
            assertEquals("CollisionMap",
                    Class.forName("CollisionMap", false, clientLoader).getName());
            assertEquals("RouteFinding",
                    Class.forName("RouteFinding", false, clientLoader).getName());
            assertEquals("PlayerAppearance",
                    Class.forName("PlayerAppearance", false, clientLoader).getName());
            assertEquals("BasTypeList",
                    Class.forName("BasTypeList", false, clientLoader).getName());
            assertEquals("Entity", Class.forName("Entity", false, clientLoader).getName());
            assertEquals("PrimaryEntity",
                    Class.forName("PrimaryEntity", false, clientLoader).getName());
            assertEquals("EntityBounds",
                    Class.forName("EntityBounds", false, clientLoader).getName());
            assertEquals("ServerActiveProperties",
                    Class.forName("ServerActiveProperties", false, clientLoader).getName());
            assertEquals("Keyboard", Class.forName("Keyboard", false, clientLoader).getName());
            assertEquals("JavaKeyboard",
                    Class.forName("JavaKeyboard", false, clientLoader).getName());
            assertEquals("KeyRecord", Class.forName("KeyRecord", false, clientLoader).getName());
            assertEquals("JavaKeyRecord",
                    Class.forName("JavaKeyRecord", false, clientLoader).getName());
            assertEquals("ExternalPlayerInfo",
                    Class.forName("ExternalPlayerInfo", false, clientLoader).getName());
            assertEquals("MSIType", Class.forName("MSIType", false, clientLoader).getName());
            assertEquals("MSITypeList",
                    Class.forName("MSITypeList", false, clientLoader).getName());
            assertEquals("MapElementTypeList",
                    Class.forName("MapElementTypeList", false, clientLoader).getName());
            assertEquals("MiniMap", Class.forName("MiniMap", false, clientLoader).getName());
            Class<?> loginManagerClass = Class.forName("LoginManager", false, clientLoader);
            assertEquals("LoginManager", loginManagerClass.getName());
            assertEquals(void.class,
                    loginManagerClass.getDeclaredMethod("processWorldSuitability").getReturnType());
            Class<?> accountCreationClass = Class.forName("AccountCreationManager", false,
                    clientLoader);
            assertEquals("AccountCreationManager", accountCreationClass.getName());
            assertEquals(void.class,
                    accountCreationClass.getDeclaredMethod("process").getReturnType());
            Class<?> playerInfoClass = Class.forName("PlayerInfo", false, clientLoader);
            Class<?> isaacPacketClass = Class.forName("IsaacPacket", false, clientLoader);
            assertEquals(void.class, playerInfoClass
                    .getDeclaredMethod("decodeGpiLogin", isaacPacketClass).getReturnType());
            assertEquals(void.class, playerInfoClass
                    .getDeclaredMethod("decodePlayerMasks", isaacPacketClass).getReturnType());
            Field cancelField = Class.forName("LocalizedText", false, clientLoader)
                    .getDeclaredField("CANCEL");
            assertTrue(Modifier.isStatic(cancelField.getModifiers()));
            assertTrue(Modifier.isFinal(cancelField.getModifiers()));
            Field interfacesField = Class.forName("Component", false, clientLoader)
                    .getDeclaredField("interfaces");
            assertEquals("[[LComponent;", interfacesField.getType().descriptorString());
            assertEquals(void.class,
                    recompiledClient.getDeclaredMethod("logout", int.class).getReturnType());
        }
    }

    private static Path locateMappingsDir() {
        List<Path> candidates = List.of(Path.of("../mappings"), Path.of("mappings"),
                Path.of("client/mappings"));
        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized.resolve("client.yaml"))) {
                return normalized;
            }
        }
        throw new IllegalStateException("Unable to locate client/mappings directory.");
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
