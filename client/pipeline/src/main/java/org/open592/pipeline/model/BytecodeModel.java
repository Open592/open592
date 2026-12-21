package org.open592.pipeline.model;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.open592.pipeline.stage0.ContainerReader;
import org.open592.pipeline.stage0.Pack200Decoder;
import org.open592.pipeline.stage0.VerifiedCorpus;
import org.open592.runtime.logging.Logger;

/**
 * Stage 1–2 multi-component bytecode model holding isolated revision 592 component libraries
 * ({@code client}, {@code loader}, {@code signlink}, {@code unpack}, {@code unpackclass},
 * {@code appletviewer}).
 */
public final class BytecodeModel {

    /** Component library name for the 537-class game client. */
    public static final String LIB_CLIENT = "client";

    /** Component library name for the revision 592 loader. */
    public static final String LIB_LOADER = "loader";

    /** Component library name for the shared SignLink package ({@code et/of/qn/qt/rp}). */
    public static final String LIB_SIGNLINK = "signlink";

    /** Component library name for the isolated {@code unpack} API class. */
    public static final String LIB_UNPACK = "unpack";

    /** Component library name for the 20-class Jagex JS5/class decoder. */
    public static final String LIB_UNPACKCLASS = "unpackclass";

    /** Component library name for the 26-class desktop applet viewer. */
    public static final String LIB_APPLETVIEWER = "appletviewer";

    private static final Set<String> SIGNLINK_CLASSES = Set.of("et", "of", "qn", "qt", "rp");

    private final ClassPath classPath;

    /**
     * Constructs a bytecode model backed by an explicit {@link ClassPath}.
     *
     * @param classPath backing multi-component class path
     */
    public BytecodeModel(ClassPath classPath) {
        this.classPath = Objects.requireNonNull(classPath, "classPath");
    }

    /**
     * Creates an empty bytecode model.
     *
     * @return empty model
     */
    public static BytecodeModel empty() {
        return new BytecodeModel(new ClassPath());
    }

    /**
     * Creates a bytecode model containing a single component library.
     *
     * @param library initial library
     * @return model containing {@code library}
     */
    public static BytecodeModel fromLibrary(Library library) {
        ClassPath path = new ClassPath();
        path.addLibrary(library);
        return new BytecodeModel(path);
    }

