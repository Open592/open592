package org.open592.pipeline.mapping;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.open592.pipeline.model.BytecodeModel;

/**
 * Multi-library mapping repository loaded from {@code client/mappings/} (for example
 * {@code client.yaml} and {@code signlink.yaml}), keeping shared SignLink ABI types synchronized
 * across {@code client}, {@code loader}, and {@code signlink}.
 */
public final class MappingRepository {

    /** Shared SignLink ABI classes synchronized between {@code client} and {@code loader}. */
    public static final Set<String> SHARED_SIGNLINK_CLASSES = Set.of("et", "of", "qn", "qt", "rp");

    private final Map<String, MappingSet> setsByLibrary;

    private MappingRepository(Map<String, MappingSet> setsByLibrary) {
        this.setsByLibrary = Collections.unmodifiableMap(new TreeMap<>(setsByLibrary));
    }

    /**
     * Creates an empty mapping repository.
     *
     * @return empty repository
     */
    public static MappingRepository empty() {
        return new MappingRepository(Map.of());
    }

    /**
     * Creates a repository containing a single library's {@link MappingSet}.
     *
     * @param mappingSet library mapping set
     * @return repository wrapping {@code mappingSet}
     */
    public static MappingRepository of(MappingSet mappingSet) {
        Objects.requireNonNull(mappingSet, "mappingSet");
        return new MappingRepository(Map.of(mappingSet.library(), mappingSet));
    }

    /**
     * Creates a repository from explicit per-library mapping sets.
     *
     * @param sets mapping sets keyed by component library name
     * @return immutable repository
     */
    public static MappingRepository of(Map<String, MappingSet> sets) {
        Objects.requireNonNull(sets, "sets");
        return new MappingRepository(sets);
    }

    /**
     * Loads {@code client.yaml} and {@code signlink.yaml} (plus any other {@code <library>.yaml}
     * files present) from {@code mappingsDir}.
     *
     * @param mappingsDir directory containing YAML mapping files
     * @return loaded mapping repository
     * @throws IOException if directory reading or YAML parsing fails
     */
    public static MappingRepository loadDirectory(Path mappingsDir) throws IOException {
        Objects.requireNonNull(mappingsDir, "mappingsDir");
        Path normalized = mappingsDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized)) {
            throw new IOException("Mappings directory does not exist: " + normalized);
        }

        Map<String, MappingSet> loaded = new TreeMap<>();
        Path clientYaml = normalized.resolve("client.yaml");
        if (Files.isRegularFile(clientYaml)) {
            MappingSet set = MappingSet.loadYaml(clientYaml, BytecodeModel.LIB_CLIENT);
            loaded.put(set.library(), set);
        }
        Path signlinkYaml = normalized.resolve("signlink.yaml");
        if (Files.isRegularFile(signlinkYaml)) {
            MappingSet set = MappingSet.loadYaml(signlinkYaml, BytecodeModel.LIB_SIGNLINK);
            loaded.put(set.library(), set);
        }
        return new MappingRepository(loaded);
    }

    /**
     * Returns all loaded library mapping sets keyed by library name.
     *
     * @return immutable sorted map
     */
    public Map<String, MappingSet> sets() {
        return this.setsByLibrary;
    }

    /**
     * Looks up the mapping set for {@code libraryName}.
     *
     * @param libraryName component library identifier
     * @return optional mapping set
     */
    public Optional<MappingSet> find(String libraryName) {
        return Optional.ofNullable(this.setsByLibrary.get(libraryName));
    }

    /**
     * Resolves the effective mapping set for {@code libraryName}, automatically propagating shared
     * SignLink ABI class mappings between {@code client}, {@code signlink}, and {@code loader}.
     *
     * @param libraryName component library identifier
     * @return effective mapping set (empty when unmapped)
     */
    public MappingSet effectiveForLibrary(String libraryName) {
        if (BytecodeModel.LIB_LOADER.equals(libraryName)) {
            MappingSet loaderDirect = this.setsByLibrary.get(BytecodeModel.LIB_LOADER);
            MappingSet signlink = this.setsByLibrary.get(BytecodeModel.LIB_SIGNLINK);
            MappingSet base = signlink != null
                    ? rebindLibrary(signlink, BytecodeModel.LIB_LOADER)
                    : MappingSet.empty(BytecodeModel.LIB_LOADER);
            return loaderDirect != null ? base.merge(loaderDirect) : base;
        }

        MappingSet direct = this.setsByLibrary.getOrDefault(libraryName,
                MappingSet.empty(libraryName));
        if (BytecodeModel.LIB_CLIENT.equals(libraryName)) {
            MappingSet signlink = this.setsByLibrary.get(BytecodeModel.LIB_SIGNLINK);
            if (signlink != null) {
                MappingSet.Builder merged = direct.toBuilder();
                for (String sharedClass : SHARED_SIGNLINK_CLASSES) {
                    if (direct.findClass(sharedClass).isEmpty()) {
                        signlink.findClass(sharedClass).ifPresent(merged::putClass);
                    }
                }
                return merged.build();
            }
        }
        if (BytecodeModel.LIB_SIGNLINK.equals(libraryName)) {
            MappingSet client = this.setsByLibrary.get(BytecodeModel.LIB_CLIENT);
            if (client != null) {
                MappingSet.Builder merged = direct.toBuilder();
                for (String sharedClass : SHARED_SIGNLINK_CLASSES) {
                    if (direct.findClass(sharedClass).isEmpty()) {
                        client.findClass(sharedClass).ifPresent(merged::putClass);
                    }
                }
                return merged.build();
            }
        }
        return direct;
    }

    /**
     * Reports whether every contained mapping set is empty.
     *
     * @return {@code true} if no mappings exist
     */
    public boolean isEmpty() {
        for (MappingSet set : this.setsByLibrary.values()) {
            if (!set.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Resolves the mapped internal name for a shared SignLink class (such as {@code "et"}) when
     * mapped, or returns {@code originalName} if unmapped.
     *
     * @param originalName original SignLink class name
     * @return mapped internal name or {@code originalName}
     */
    public String resolveSignLinkClassName(String originalName) {
        MappingSet signlink = effectiveForLibrary(BytecodeModel.LIB_SIGNLINK);
        return signlink.findClass(originalName).map(MappingSet.ClassMapping::mappedName)
                .orElse(originalName);
    }

    private static MappingSet rebindLibrary(MappingSet source, String targetLibrary) {
        MappingSet.Builder builder = MappingSet.builder(targetLibrary);
        for (MappingSet.ClassMapping cm : source.classes().values()) {
            builder.putClass(cm);
        }
        for (MappingSet.FieldMapping fm : source.fields().values()) {
            builder.putField(fm);
        }
        for (MappingSet.MethodMapping mm : source.methods().values()) {
            builder.putMethod(mm);
        }
        return builder.build();
    }
}
