package org.open592.pipeline.decompile;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.ClassPath;
import org.open592.pipeline.model.Library;
import org.open592.runtime.applet.CompatApplet;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.pack200.Pack200Archive;
import org.open592.runtime.platform.HostPlatform;

/**
 * Stage 6 JDK 27 compiler and deterministic JAR packager for transformed bytecode and emitted Java
 * sources.
 */
public final class SourceCompiler {

    private static final String TARGET_RELEASE = "27";

    private final Logger logger;

    /**
     * Constructs a compiler helper with an optional structured logger.
     *
     * @param logger optional pipeline logger
     */
    public SourceCompiler(Logger logger) {
        this.logger = logger;
    }

    /**
     * Compiles all {@code .java} files under {@code sourcesDir} into {@code outputClassesDir}
     * targeting JDK 27 with Open592 clean-room runtime modules automatically on the compile
     * classpath.
     *
     * @param sourcesDir directory containing Java source files
     * @param outputClassesDir destination directory for compiled {@code .class} files
     * @param extraClasspath additional directories or JARs placed on the compile classpath
     * @return structured compilation result
     * @throws IOException if scanning sources or creating output directories fails
     */
    public CompileResult compileDirectory(Path sourcesDir, Path outputClassesDir,
            List<Path> extraClasspath) throws IOException {
        Objects.requireNonNull(sourcesDir, "sourcesDir");
        Objects.requireNonNull(outputClassesDir, "outputClassesDir");
        Objects.requireNonNull(extraClasspath, "extraClasspath");

        List<Path> sourceFiles = findJavaSources(sourcesDir);
        return compileFiles(sourceFiles, outputClassesDir, extraClasspath);
    }

    /**
     * Compiles an explicit list of Java source files targeting JDK 27.
     *
     * @param sourceFiles Java source files to compile
     * @param outputClassesDir destination directory for compiled {@code .class} files
     * @param extraClasspath additional classpath directories or JARs
     * @return structured compilation result
     * @throws IOException if creating output directories or closing the file manager fails
     */
    public CompileResult compileFiles(List<Path> sourceFiles, Path outputClassesDir,
            List<Path> extraClasspath) throws IOException {
        Objects.requireNonNull(sourceFiles, "sourceFiles");
        Objects.requireNonNull(outputClassesDir, "outputClassesDir");
        Objects.requireNonNull(extraClasspath, "extraClasspath");

        Path normalizedOutput = outputClassesDir.toAbsolutePath().normalize();
        Files.createDirectories(normalizedOutput);

        if (sourceFiles.isEmpty()) {
            return new CompileResult(true, 0, 0, 0, List.of(), normalizedOutput);
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException(
                    "System JavaCompiler unavailable; run with a full JDK 27 toolchain.");
        }

        DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        List<String> options = new ArrayList<>();
        options.add("--release");
        options.add(TARGET_RELEASE);
        options.add("-encoding");
        options.add("UTF-8");
        options.add("-proc:none");
        options.add("-d");
        options.add(normalizedOutput.toString());

        String classpathString = buildClasspathString(extraClasspath);
        if (!classpathString.isEmpty()) {
            options.add("-classpath");
            options.add(classpathString);
        }

        boolean compiledOk;
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(collector,
                Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager
                    .getJavaFileObjectsFromPaths(sourceFiles);
            JavaCompiler.CompilationTask task = compiler.getTask(null, fileManager, collector,
                    options, null, units);
            compiledOk = Boolean.TRUE.equals(task.call());
        }

        List<String> formattedDiagnostics = new ArrayList<>();
        int errors = 0;
        int warnings = 0;
        for (Diagnostic<? extends JavaFileObject> diagnostic : collector.getDiagnostics()) {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                errors++;
            } else if (diagnostic.getKind() == Diagnostic.Kind.WARNING
                    || diagnostic.getKind() == Diagnostic.Kind.MANDATORY_WARNING) {
                warnings++;
            }
            formattedDiagnostics.add(formatDiagnostic(diagnostic));
        }

