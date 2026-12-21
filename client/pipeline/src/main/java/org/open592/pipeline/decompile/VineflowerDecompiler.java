package org.open592.pipeline.decompile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Manifest;
import org.jetbrains.java.decompiler.main.Fernflower;
import org.jetbrains.java.decompiler.main.extern.IContextSource;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.ClassPath;
import org.open592.pipeline.model.Library;
import org.open592.runtime.applet.CompatApplet;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.pack200.Pack200Archive;
import org.open592.runtime.platform.HostPlatform;

/**
 * Stage 4 decompiler executing pinned Vineflower 1.12.0 directly over in-memory transformed
 * bytecode and emitting deterministic UTF-8 Java sources into a configured directory.
 */
public final class VineflowerDecompiler {

    private final Logger logger;

    /**
     * Constructs a Vineflower decompiler with an optional structured logger.
     *
     * @param logger optional pipeline logger
     */
    public VineflowerDecompiler(Logger logger) {
        this.logger = logger;
    }

    /**
     * Decompiles classes from {@code libraryName} in {@code model} into {@code sourcesDir} using
     * pinned Vineflower 1.12.0 options.
     *
     * @param model bytecode model containing the target library
     * @param libraryName component library to decompile (for example {@code "client"})
     * @param sourcesDir destination directory receiving emitted {@code .java} files
     * @param options Vineflower options and optional class subset filter
     * @return decompilation summary including emitted files and error count
     * @throws IOException if creating output directories or writing source files fails
     */
    public DecompileResult decompile(BytecodeModel model, String libraryName, Path sourcesDir,
            DecompileOptions options) throws IOException {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(libraryName, "libraryName");
        Objects.requireNonNull(sourcesDir, "sourcesDir");
        Objects.requireNonNull(options, "options");

        Library targetLibrary = model.requireLibrary(libraryName);
        return decompileLibrary(targetLibrary, model.classPath(), sourcesDir, options);
    }

    /**
     * Decompiles all (or filtered) classes from {@code library} into {@code sourcesDir}.
     *
     * @param library component library to decompile
     * @param classPath class path used to serialize class bytecode
     * @param sourcesDir output directory for {@code .java} files
     * @param options Vineflower configuration options
     * @return decompilation summary
     * @throws IOException if directory creation or file writing fails
     */
    public DecompileResult decompileLibrary(Library library, ClassPath classPath, Path sourcesDir,
            DecompileOptions options) throws IOException {
        Objects.requireNonNull(library, "library");
        Objects.requireNonNull(sourcesDir, "sourcesDir");
        Objects.requireNonNull(options, "options");

        Path normalizedOut = sourcesDir.toAbsolutePath().normalize();
        Files.createDirectories(normalizedOut);

        Set<String> filter = options.includedClasses();
        Map<String, byte[]> sourceClasses = new TreeMap<>();
        Map<String, byte[]> contextLibraryClasses = new TreeMap<>();
        for (ClassEntry entry : library.entries()) {
            byte[] bytes = entry.toBytecode(classPath);
            if (filter.isEmpty() || filter.contains(entry.internalName())) {
                sourceClasses.put(entry.internalName(), bytes);
            } else {
                contextLibraryClasses.put(entry.internalName(), bytes);
            }
        }

        if (this.logger != null) {
            this.logger.info("decompile.start", "Starting Vineflower 1.12.0 decompilation.",
                    Map.of("library", library.name(), "source_classes", sourceClasses.size(),
                            "context_classes", contextLibraryClasses.size(), "output_dir",
                            normalizedOut.toString()));
        }

        long startNanos = System.nanoTime();
        AtomicInteger errorCounter = new AtomicInteger();
        List<String> errorMessages = Collections.synchronizedList(new ArrayList<>());
        DirectorySourceSaver saver = new DirectorySourceSaver(normalizedOut);
        BridgedFernflowerLogger vfLogger = new BridgedFernflowerLogger(this.logger, errorCounter,
                errorMessages);

        Fernflower engine = new Fernflower(saver, options.toVineflowerPreferences(), vfLogger);
        try {
            engine.addSource(new InMemoryContextSource(library.name(), sourceClasses));
            if (!contextLibraryClasses.isEmpty()) {
                engine.addLibrary(new InMemoryContextSource(library.name() + "-context",
                        contextLibraryClasses));
            }
            addRuntimeContextLibraries(engine, this.logger);
            engine.decompileContext();
        } finally {
            engine.clearContext();
        }

        long durationMillis = (System.nanoTime() - startNanos) / 1_000_000L;
        List<Path> emittedFiles = saver.emittedFiles();

        if (this.logger != null) {
            this.logger.info("decompile.complete", "Completed Vineflower 1.12.0 decompilation.",
                    Map.of("library", library.name(), "emitted_files", emittedFiles.size(),
                            "error_count", errorCounter.get(), "duration_ms", durationMillis));
        }
        return new DecompileResult(normalizedOut, emittedFiles.size(), errorCounter.get(),
                emittedFiles, durationMillis);
    }

    private static void addRuntimeContextLibraries(Fernflower engine, Logger logger) {
        Set<File> locations = new LinkedHashSet<>();
        addCodeSourceFile(CompatApplet.class, locations, logger);
        addCodeSourceFile(HostPlatform.class, locations, logger);
        addCodeSourceFile(Logger.class, locations, logger);
        addCodeSourceFile(Pack200Archive.class, locations, logger);
        for (File location : locations) {
            if (location.exists()) {
                engine.addLibrary(location);
            }
        }
    }

