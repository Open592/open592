package org.open592.pipeline;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.open592.pipeline.ast.AstPostProcessor;
import org.open592.pipeline.decompile.CompileResult;
import org.open592.pipeline.decompile.DecompileOptions;
import org.open592.pipeline.decompile.DecompileResult;
import org.open592.pipeline.decompile.RecompileReport;
import org.open592.pipeline.decompile.SourceCompiler;
import org.open592.pipeline.decompile.VineflowerDecompiler;
import org.open592.pipeline.mapping.MappingRepository;
import org.open592.pipeline.mapping.MappingSet;
import org.open592.pipeline.mapping.MappingValidator;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.Library;
import org.open592.pipeline.model.NativeAbiGuard;
import org.open592.pipeline.stage0.ContainerReader;
import org.open592.pipeline.stage0.InputManifest;
import org.open592.pipeline.stage0.Pack200Decoder;
import org.open592.pipeline.stage0.VerifiedCorpus;
import org.open592.pipeline.transform.TransformContext;
import org.open592.pipeline.transform.TransformPipeline;
import org.open592.pipeline.transform.TransformerLab;
import org.open592.runtime.applet.CompatApplet;
import org.open592.runtime.applet.DesktopAppletHost;
import org.open592.runtime.logging.LogContext;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.platform.ClassLoaderNativeBridge;
import org.open592.runtime.platform.ClientLaunchConfig;
import org.open592.runtime.platform.HostBrowserBridge;
import org.open592.runtime.platform.HostPlatform;
import org.open592.runtime.platform.NativeLibraryResolver;

/**
 * End-to-end orchestrator executing Stage 0 verification, Stage 1–2 component loading, Stage 3
 * bytecode transformation and validation, Stage 4 Vineflower decompilation, Stage 6 packaging, and
 * JDK 27 {@link DesktopAppletHost} execution.
 */
public final class PipelineRunner {

    /** Filename of the transformed client JAR emitted by {@link #build}. */
    public static final String TRANSFORMED_CLIENT_JAR = "client-transformed.jar";

    /**
     * Filename of the transformed SignLink JAR emitted alongside {@link #TRANSFORMED_CLIENT_JAR}.
     */
    public static final String TRANSFORMED_SIGNLINK_JAR = "signlink-transformed.jar";

    /** Filename of the Stage 6 recompiled client JAR emitted by {@link #recompile}. */
    public static final String RECOMPILED_CLIENT_JAR = "client-recompiled.jar";

    /** Filename of the Stage 6 recompiled SignLink JAR emitted by {@link #recompile}. */
    public static final String RECOMPILED_SIGNLINK_JAR = "signlink-recompiled.jar";

    private static final Set<String> SIGNLINK_BUNDLE_CLASSES = Set.of("et", "f", "g", "of", "qn",
            "qt", "rp");
    private static final Set<String> SHARED_SIGNLINK_ABI_CLASSES = Set.of("et", "of", "qn", "qt",
            "rp");
    private static final Set<String> MAPPED_SIGNLINK_ABI_CLASSES = Set.of("SignLink",
            "MonotonicClock", "AudioPlayer", "SignLinkTask", "BufferedFile");

    private final Logger logger;
    private final Pack200Decoder pack200Decoder;

