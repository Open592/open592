package org.open592.pipeline;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import org.open592.pipeline.decompile.DecompileOptions;
import org.open592.pipeline.decompile.DecompileResult;
import org.open592.pipeline.decompile.RecompileReport;
import org.open592.pipeline.mapping.MappingRepository;
import org.open592.pipeline.mapping.MappingValidator;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.stage0.VerifiedCorpus;
import org.open592.runtime.applet.DesktopAppletHost;
import org.open592.runtime.logging.LogConfig;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.logging.ServiceLifecycle;
import org.open592.runtime.pack200.Pack200Archive;
import org.open592.runtime.platform.ClientLaunchConfig;

/**
 * Command-line entry point for the Open592 client pipeline supporting {@code verify},
 * {@code decompile}, {@code build}, and {@code run} subcommands.
 */
public final class PipelineMain {

    private PipelineMain() {
    }

    /**
     * Executes a client pipeline command and exits with status {@code 0} on success or non-zero on
     * error.
     *
     * @param args command-line arguments starting with {@code verify}, {@code decompile},
     *            {@code build}, or {@code run}
     */
    public static void main(String[] args) {
        int exitCode = execute(args);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /**
     * Runs the requested pipeline command and returns a process exit code without calling
     * {@link System#exit(int)}.
     *
     * @param args command-line arguments
     * @return {@code 0} on success, {@code 1} on runtime failure, or {@code 2} on invalid arguments
     */
    public static int execute(String[] args) {
        if (args == null || args.length == 0) {
            printUsage();
            return 2;
        }

        String command = args[0].trim().toLowerCase(Locale.ROOT);
        Map<String, String> flags = parseFlags(args);
        LogConfig logConfig = LogConfig.fromEnvironment("client-pipeline");

        try (Logger logger = Logger.create(logConfig, "pipeline")) {
            ServiceLifecycle lifecycle = new ServiceLifecycle(logger, Map.of("command", command));
            PipelineRunner runner = new PipelineRunner(logger, Pack200Archive::unpackStrippedGzip);

            switch (command) {
                case "verify" -> {
                    runVerify(runner, flags, logger);
                    lifecycle.markStarted(Map.of("command", command));
                }
                case "decompile" -> {
                    runDecompile(runner, flags, logger);
                    lifecycle.markStarted(Map.of("command", command));
                }
                case "deob" -> {
                    runDeob(runner, flags, logger);
                    lifecycle.markStarted(Map.of("command", command));
                }
                case "recompile" -> {
                    runRecompile(runner, flags, logger);
                    lifecycle.markStarted(Map.of("command", command));
                }
                case "validate-mappings" -> {
                    int status = runValidateMappings(runner, flags, logger);
                    lifecycle.markStarted(Map.of("command", command));
                    if (status != 0) {
                        lifecycle.stop("validation-failed", Map.of("command", command));
                        return status;
                    }
                }
                case "build" -> {
                    runBuild(runner, flags, logger);
                    lifecycle.markStarted(Map.of("command", command));
                }
                case "run" -> runClient(runner, flags, logger, lifecycle);
                default -> {
                    printUsage();
                    return 2;
                }
            }

            lifecycle.stop("completed", Map.of("command", command));
            return 0;
        } catch (IllegalArgumentException exception) {
            System.err.println("Argument error: " + exception.getMessage());
            printUsage();
            return 2;
        } catch (Exception exception) {
            System.err.println(
                    "Pipeline command '" + command + "' failed: " + exception.getMessage());
            return 1;
        }
    }

    private static void runVerify(PipelineRunner runner, Map<String, String> flags, Logger logger)
            throws IOException {
        Path nonfreeRoot = requirePathFlag(flags, "--nonfree");
        VerifiedCorpus corpus = runner.verifyCorpus(nonfreeRoot);
        logger.info("cli.verify.ok", "Verified all allowlisted revision 592 corpus artifacts.",
                Map.of("verified_files", corpus.size(), "root", corpus.rootDirectory().toString()));
    }

    private static void runDecompile(PipelineRunner runner, Map<String, String> flags,
            Logger logger) throws IOException {
        Path nonfreeRoot = requirePathFlag(flags, "--nonfree");
        Path outDir = requirePathFlag(flags, "--out");
        String libraryName = flags.getOrDefault("--library", BytecodeModel.LIB_CLIENT);
        DecompileOptions.Builder optionsBuilder = DecompileOptions.builder();
        String sliceRaw = flags.get("--slice");
        if (sliceRaw != null && !sliceRaw.isBlank()) {
            optionsBuilder.includeClasses(parseCommaList(sliceRaw));
        }
        DecompileResult result = runner.decompile(nonfreeRoot, libraryName, outDir,
                optionsBuilder.build());
        logger.info("cli.decompile.ok", "Decompiled revision 592 sources via Vineflower 1.12.0.",
                Map.of("library", libraryName, "emitted_files", result.classesDecompiled(),
                        "error_count", result.errorCount(), "output_dir",
                        result.outputDirectory().toString()));
    }

    private static void runDeob(PipelineRunner runner, Map<String, String> flags, Logger logger)
            throws IOException {
        Path nonfreeRoot = requirePathFlag(flags, "--nonfree");
        Path outDir = requirePathFlag(flags, "--out");
        String libraryName = flags.getOrDefault("--library", BytecodeModel.LIB_CLIENT);
        MappingRepository mappings = loadOptionalMappings(flags);
        DecompileOptions.Builder optionsBuilder = DecompileOptions.builder();
        String sliceRaw = flags.get("--slice");
        if (sliceRaw != null && !sliceRaw.isBlank()) {
            optionsBuilder.includeClasses(parseCommaList(sliceRaw));
        }
        DecompileResult result = runner.deobfuscateAndDecompile(nonfreeRoot, libraryName, outDir,
                mappings, optionsBuilder.build());
        logger.info("cli.deob.ok",
                "Deobfuscated and decompiled revision 592 sources via Vineflower and JavaParser.",
                Map.of("library", libraryName, "emitted_files", result.classesDecompiled(),
                        "error_count", result.errorCount(), "output_dir",
                        result.outputDirectory().toString()));
    }

    private static void runRecompile(PipelineRunner runner, Map<String, String> flags,
            Logger logger) throws IOException {
        Path nonfreeRoot = requirePathFlag(flags, "--nonfree");
        Path outDir = Path.of(flags.getOrDefault("--out", "build/open592-recompiled"));
        ClientLaunchConfig config = buildLaunchConfig(flags, false);
        MappingRepository mappings = loadOptionalMappings(flags);
        RecompileReport report = runner.recompile(nonfreeRoot, outDir, config, mappings);
        logger.info("cli.recompile.ok",
                "Completed full revision 592 deobfuscation, decompilation, and JDK 27"
                        + " recompilation.",
                Map.of("client_jar", report.clientRecompiledJar().toString(), "signlink_jar",
                        report.signLinkRecompiledJar().toString(), "client_files",
                        report.clientCompileResult().sourceFileCount(), "signlink_files",
                        report.signLinkCompileResult().sourceFileCount(), "vineflower_errors",
                        report.clientDecompileResult().errorCount()
                                + report.signLinkDecompileResult().errorCount()));
    }

    private static int runValidateMappings(PipelineRunner runner, Map<String, String> flags,
            Logger logger) throws IOException {
        Path nonfreeRoot = requirePathFlag(flags, "--nonfree");
        Path mappingsDir = requirePathFlag(flags, "--mappings");
        MappingRepository mappings = MappingRepository.loadDirectory(mappingsDir);
        MappingValidator.Report report = runner.validateMappings(nonfreeRoot, mappings);
        if (!report.isValid()) {
            for (String violation : report.violations()) {
                System.err.println("Mapping violation: " + violation);
            }
            logger.error("cli.validate_mappings.failed",
                    "Revision 592 mapping validation reported violations.", null,
                    Map.of("violation_count", report.violations().size(), "mappings_dir",
                            mappingsDir.toString()));
            return 1;
        }
        logger.info("cli.validate_mappings.ok", "Validated revision 592 mappings cleanly.",
                Map.of("libraries", mappings.sets().size(), "widening_targets",
                        report.crossPackageWideningTargets().size(), "mappings_dir",
                        mappingsDir.toString()));
        return 0;
    }

    private static void runBuild(PipelineRunner runner, Map<String, String> flags, Logger logger)
            throws IOException {
        Path nonfreeRoot = requirePathFlag(flags, "--nonfree");
        Path outDir = Path.of(flags.getOrDefault("--out", "build/open592-client"));
        boolean emitSources = flags.containsKey("--decompile");
        ClientLaunchConfig config = buildLaunchConfig(flags, false);
        DecompileOptions.Builder decompileBuilder = DecompileOptions.builder();
        String sliceRaw = flags.get("--slice");
        if (sliceRaw != null && !sliceRaw.isBlank()) {
            decompileBuilder.includeClasses(parseCommaList(sliceRaw));
        }
        PipelineReport report = runner.build(nonfreeRoot, outDir, config, emitSources,
                decompileBuilder.build());
        logger.info("cli.build.ok", "Built transformed revision 592 JDK 27 client artifacts.",
                Map.of("client_jar", report.clientJarPath().toString(), "verified_files",
                        report.corpus().size(), "sites_patched",
                        report.transformReport().totalSitesPatched()));
    }

    private static void runClient(PipelineRunner runner, Map<String, String> flags, Logger logger,
            ServiceLifecycle lifecycle) throws IOException, InterruptedException {
        Path nonfreeRoot = requirePathFlag(flags, "--nonfree");
        boolean useRecompiled = flags.containsKey("--recompiled");
        boolean skipBuild = flags.containsKey("--skip-build");
        Path outDir = Path.of(flags.getOrDefault("--out",
                useRecompiled ? "build/open592-recompiled" : "build/open592-client"));
        ClientLaunchConfig config = buildLaunchConfig(flags, true);
        Path expectedJar = outDir.toAbsolutePath().normalize()
                .resolve(useRecompiled
                        ? PipelineRunner.RECOMPILED_CLIENT_JAR
                        : PipelineRunner.TRANSFORMED_CLIENT_JAR);
        Path clientJarPath;
        if (skipBuild && Files.isRegularFile(expectedJar)) {
            clientJarPath = expectedJar;
        } else if (useRecompiled) {
            MappingRepository mappings = loadOptionalMappings(flags);
            RecompileReport recompiled = runner.recompile(nonfreeRoot, outDir, config, mappings);
            clientJarPath = recompiled.clientRecompiledJar();
        } else {
            PipelineReport report = runner.build(nonfreeRoot, outDir, config, false, null);
            clientJarPath = report.clientJarPath();
        }

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        DesktopAppletHost host = runner.launchClient(clientJarPath, config,
                shutdownLatch::countDown);
        try {
            logger.info("cli.run.launched", "Revision 592 client host active.",
                    Map.of("client_jar", clientJarPath.toString(), "recompiled", useRecompiled,
                            "state", host.state().name()));
            lifecycle.markStarted(Map.of("command", "run", "state", host.state().name()));
            if (host.frame().isPresent()) {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    host.close();
                    shutdownLatch.countDown();
                }, "open592-client-shutdown"));
                shutdownLatch.await();
            }
        } finally {
            host.close();
        }
    }

    private static ClientLaunchConfig buildLaunchConfig(Map<String, String> flags,
            boolean probeJavConfig) {
        ClientLaunchConfig.Builder builder = ClientLaunchConfig.builder();
        URI codebase = flags.containsKey("--codebase")
                ? URI.create(flags.get("--codebase"))
                : URI.create("http://127.0.0.1:8000/");
        builder.codebase(codebase);
        Map<String, String> javParams = probeJavConfig
                && (!flags.containsKey("--world") || !flags.containsKey("--modewhere"))
                        ? fetchJavConfigParams(codebase)
                        : Map.of();

        int worldId = flags.containsKey("--world")
                ? Integer.parseInt(flags.get("--world"))
                : parseOptionalInt(javParams.get("worldid"), 14);
        int modeWhere = flags.containsKey("--modewhere")
                ? Integer.parseInt(flags.get("--modewhere"))
                : parseOptionalInt(javParams.get("modewhere"), 0);
        builder.worldId(worldId).modeWhere(modeWhere);

        if (flags.containsKey("--host")) {
            builder.gameHost(flags.get("--host"));
        } else if (codebase.getHost() != null && !codebase.getHost().isBlank()) {
            builder.gameHost(codebase.getHost());
        }
        if (flags.containsKey("--port")) {
            int port = Integer.parseInt(flags.get("--port"));
            builder.gamePort(port).js5Port(port);
        } else if (modeWhere != 0) {
            int devPort = 40_000 + worldId;
            builder.gamePort(devPort).js5Port(devPort);
        }
        if (flags.containsKey("--js5-port")) {
            builder.js5Port(Integer.parseInt(flags.get("--js5-port")));
        }
        if (flags.containsKey("--lang")) {
            builder.language(Integer.parseInt(flags.get("--lang")));
        }
        if (flags.containsKey("--renderer")) {
            builder.renderer(ClientLaunchConfig.GraphicsRenderer.parse(flags.get("--renderer")));
        }
        if (flags.containsKey("--natives")) {
            builder.nativeLibraryDir(Path.of(flags.get("--natives")));
        }
        if (flags.containsKey("--preserve-rsa")) {
            builder.preserveOriginalRsaKey();
        } else {
            if (flags.containsKey("--rsa-exponent")) {
                builder.rsaPublicExponent(flags.get("--rsa-exponent"));
            }
            if (flags.containsKey("--rsa-modulus")) {
                builder.rsaModulus(flags.get("--rsa-modulus"));
            }
        }
        return builder.build();
    }

    private static Map<String, String> fetchJavConfigParams(URI codebase) {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500))
                .build()) {
            HttpRequest request = HttpRequest.newBuilder(codebase.resolve("jav_config.ws"))
                    .timeout(Duration.ofMillis(500)).GET().build();
            HttpResponse<String> response = client.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.ISO_8859_1));
            if (response.statusCode() != 200) {
                return Map.of();
            }
            Map<String, String> params = new LinkedHashMap<>();
            response.body().lines().forEach(line -> {
                if (line.startsWith("param=")) {
                    int eq = line.indexOf('=', 6);
                    if (eq > 6) {
                        params.put(line.substring(6, eq).trim(), line.substring(eq + 1).trim());
                    }
                }
            });
            return Map.copyOf(params);
        } catch (IOException | IllegalArgumentException exception) {
            return Map.of();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return Map.of();
        }
    }

    private static int parseOptionalInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static Path requirePathFlag(Map<String, String> flags, String key) {
        String value = flags.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required flag: " + key);
        }
        return Path.of(value);
    }

    private static Map<String, String> parseFlags(String[] args) {
        Map<String, String> flags = new LinkedHashMap<>();
        for (int index = 1; index < args.length; index++) {
            String token = args[index];
            if (!token.startsWith("--")) {
                throw new IllegalArgumentException("Unexpected positional argument: " + token);
            }
            int equalsIndex = token.indexOf('=');
            if (equalsIndex > 0) {
                flags.put(token.substring(0, equalsIndex), token.substring(equalsIndex + 1));
            } else if (index + 1 < args.length && !args[index + 1].startsWith("--")) {
                flags.put(token, args[++index]);
            } else {
                flags.put(token, "true");
            }
        }
        return flags;
    }

    private static Set<String> parseCommaList(String raw) {
        Set<String> items = new LinkedHashSet<>();
        int position = 0;
        while (position <= raw.length()) {
            int comma = raw.indexOf(',', position);
            String token = comma < 0 ? raw.substring(position) : raw.substring(position, comma);
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                items.add(trimmed);
            }
            if (comma < 0) {
                break;
            }
            position = comma + 1;
        }
        return items;
    }

    private static MappingRepository loadOptionalMappings(Map<String, String> flags)
            throws IOException {
        String mappingsDir = flags.get("--mappings");
        if (mappingsDir == null || mappingsDir.isBlank()) {
            return MappingRepository.empty();
        }
        return MappingRepository.loadDirectory(Path.of(mappingsDir));
    }

    private static void printUsage() {
        System.err.println(
                "Usage: PipelineMain <verify|decompile|deob|recompile|validate-mappings|build|run>"
                        + " [options]");
        System.err.println("  verify            --nonfree <dir>");
        System.err.println("  decompile         --nonfree <dir> --out <sourcesDir>"
                + " [--library client] [--slice a,b]");
        System.err.println("  deob              --nonfree <dir> --out <sourcesDir>"
                + " [--mappings <dir>] [--library client|loader] [--slice a,b]");
        System.err.println(
                "  recompile         --nonfree <dir> --out <buildDir>" + " [--mappings <dir>]");
        System.err.println("  validate-mappings --nonfree <dir> --mappings <dir>");
        System.err.println("  build             --nonfree <dir> --out <buildDir>"
                + " [--decompile] [--slice a,b]");
        System.err.println("  run               --nonfree <dir> [--out <buildDir>] [--recompiled]"
                + " [--mappings <dir>] [--host 127.0.0.1] [--port 43594]"
                + " [--codebase http://127.0.0.1:8000/] [--world 14] [--modewhere 0] [--lang 0]"
                + " [--renderer safe|sw3d|opengl] [--natives <dir>]"
                + " [--rsa-exponent <dec> --rsa-modulus <dec> | --preserve-rsa]");
    }
}
