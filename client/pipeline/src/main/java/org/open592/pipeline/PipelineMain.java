package org.open592.pipeline;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import org.open592.pipeline.decompile.DecompileOptions;
import org.open592.pipeline.decompile.DecompileResult;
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

    private static void runBuild(PipelineRunner runner, Map<String, String> flags, Logger logger)
            throws IOException {
        Path nonfreeRoot = requirePathFlag(flags, "--nonfree");
        Path outDir = Path.of(flags.getOrDefault("--out", "build/open592-client"));
        boolean emitSources = flags.containsKey("--decompile");
        ClientLaunchConfig config = buildLaunchConfig(flags);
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
        Path outDir = Path.of(flags.getOrDefault("--out", "build/open592-client"));
        ClientLaunchConfig config = buildLaunchConfig(flags);
        PipelineReport report = runner.build(nonfreeRoot, outDir, config, false, null);

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        DesktopAppletHost host = runner.launchClient(report.clientJarPath(), config,
                shutdownLatch::countDown);
        try {
            logger.info("cli.run.launched", "Revision 592 client host active.", Map.of("client_jar",
                    report.clientJarPath().toString(), "state", host.state().name()));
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

    private static ClientLaunchConfig buildLaunchConfig(Map<String, String> flags) {
        ClientLaunchConfig.Builder builder = ClientLaunchConfig.builder();
        if (flags.containsKey("--host")) {
            builder.gameHost(flags.get("--host"));
        }
        if (flags.containsKey("--port")) {
            int port = Integer.parseInt(flags.get("--port"));
            builder.gamePort(port).js5Port(port);
        }
        if (flags.containsKey("--js5-port")) {
            builder.js5Port(Integer.parseInt(flags.get("--js5-port")));
        }
        if (flags.containsKey("--codebase")) {
            builder.codebase(URI.create(flags.get("--codebase")));
        }
        if (flags.containsKey("--world")) {
            builder.worldId(Integer.parseInt(flags.get("--world")));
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

    private static void printUsage() {
        System.err.println("Usage: PipelineMain <verify|decompile|build|run> [options]");
        System.err.println("  verify    --nonfree <dir>");
        System.err.println(
                "  decompile --nonfree <dir> --out <sourcesDir> [--library client] [--slice a,b]");
        System.err.println(
                "  build     --nonfree <dir> --out <buildDir> [--decompile] [--slice a,b]");
        System.err.println(
                "  run       --nonfree <dir> [--out <buildDir>] [--host 127.0.0.1] [--port 43594]"
                        + " [--codebase http://127.0.0.1:8000/] [--world 14] [--lang 0]"
                        + " [--renderer safe|sw3d|opengl] [--natives <dir>]"
                        + " [--rsa-exponent <dec> --rsa-modulus <dec> | --preserve-rsa]");
    }
}