    /**
     * Constructs a runner using the optional pluggable Pack200 decoder (passing {@code null} uses
     * verified JAR fallback while still validating stripped-GZIP Pack200 framing).
     *
     * @param logger structured logger for {@code client-pipeline} telemetry
     * @param pack200Decoder optional Pack200 decoder (for example
     *            {@code Pack200Archive::unpackStrippedGzip})
     */
    public PipelineRunner(Logger logger, Pack200Decoder pack200Decoder) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.pack200Decoder = pack200Decoder;
    }

    /**
     * Executes Stage 0 SHA-256 verification across all 46 entries in {@code ClientFiles.sha256} and
     * {@code JagexLauncher.sha256}.
     *
     * @param nonfreeRoot root directory of {@code open592-nonfree}
     * @return verified corpus inventory
     * @throws IOException if manifests cannot be read or any SHA-256 check fails
     */
    public VerifiedCorpus verifyCorpus(Path nonfreeRoot) throws IOException {
        InputManifest manifest = InputManifest.loadStandardCorpus(nonfreeRoot);
        return manifest.verify(nonfreeRoot, this.logger.child("stage0", LogContext.EMPTY));
    }

    /**
     * Loads all six isolated revision 592 component libraries into a {@link BytecodeModel}.
     *
     * @param corpus verified Stage 0 corpus
     * @return loaded multi-component model
     * @throws IOException if reading any corpus archive fails
     */
    public BytecodeModel loadModel(VerifiedCorpus corpus) throws IOException {
        ContainerReader reader = new ContainerReader(this.logger.child("stage0", LogContext.EMPTY));
        return BytecodeModel.loadFromCorpus(corpus, reader, this.pack200Decoder,
                this.logger.child("model", LogContext.EMPTY));
    }

    /**
     * Executes Stage 0–3, validates transformed bytecode with ASM {@code CheckClassAdapter}, writes
     * the deterministic JDK 27 client and SignLink JARs, and optionally runs Stage 4 Vineflower
     * decompilation into {@code outputDir/sources}.
     *
     * @param nonfreeRoot root directory of {@code open592-nonfree}
     * @param outputDir build output directory
     * @param launchConfig client launch configuration
     * @param emitSources whether to run Vineflower decompilation into {@code outputDir/sources}
     * @param decompileOptions Vineflower options when {@code emitSources} is {@code true}
     * @return aggregated pipeline build report
     * @throws IOException if verification, container reading, decompilation, or packaging fails
     */
    public PipelineReport build(Path nonfreeRoot, Path outputDir, ClientLaunchConfig launchConfig,
            boolean emitSources, DecompileOptions decompileOptions) throws IOException {
        Objects.requireNonNull(nonfreeRoot, "nonfreeRoot");
        Objects.requireNonNull(outputDir, "outputDir");
        Objects.requireNonNull(launchConfig, "launchConfig");

        Path normalizedOut = outputDir.toAbsolutePath().normalize();
        Files.createDirectories(normalizedOut);

        VerifiedCorpus corpus = verifyCorpus(nonfreeRoot);
        BytecodeModel model = loadModel(corpus);

        TransformContext transformContext = new TransformContext(
                this.logger.child("transform", LogContext.EMPTY), launchConfig);
        TransformPipeline pipeline = TransformPipeline.standard();
        TransformPipeline.Report transformReport = pipeline.run(model, transformContext);

        TransformerLab lab = new TransformerLab();
        TransformerLab.ValidationReport validationReport = lab.validateModel(model);
        if (!validationReport.isValid()) {
            throw new IllegalStateException(
                    "Stage 3 bytecode validation failed with " + validationReport.errors().size()
                            + " error(s): " + validationReport.errors().getFirst());
        }

        SourceCompiler compiler = new SourceCompiler(
                this.logger.child("package", LogContext.EMPTY));
        Library clientLib = model.requireLibrary(BytecodeModel.LIB_CLIENT);
        Path clientJar = compiler.writeLibraryJar(clientLib, model.classPath(),
                normalizedOut.resolve(TRANSFORMED_CLIENT_JAR), "client");

        Library loaderLib = model.requireLibrary(BytecodeModel.LIB_LOADER);
        Library signlinkBundle = new Library(BytecodeModel.LIB_LOADER);
        for (String className : SIGNLINK_BUNDLE_CLASSES) {
            loaderLib.find(className).ifPresent(signlinkBundle::put);
        }
        compiler.writeLibraryJar(signlinkBundle, model.classPath(),
                normalizedOut.resolve(TRANSFORMED_SIGNLINK_JAR), null);

        DecompileResult decompileResult = null;
        if (emitSources) {
            DecompileOptions effectiveOptions = decompileOptions != null
                    ? decompileOptions
                    : DecompileOptions.defaults();
            VineflowerDecompiler decompiler = new VineflowerDecompiler(
                    this.logger.child("decompile", LogContext.EMPTY));
            decompileResult = decompiler.decompile(model, BytecodeModel.LIB_CLIENT,
                    normalizedOut.resolve("sources"), effectiveOptions);
        }

        return new PipelineReport(corpus, transformReport, validationReport, clientJar,
                decompileResult);
    }

    /**
     * Executes Stage 0–4 to decompile a target component library (or class slice) directly into
     * {@code sourcesDir}.
     *
     * @param nonfreeRoot root directory of {@code open592-nonfree}
     * @param libraryName component library name (for example {@code "client"})
     * @param sourcesDir destination directory for emitted Java sources
     * @param options Vineflower options and optional class filter
     * @return decompilation summary
     * @throws IOException if verification, loading, or decompilation fails
     */
    public DecompileResult decompile(Path nonfreeRoot, String libraryName, Path sourcesDir,
            DecompileOptions options) throws IOException {
        VerifiedCorpus corpus = verifyCorpus(nonfreeRoot);
        BytecodeModel model = loadModel(corpus);
        TransformPipeline.standard().run(model,
                new TransformContext(this.logger.child("transform", LogContext.EMPTY),
                        ClientLaunchConfig.localDefault()));
        VineflowerDecompiler decompiler = new VineflowerDecompiler(
                this.logger.child("decompile", LogContext.EMPTY));
        return decompiler.decompile(model, libraryName, sourcesDir,
                options != null ? options : DecompileOptions.defaults());
    }

    /**
     * Executes Stage 0–5 deobfuscation (compatibility + ZKM 4.5.0 cleaning + optional mappings +
     * Vineflower + JavaParser AST cleanup and Javadoc injection) for a target component library.
     *
     * @param nonfreeRoot root directory of {@code open592-nonfree}
     * @param libraryName component library to emit ({@code "client"} or {@code "loader"})
     * @param sourcesDir destination directory for emitted Java sources
     * @param mappings optional multi-library mapping repository (may be {@code null})
     * @param options optional Vineflower options
     * @return decompilation summary
     * @throws IOException if verification, loading, decompilation, or AST processing fails
     */
    public DecompileResult deobfuscateAndDecompile(Path nonfreeRoot, String libraryName,
            Path sourcesDir, MappingRepository mappings, DecompileOptions options)
            throws IOException {
        Objects.requireNonNull(nonfreeRoot, "nonfreeRoot");
        Objects.requireNonNull(libraryName, "libraryName");
        Objects.requireNonNull(sourcesDir, "sourcesDir");

        MappingRepository effectiveMappings = mappings != null
                ? mappings
                : MappingRepository.empty();
        VerifiedCorpus corpus = verifyCorpus(nonfreeRoot);
        BytecodeModel model = loadModel(corpus);

        TransformContext transformContext = new TransformContext(
                this.logger.child("transform", LogContext.EMPTY),
                ClientLaunchConfig.localDefault());
        TransformPipeline.deobfuscated(effectiveMappings).run(model, transformContext);

        TransformerLab.ValidationReport validation = new TransformerLab().validateModel(model);
        if (!validation.isValid()) {
            throw new IllegalStateException("Stage 3 deobfuscated bytecode validation failed with "
                    + validation.errors().size() + " error(s): " + validation.errors().getFirst());
        }

        Path normalizedOut = sourcesDir.toAbsolutePath().normalize();
        cleanDirectory(normalizedOut);

        VineflowerDecompiler decompiler = new VineflowerDecompiler(
                this.logger.child("decompile", LogContext.EMPTY));
        DecompileOptions effectiveOptions = options != null ? options : DecompileOptions.defaults();
        DecompileResult result = decompiler.decompile(model, libraryName, normalizedOut,
                effectiveOptions);

        AstPostProcessor astProcessor = new AstPostProcessor();
        MappingSet docSet = effectiveMappings.effectiveForLibrary(libraryName);
        astProcessor.processDirectory(normalizedOut, docSet);
        return result;
    }

    /**
     * Validates a {@link MappingRepository} against the verified Stage 0–2 revision 592 corpus
     * without mutating any files.
     *
     * @param nonfreeRoot root directory of {@code open592-nonfree}
     * @param mappings mapping repository to validate
     * @return structured validation report
     * @throws IOException if corpus verification or loading fails
     */
    public MappingValidator.Report validateMappings(Path nonfreeRoot, MappingRepository mappings)
            throws IOException {
        Objects.requireNonNull(nonfreeRoot, "nonfreeRoot");
        Objects.requireNonNull(mappings, "mappings");
        VerifiedCorpus corpus = verifyCorpus(nonfreeRoot);
        BytecodeModel model = loadModel(corpus);
        TransformPipeline.standard().run(model,
                new TransformContext(this.logger.child("transform", LogContext.EMPTY),
                        ClientLaunchConfig.localDefault()));
        return new MappingValidator(new NativeAbiGuard()).validate(model, mappings);
    }

    /**
     * Executes the complete Stage 0 through Stage 6 recompilation pipeline: verifies inputs, runs
     * compatibility + ZKM 4.5.0 deobfuscation + optional remapping, decompiles all 537 client
     * classes and all 7 SignLink classes via Vineflower, post-processes emitted Java sources via
     * JavaParser, compiles everything with {@code javac --release 27}, packages deterministic
     * {@code client-recompiled.jar} and {@code signlink-recompiled.jar}, and validates JNI ABI
     * invariants on the recompiled bytecode.
     *
     * @param nonfreeRoot root directory of {@code open592-nonfree}
     * @param outputDir build output directory
     * @param launchConfig client launch configuration
     * @param mappings optional multi-library mapping repository (may be {@code null})
     * @return end-to-end recompilation report
     * @throws IOException if any stage fails
     */
    public RecompileReport recompile(Path nonfreeRoot, Path outputDir,
            ClientLaunchConfig launchConfig, MappingRepository mappings) throws IOException {
        Objects.requireNonNull(nonfreeRoot, "nonfreeRoot");
        Objects.requireNonNull(outputDir, "outputDir");
        Objects.requireNonNull(launchConfig, "launchConfig");

        MappingRepository effectiveMappings = mappings != null
                ? mappings
                : MappingRepository.empty();
        Path normalizedOut = outputDir.toAbsolutePath().normalize();
        Files.createDirectories(normalizedOut);

        VerifiedCorpus corpus = verifyCorpus(nonfreeRoot);
        BytecodeModel model = loadModel(corpus);
        NativeAbiGuard abiGuard = new NativeAbiGuard();
        NativeAbiGuard.Snapshot originalAbiBaseline = abiGuard.capture(model);

        TransformContext transformContext = new TransformContext(
                this.logger.child("transform", LogContext.EMPTY), launchConfig);
        TransformPipeline.Report transformReport = TransformPipeline.deobfuscated(effectiveMappings)
                .run(model, transformContext);

        TransformerLab lab = new TransformerLab();
        TransformerLab.ValidationReport validationReport = lab.validateModel(model);
        if (!validationReport.isValid()) {
            throw new IllegalStateException("Stage 3 deobfuscated bytecode validation failed with "
                    + validationReport.errors().size() + " error(s): "
                    + validationReport.errors().getFirst());
        }

        Path clientSourcesDir = normalizedOut.resolve("sources/client");
        Path signlinkSourcesDir = normalizedOut.resolve("sources/signlink");
        Path clientClassesDir = normalizedOut.resolve("classes/client");
        Path signlinkClassesDir = normalizedOut.resolve("classes/signlink");
        cleanDirectory(clientSourcesDir);
        cleanDirectory(signlinkSourcesDir);
        cleanDirectory(clientClassesDir);
        cleanDirectory(signlinkClassesDir);

        VineflowerDecompiler decompiler = new VineflowerDecompiler(
                this.logger.child("decompile", LogContext.EMPTY));
        DecompileOptions options = DecompileOptions.defaults();

        DecompileResult clientDecompile = decompiler.decompile(model, BytecodeModel.LIB_CLIENT,
                clientSourcesDir, options);

        Library loaderLib = model.requireLibrary(BytecodeModel.LIB_LOADER);
        Library signlinkBundle = extractMappedSignLinkBundle(loaderLib, effectiveMappings);
        DecompileResult signlinkDecompile = decompiler.decompileLibrary(signlinkBundle,
                model.classPath(), signlinkSourcesDir, options);

        AstPostProcessor astProcessor = new AstPostProcessor();
        AstPostProcessor.ProcessReport clientAst = astProcessor.processDirectory(clientSourcesDir,
                effectiveMappings.effectiveForLibrary(BytecodeModel.LIB_CLIENT));
        AstPostProcessor.ProcessReport signlinkAst = astProcessor.processDirectory(
                signlinkSourcesDir,
                effectiveMappings.effectiveForLibrary(BytecodeModel.LIB_LOADER));

        SourceCompiler compiler = new SourceCompiler(
                this.logger.child("compile", LogContext.EMPTY));
        CompileResult signlinkCompile = compiler.compileDirectory(signlinkSourcesDir,
                signlinkClassesDir, List.of());
        if (!signlinkCompile.success()) {
            throw new IllegalStateException("Stage 6 SignLink compilation failed with "
                    + signlinkCompile.errorCount() + " error(s): "
                    + String.join("\n", signlinkCompile.diagnostics().stream().limit(25).toList()));
        }

        CompileResult clientCompile = compiler.compileDirectory(clientSourcesDir, clientClassesDir,
                List.of());
        if (!clientCompile.success()) {
            throw new IllegalStateException("Stage 6 client compilation failed with "
                    + clientCompile.errorCount() + " error(s): "
                    + String.join("\n", clientCompile.diagnostics().stream().limit(25).toList()));
        }

        Path clientJar = compiler.packageClassesJar(clientClassesDir,
                normalizedOut.resolve(RECOMPILED_CLIENT_JAR), "client");
        Path signlinkJar = compiler.packageClassesJar(signlinkClassesDir,
                normalizedOut.resolve(RECOMPILED_SIGNLINK_JAR), null);

        ContainerReader reader = new ContainerReader(this.logger.child("verify", LogContext.EMPTY));
        BytecodeModel recompiledModel = BytecodeModel.empty();
        recompiledModel.addLibrary(Library.fromBytecodeMap(BytecodeModel.LIB_CLIENT,
                reader.readJarClasses(clientJar)));
        recompiledModel.addLibrary(
                model.requireLibrary(BytecodeModel.LIB_APPLETVIEWER).copy(model.classPath()));
        abiGuard.verifyOrThrow(recompiledModel, originalAbiBaseline);

        return new RecompileReport(corpus, transformReport, validationReport, clientDecompile,
                signlinkDecompile, clientAst, signlinkAst, clientCompile, signlinkCompile,
                clientJar, signlinkJar);
    }

    /**
     * Boots a transformed revision 592 client JAR on JDK 27 inside {@link DesktopAppletHost},
     * wiring isolated SignLink and client class loaders, {@link NativeLibraryResolver},
     * {@link HostBrowserBridge}, allowed host origins, and structured NDJSON logging.
     *
     * @param transformedClientJar path to {@code client-transformed.jar}
     * @param launchConfig client launch configuration
     * @return running {@link DesktopAppletHost} handle
     * @throws IOException if loading the client JAR or instantiating {@code client} fails
     */
    public DesktopAppletHost launchClient(Path transformedClientJar,
            ClientLaunchConfig launchConfig) throws IOException {
        return launchClient(transformedClientJar, launchConfig, () -> {
        });
    }

    /**
     * Boots a transformed revision 592 client JAR on JDK 27 inside {@link DesktopAppletHost} with
     * an explicit shutdown completion callback.
     *
     * @param transformedClientJar path to {@code client-transformed.jar}
     * @param launchConfig client launch configuration
     * @param onHostClosed callback invoked once the host window closes and shuts down
     * @return running {@link DesktopAppletHost} handle
     * @throws IOException if loading the client JAR or instantiating {@code client} fails
     */
    public DesktopAppletHost launchClient(Path transformedClientJar,
            ClientLaunchConfig launchConfig, Runnable onHostClosed) throws IOException {
        Objects.requireNonNull(transformedClientJar, "transformedClientJar");
        Objects.requireNonNull(launchConfig, "launchConfig");
        Objects.requireNonNull(onHostClosed, "onHostClosed");

        ClientLaunchConfig.registerAllowedHosts(launchConfig.allowedHosts());

        HostBrowserBridge bridge = HostBrowserBridge.create(new HostBrowserBridge.Listener() {
        }, this.logger.child("client", LogContext.EMPTY));
        HostBrowserBridge.setDefaultBridge(bridge);

        Path normalizedClientJar = transformedClientJar.toAbsolutePath().normalize();
        Path signlinkJar = resolveCompanionSignLinkJar(normalizedClientJar);
        String signLinkClassName = detectSignLinkClassName(signlinkJar);
        Set<String> sharedAbiClasses = detectSharedSignLinkAbiClasses(signlinkJar,
                signLinkClassName);
        URLClassLoader signlinkClassLoader = Files.isRegularFile(signlinkJar)
                ? new URLClassLoader(new URL[]{signlinkJar.toUri().toURL()},
                        PipelineRunner.class.getClassLoader())
                : null;
        IsolatedClientClassLoader clientClassLoader = new IsolatedClientClassLoader(
                new URL[]{normalizedClientJar.toUri().toURL()},
                PipelineRunner.class.getClassLoader(), signlinkClassLoader, sharedAbiClasses);

        try {
            Consumer<String> clientSystemLoader = createClientNativeLoader(clientClassLoader);
            configureNatives(launchConfig, clientSystemLoader);

            Class<?> clientClass = Class.forName("client", true, clientClassLoader);
            Object instance = clientClass.getDeclaredConstructor().newInstance();
            if (!(instance instanceof CompatApplet applet)) {
                throw new IllegalStateException(
                        "Transformed client class does not extend CompatApplet: "
                                + clientClass.getSuperclass());
            }

            if (signlinkClassLoader != null) {
                provideSignLink(clientClass, signlinkClassLoader, signLinkClassName, applet,
                        launchConfig);
            }

            HostBrowserBridge.registerWindow(applet, bridge);
            DesktopAppletHost host = DesktopAppletHost.builder().title("RuneScape")
                    .codeBase(launchConfig.codebase()).documentBase(launchConfig.documentBase())
                    .parameters(launchConfig.toAppletParameters())
                    .initialSize(launchConfig.initialWidth(), launchConfig.initialHeight())
                    .eventSink(new LoggingHostEventSink(
                            this.logger.child("client.host", LogContext.EMPTY)))
                    .navigationHandler((url, target) -> {
                        try {
                            bridge.openExternalUrl(url.toURI(), target);
                        } catch (URISyntaxException exception) {
                            this.logger.warn("client.host.invalid_url",
                                    "Skipped malformed URL in host navigation callback.",
                                    Map.of("url", url.toString(), "target", target));
                        }
                    }).onClose(() -> {
                        HostBrowserBridge.unregisterWindow(applet);
                        closeQuietly(clientClassLoader);
                        if (signlinkClassLoader != null) {
                            closeQuietly(signlinkClassLoader);
                        }
                        onHostClosed.run();
                    }).build();

            this.logger.info("client.launch.start",
                    "Booting transformed revision 592 client on JDK 27.",
                    Map.of("jar", normalizedClientJar.toString(), "signlink_enabled",
                            signlinkClassLoader != null, "game_host", launchConfig.gameHost(),
                            "game_port", launchConfig.gamePort(), "renderer",
                            launchConfig.renderer().id(), "world_id", launchConfig.worldId()));
            host.launch(applet);
            return host;
        } catch (ReflectiveOperationException exception) {
            closeQuietly(clientClassLoader);
            if (signlinkClassLoader != null) {
                closeQuietly(signlinkClassLoader);
            }
            throw new IOException("Failed to instantiate transformed revision 592 client.",
                    exception);
        } catch (RuntimeException exception) {
            closeQuietly(clientClassLoader);
            if (signlinkClassLoader != null) {
                closeQuietly(signlinkClassLoader);
            }
            throw exception;
        }
    }

    private void configureNatives(ClientLaunchConfig launchConfig,
            Consumer<String> clientSystemLoader) {
        NativeLibraryResolver.Builder builder = NativeLibraryResolver.builder(HostPlatform.detect())
                .logger(this.logger.child("client", LogContext.EMPTY))
                .systemLoader(clientSystemLoader);
        launchConfig.nativeLibraryDir().ifPresent(builder::addSearchDirectory);
        NativeLibraryResolver.installDefault(builder.build());
    }

    private void provideSignLink(Class<?> clientClass, URLClassLoader signlinkClassLoader,
            String signLinkClassName, CompatApplet applet, ClientLaunchConfig launchConfig)
            throws ReflectiveOperationException {
        Class<?> signLinkClass = signlinkClassLoader.loadClass(signLinkClassName);
        Object signLink = signLinkClass
                .getConstructor(CompatApplet.class, int.class, String.class, int.class)
                .newInstance(applet, launchConfig.modeWhat() + 32, "runescape", 30);
        Method provideMethod = clientClass.getMethod("providesignlink", signLinkClass);
        provideMethod.invoke(null, signLink);
        this.logger.info("client.signlink.provided",
                "Initialized isolated revision 592 SignLink instance for client.",
                Map.of("signlink_class", signLinkClassName, "store_id",
                        launchConfig.modeWhat() + 32, "cache_subdir", "runescape"));
    }

    private static Library extractMappedSignLinkBundle(Library loaderLib,
            MappingRepository mappings) {
        MappingSet loaderMappings = mappings.effectiveForLibrary(BytecodeModel.LIB_LOADER);
        Library bundle = new Library(BytecodeModel.LIB_LOADER);
        for (String originalName : SIGNLINK_BUNDLE_CLASSES) {
            String effectiveName = loaderMappings.findClass(originalName)
                    .map(MappingSet.ClassMapping::mappedName).orElse(originalName);
            loaderLib.find(effectiveName).ifPresent(bundle::put);
        }
        return bundle;
    }

    private static Path resolveCompanionSignLinkJar(Path clientJar) {
        String fileName = clientJar.getFileName().toString();
        if (RECOMPILED_CLIENT_JAR.equals(fileName)) {
            Path recompiledSignLink = clientJar.resolveSibling(RECOMPILED_SIGNLINK_JAR);
            if (Files.isRegularFile(recompiledSignLink)) {
                return recompiledSignLink;
            }
        }
        return clientJar.resolveSibling(TRANSFORMED_SIGNLINK_JAR);
    }

    private static String detectSignLinkClassName(Path signlinkJar) throws IOException {
        if (!Files.isRegularFile(signlinkJar)) {
            return "et";
        }
        try (JarFile jar = new JarFile(signlinkJar.toFile())) {
            if (jar.getJarEntry("SignLink.class") != null) {
                return "SignLink";
            }
        }
        return "et";
    }

    private static Set<String> detectSharedSignLinkAbiClasses(Path signlinkJar,
            String signLinkClassName) {
        if ("SignLink".equals(signLinkClassName)) {
            return MAPPED_SIGNLINK_ABI_CLASSES;
        }
        Set<String> names = new LinkedHashSet<>(SHARED_SIGNLINK_ABI_CLASSES);
        if (Files.isRegularFile(signlinkJar)) {
            names.add(signLinkClassName);
        }
        return Set.copyOf(names);
    }

    private static void cleanDirectory(Path directory) throws IOException {
        if (Files.exists(directory)) {
            try (Stream<Path> walk = Files.walk(directory)) {
                List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
                for (Path path : paths) {
                    Files.deleteIfExists(path);
                }
            }
        }
        Files.createDirectories(directory);
    }

    private static Consumer<String> createClientNativeLoader(
            IsolatedClientClassLoader clientClassLoader) throws ReflectiveOperationException {
        Class<?> bridgeClass = clientClassLoader.loadClass(ClassLoaderNativeBridge.class.getName());
        MethodHandle loadHandle = MethodHandles.publicLookup().findStatic(bridgeClass, "load",
                MethodType.methodType(void.class, String.class));
        return absolutePath -> {
            try {
                loadHandle.invokeExact(absolutePath);
            } catch (Error | RuntimeException exception) {
                throw exception;
            } catch (Throwable throwable) {
                throw new IllegalStateException(
                        "Unexpected failure loading native library: " + absolutePath, throwable);
            }
        };
    }

    private void closeQuietly(URLClassLoader loader) {
        try {
            loader.close();
        } catch (IOException exception) {
            this.logger.warn("client.classloader.close_failed",
                    "Failed closing client URLClassLoader.",
                    Map.of("reason", exception.getMessage() != null ? exception.getMessage() : ""));
        }
    }

    private static final class IsolatedClientClassLoader extends URLClassLoader {

        private static final String NATIVE_BRIDGE_NAME = ClassLoaderNativeBridge.class.getName();
        private static final String NATIVE_BRIDGE_RESOURCE = NATIVE_BRIDGE_NAME.replace('.', '/')
                + ".class";

        private final ClassLoader signlinkLoader;
        private final Set<String> sharedSignLinkAbiClasses;

        private IsolatedClientClassLoader(URL[] urls, ClassLoader parent,
                ClassLoader signlinkLoader, Set<String> sharedSignLinkAbiClasses) {
            super("open592-client", urls, parent);
            this.signlinkLoader = signlinkLoader;
            this.sharedSignLinkAbiClasses = Set.copyOf(sharedSignLinkAbiClasses);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    if (NATIVE_BRIDGE_NAME.equals(name)) {
                        loaded = defineNativeBridge();
                    } else if (this.signlinkLoader != null
                            && this.sharedSignLinkAbiClasses.contains(name)) {
                        loaded = this.signlinkLoader.loadClass(name);
                    } else {
                        loaded = super.loadClass(name, false);
                    }
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }

        private Class<?> defineNativeBridge() throws ClassNotFoundException {
            try (InputStream stream = getParent().getResourceAsStream(NATIVE_BRIDGE_RESOURCE)) {
                if (stream == null) {
                    throw new ClassNotFoundException(
                            "Unable to locate resource " + NATIVE_BRIDGE_RESOURCE);
                }
                byte[] bytecode = stream.readAllBytes();
                return defineClass(NATIVE_BRIDGE_NAME, bytecode, 0, bytecode.length);
            } catch (IOException exception) {
                throw new ClassNotFoundException("Failed reading " + NATIVE_BRIDGE_RESOURCE,
                        exception);
            }
        }
    }
}