        if (this.logger != null) {
            this.logger.info("compile.complete", "Completed JDK 27 source compilation.",
                    Map.of("success", compiledOk, "source_files", sourceFiles.size(), "errors",
                            errors, "warnings", warnings, "output_dir",
                            normalizedOutput.toString()));
        }
        return new CompileResult(compiledOk && errors == 0, sourceFiles.size(), errors, warnings,
                formattedDiagnostics, normalizedOutput);
    }

    /**
     * Writes all classes of a transformed {@link Library} directly into a deterministic JAR archive
     * with sorted entries and fixed epoch timestamps.
     *
     * @param library transformed component library
     * @param classPath class path used during bytecode serialization
     * @param outputJar destination JAR file path
     * @param mainClass optional {@code Main-Class} manifest attribute, or {@code null}
     * @return normalized destination JAR path
     * @throws IOException if writing the JAR fails
     */
    public Path writeLibraryJar(Library library, ClassPath classPath, Path outputJar,
            String mainClass) throws IOException {
        Objects.requireNonNull(library, "library");
        Objects.requireNonNull(outputJar, "outputJar");

        Path normalizedJar = outputJar.toAbsolutePath().normalize();
        Path parent = normalizedJar.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Manifest manifest = createManifest(mainClass);
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(normalizedJar),
                manifest)) {
            for (ClassEntry entry : library.entries()) {
                JarEntry jarEntry = new JarEntry(entry.internalName() + ".class");
                jarEntry.setTime(0L);
                jar.putNextEntry(jarEntry);
                jar.write(entry.toBytecode(classPath));
                jar.closeEntry();
            }
        }

        if (this.logger != null) {
            this.logger.info("package.jar.written", "Wrote deterministic transformed library JAR.",
                    Map.of("library", library.name(), "class_count", library.size(), "jar",
                            normalizedJar.toString()));
        }
        return normalizedJar;
    }

    /**
     * Packages all compiled {@code .class} files from {@code classesDir} into a deterministic JAR
     * archive.
     *
     * @param classesDir root directory of compiled class files
     * @param outputJar destination JAR file path
     * @param mainClass optional {@code Main-Class} attribute, or {@code null}
     * @return normalized destination JAR path
     * @throws IOException if scanning or writing fails
     */
    public Path packageClassesJar(Path classesDir, Path outputJar, String mainClass)
            throws IOException {
        Objects.requireNonNull(classesDir, "classesDir");
        Objects.requireNonNull(outputJar, "outputJar");

        Path normalizedClasses = classesDir.toAbsolutePath().normalize();
        Path normalizedJar = outputJar.toAbsolutePath().normalize();
        Path parent = normalizedJar.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        List<Path> classFiles;
        try (Stream<Path> walk = Files.walk(normalizedClasses)) {
            classFiles = walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".class")).sorted()
                    .toList();
        }

        Manifest manifest = createManifest(mainClass);
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(normalizedJar),
                manifest)) {
            for (Path classFile : classFiles) {
                String relative = normalizedClasses.relativize(classFile).toString().replace('\\',
                        '/');
                JarEntry jarEntry = new JarEntry(relative);
                jarEntry.setTime(0L);
                jar.putNextEntry(jarEntry);
                jar.write(Files.readAllBytes(classFile));
                jar.closeEntry();
            }
        }
        return normalizedJar;
    }

    private static List<Path> findJavaSources(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<Path> found = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".java"))
                    .forEach(found::add);
        }
        Collections.sort(found);
        return List.copyOf(found);
    }

    private String buildClasspathString(List<Path> extraClasspath) {
        Set<String> entries = new LinkedHashSet<>();
        addCodeSource(CompatApplet.class, entries);
        addCodeSource(HostPlatform.class, entries);
        addCodeSource(Logger.class, entries);
        addCodeSource(Pack200Archive.class, entries);
        for (Path extra : extraClasspath) {
            if (extra != null) {
                entries.add(extra.toAbsolutePath().normalize().toString());
            }
        }
        return String.join(File.pathSeparator, entries);
    }

    private void addCodeSource(Class<?> type, Set<String> entries) {
        CodeSource codeSource = type.getProtectionDomain().getCodeSource();
        if (codeSource == null || codeSource.getLocation() == null) {
            return;
        }
        try {
            entries.add(Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize()
                    .toString());
        } catch (URISyntaxException | IllegalArgumentException exception) {
            if (this.logger != null) {
                this.logger.warn("compile.classpath.unresolved",
                        "Skipped non-filesystem code source location while building classpath.",
                        Map.of("type", type.getName(), "reason",
                                exception.getMessage() != null ? exception.getMessage() : ""));
            }
        }
    }

    private static Manifest createManifest(String mainClass) {
        Manifest manifest = new Manifest();
        Attributes attributes = manifest.getMainAttributes();
        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (mainClass != null && !mainClass.isBlank()) {
            attributes.put(Attributes.Name.MAIN_CLASS, mainClass.trim());
        }
        return manifest;
    }

    private static String formatDiagnostic(Diagnostic<? extends JavaFileObject> diagnostic) {
        String source = diagnostic.getSource() != null
                ? diagnostic.getSource().getName()
                : "<none>";
        return diagnostic.getKind() + " " + source + ":" + diagnostic.getLineNumber() + ":"
                + diagnostic.getColumnNumber() + " " + diagnostic.getMessage(Locale.ROOT);
    }
}