    /**
     * Loads all six revision 592 components from a Stage 0 {@link VerifiedCorpus} with
     * {@code library!name} isolation.
     *
     * @param corpus SHA-256-verified revision 592 corpus
     * @param reader Stage 0 bounded container reader
     * @param optionalPack200Decoder optional Pack200 decoder, or {@code null} for verified JAR
     *            fallback
     * @param logger optional structured logger
     * @return loaded multi-component bytecode model
     * @throws IOException if reading any corpus archive fails
     */
    public static BytecodeModel loadFromCorpus(VerifiedCorpus corpus, ContainerReader reader,
            Pack200Decoder optionalPack200Decoder, Logger logger) throws IOException {
        Objects.requireNonNull(corpus, "corpus");
        Objects.requireNonNull(reader, "reader");

        ClassPath path = new ClassPath();

        Map<String, byte[]> clientBytes = reader.readClientClasses(corpus, optionalPack200Decoder);
        path.addLibrary(Library.fromBytecodeMap(LIB_CLIENT, clientBytes));

        Path loaderJar = corpus.require(VerifiedCorpus.LOADER_JAR).absolutePath();
        Map<String, byte[]> loaderBytes = reader.readJarClasses(loaderJar);
        path.addLibrary(Library.fromBytecodeMap(LIB_LOADER, loaderBytes));

        Map<String, byte[]> signlinkBytes = new TreeMap<>();
        for (String signlinkClass : SIGNLINK_CLASSES) {
            byte[] bytes = loaderBytes.get(signlinkClass);
            if (bytes != null) {
                signlinkBytes.put(signlinkClass, bytes);
            }
        }
        path.addLibrary(Library.fromBytecodeMap(LIB_SIGNLINK, signlinkBytes));

        Map<String, byte[]> unpackBytes = new TreeMap<>();
        byte[] unpackClass = loaderBytes.get("unpack");
        if (unpackClass != null) {
            unpackBytes.put("unpack", unpackClass);
        }
        path.addLibrary(Library.fromBytecodeMap(LIB_UNPACK, unpackBytes));

        Path unpackClassPack = corpus.require(VerifiedCorpus.UNPACKCLASS_PACK).absolutePath();
        path.addLibrary(
                Library.fromBytecodeMap(LIB_UNPACKCLASS, reader.readJarClasses(unpackClassPack)));

        Path viewerJar = corpus.require(VerifiedCorpus.APPLETVIEWER_JAR).absolutePath();
        path.addLibrary(
                Library.fromBytecodeMap(LIB_APPLETVIEWER, reader.readJarClasses(viewerJar)));

        BytecodeModel model = new BytecodeModel(path);
        if (logger != null) {
            logger.info("model.loaded", "Loaded revision 592 multi-component bytecode model.",
                    Map.of("client_classes", model.requireLibrary(LIB_CLIENT).size(),
                            "loader_classes", model.requireLibrary(LIB_LOADER).size(),
                            "signlink_classes", model.requireLibrary(LIB_SIGNLINK).size(),
                            "unpack_classes", model.requireLibrary(LIB_UNPACK).size(),
                            "unpackclass_classes", model.requireLibrary(LIB_UNPACKCLASS).size(),
                            "appletviewer_classes", model.requireLibrary(LIB_APPLETVIEWER).size()));
        }
        return model;
    }

    /**
     * Returns the backing {@link ClassPath}.
     *
     * @return class path
     */
    public ClassPath classPath() {
        return this.classPath;
    }

    /**
     * Registers or replaces a component library in this model.
     *
     * @param library component library
     */
    public void addLibrary(Library library) {
        this.classPath.addLibrary(library);
    }

    /**
     * Looks up a component library by name.
     *
     * @param libraryName component library identifier
     * @return optional library
     */
    public Optional<Library> findLibrary(String libraryName) {
        return this.classPath.findLibrary(libraryName);
    }

    /**
     * Requires a component library to exist.
     *
     * @param libraryName component library identifier
     * @return matching library
     */
    public Library requireLibrary(String libraryName) {
        return this.classPath.requireLibrary(libraryName);
    }

    /**
     * Returns all component libraries in registration order.
     *
     * @return registered libraries
     */
    public Collection<Library> libraries() {
        return this.classPath.libraries();
    }

    /**
     * Looks up a class by qualified {@code library!internalName} identifier.
     *
     * @param qualifiedId qualified identifier
     * @return optional matching class entry
     */
    public Optional<ClassEntry> findQualified(String qualifiedId) {
        return this.classPath.findQualified(qualifiedId);
    }

    /**
     * Returns the total number of class entries across all registered libraries.
     *
     * @return aggregate class count
     */
    public int totalClassCount() {
        int total = 0;
        for (Library library : this.classPath.libraries()) {
            total += library.size();
        }
        return total;
    }

    /**
     * Produces a deep independent clone of all libraries and classes in this model.
     *
     * @return deep copy of this model
     */
    public BytecodeModel copy() {
        ClassPath clonedPath = new ClassPath();
        for (Library library : this.classPath.libraries()) {
            clonedPath.addLibrary(library.copy(this.classPath));
        }
        return new BytecodeModel(clonedPath);
    }

    /**
     * Returns all standard component library identifiers in canonical order.
     *
     * @return standard component library names
     */
    public static List<String> standardLibraryNames() {
        return List.of(LIB_CLIENT, LIB_LOADER, LIB_SIGNLINK, LIB_UNPACK, LIB_UNPACKCLASS,
                LIB_APPLETVIEWER);
    }
}