    private static void addCodeSourceFile(Class<?> type, Set<File> locations, Logger logger) {
        CodeSource codeSource = type.getProtectionDomain().getCodeSource();
        if (codeSource == null || codeSource.getLocation() == null) {
            return;
        }
        try {
            locations.add(Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize()
                    .toFile());
        } catch (URISyntaxException | IllegalArgumentException exception) {
            if (logger != null) {
                logger.warn("decompile.context.unresolved",
                        "Skipped non-filesystem runtime context location during decompilation.",
                        Map.of("type", type.getName(), "reason",
                                exception.getMessage() != null ? exception.getMessage() : ""));
            }
        }
    }

    private static final class InMemoryContextSource implements IContextSource {

        private final String name;
        private final Map<String, byte[]> classes;

        private InMemoryContextSource(String name, Map<String, byte[]> classes) {
            this.name = name;
            this.classes = classes;
        }

        @Override
        public String getName() {
            return this.name;
        }

        @Override
        public Entries getEntries() {
            List<Entry> classEntries = new ArrayList<>(this.classes.size());
            for (String internalName : this.classes.keySet()) {
                classEntries.add(Entry.atBase(internalName));
            }
            return new Entries(classEntries, List.of(), List.of());
        }

        @Override
        public InputStream getInputStream(String resource) {
            String key = resource.endsWith(CLASS_SUFFIX)
                    ? resource.substring(0, resource.length() - CLASS_SUFFIX.length())
                    : resource;
            byte[] bytes = this.classes.get(key);
            return bytes != null ? new ByteArrayInputStream(bytes) : null;
        }

        @Override
        public IOutputSink createOutputSink(IResultSaver saver) {
            return new IOutputSink() {
                @Override
                public void begin() {
                    saver.saveFolder("");
                }

                @Override
                public void acceptClass(String qualifiedName, String fileName, String content,
                        int[] mapping) {
                    saver.saveClassFile("", qualifiedName, fileName, content, mapping);
                }

                @Override
                public void acceptDirectory(String directory) {
                    saver.saveFolder(directory);
                }

                @Override
                public void acceptOther(String path) {
                }

                @Override
                public void close() {
                }
            };
        }
    }

    private static final class DirectorySourceSaver implements IResultSaver {

        private final Path outputRoot;
        private final List<Path> emitted = Collections.synchronizedList(new ArrayList<>());

        private DirectorySourceSaver(Path outputRoot) {
            this.outputRoot = outputRoot;
        }

        private List<Path> emittedFiles() {
            List<Path> sorted = new ArrayList<>(this.emitted);
            Collections.sort(sorted);
            return List.copyOf(sorted);
        }

        @Override
        public void saveFolder(String path) {
            if (path == null || path.isEmpty()) {
                return;
            }
            Path resolved = this.outputRoot.resolve(path).normalize();
            if (!resolved.startsWith(this.outputRoot)) {
                throw new IllegalArgumentException("Unsafe output directory path: " + path);
            }
            try {
                Files.createDirectories(resolved);
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }

        @Override
        public void copyFile(String source, String path, String entryName) {
        }

        @Override
        public void saveClassFile(String path, String qualifiedName, String entryName,
                String content, int[] mapping) {
            if (content == null) {
                return;
            }
            String relativeFile = qualifiedName.replace('\\', '/') + ".java";
            Path destination = this.outputRoot.resolve(relativeFile).normalize();
            if (!destination.startsWith(this.outputRoot)) {
                throw new IllegalArgumentException("Unsafe output class file: " + qualifiedName);
            }
            try {
                Path parent = destination.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(destination, content, StandardCharsets.UTF_8);
                this.emitted.add(destination);
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }

        @Override
        public void createArchive(String path, String archiveName, Manifest manifest) {
        }

        @Override
        public void saveDirEntry(String path, String archiveName, String entryName) {
        }

        @Override
        public void copyEntry(String source, String path, String archiveName, String entry) {
        }

        @Override
        public void saveClassEntry(String path, String archiveName, String qualifiedName,
                String entryName, String content) {
            saveClassFile(path, qualifiedName, entryName, content, null);
        }

        @Override
        public void closeArchive(String path, String archiveName) {
        }
    }

    private static final class BridgedFernflowerLogger extends IFernflowerLogger {

        private final Logger logger;
        private final AtomicInteger errors;
        private final List<String> errorMessages;

        private BridgedFernflowerLogger(Logger logger, AtomicInteger errors,
                List<String> errorMessages) {
            this.logger = logger;
            this.errors = errors;
            this.errorMessages = errorMessages;
        }

        @Override
        public void writeMessage(String message, Severity severity) {
            writeMessage(message, severity, null);
        }

        @Override
        public void writeMessage(String message, Severity severity, Throwable throwable) {
            if (severity == Severity.ERROR) {
                this.errors.incrementAndGet();
                this.errorMessages.add(throwable != null ? message + ": " + throwable : message);
                if (this.logger != null) {
                    this.logger.error("decompile.vineflower.error", message, throwable, Map.of());
                }
            } else if (severity == Severity.WARN && this.logger != null) {
                this.logger.warn("decompile.vineflower.warn", message, Map.of());
            }
        }
    }
}
