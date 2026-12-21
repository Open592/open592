package org.open592.pipeline.stage0;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.pack200.Pack200Archive;

/**
 * Bounded Stage 0 container reader supporting JAR/ZIP archives, pluggable Pack200 stripped-GZIP
 * streams, and isolated revision 592 JS5/unpackclass archives.
 */
public final class ContainerReader {

    /** Maximum number of archive entries accepted from a single container. */
    public static final int MAX_ENTRIES = 4096;

    /** Maximum size in bytes permitted for a single decompressed class entry (16 MiB). */
    public static final int MAX_CLASS_BYTES = 16 * 1024 * 1024;

    /** Maximum aggregate decompressed bytecode bytes permitted per container (64 MiB). */
    public static final long MAX_TOTAL_BYTES = 64L * 1024L * 1024L;

    private static final int CLASS_MAGIC = 0xCAFEBABE;

    private final Logger logger;

    /**
     * Constructs a container reader with an optional structured logger.
     *
     * @param logger structured pipeline logger, or {@code null}
     */
    public ContainerReader(Logger logger) {
        this.logger = logger;
    }

    /**
     * Reads all {@code .class} entries from a JAR, ZIP, or revision 592 {@code .pack} ZIP container
     * with strict zip-bomb bounds, duplicate rejection, and {@code 0xCAFEBABE} magic checks.
     *
     * @param archivePath path to a JAR or ZIP archive
     * @return sorted map of internal class names (without {@code .class}) to raw class bytes
     * @throws IOException if reading fails or security/size bounds are violated
     */
    public Map<String, byte[]> readJarClasses(Path archivePath) throws IOException {
        Objects.requireNonNull(archivePath, "archivePath");
        Map<String, byte[]> classes = new TreeMap<>();
        int entryCount = 0;
        long totalBytes = 0L;

        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archivePath))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ENTRIES) {
                    throw new IOException("Archive exceeded maximum entry count (" + MAX_ENTRIES
                            + "): " + archivePath);
                }
                String entryName = validateEntryName(entry.getName());
                if (entry.isDirectory() || !entryName.endsWith(".class")) {
                    zip.closeEntry();
                    continue;
                }
                String internalName = entryName.substring(0,
                        entryName.length() - ".class".length());
                if (classes.containsKey(internalName)) {
                    throw new IOException(
                            "Duplicate class entry '" + internalName + "' in " + archivePath);
                }
                byte[] classBytes = readBoundedEntry(zip, entryName);
                totalBytes += classBytes.length;
                if (totalBytes > MAX_TOTAL_BYTES) {
                    throw new IOException("Archive exceeded maximum aggregate bytecode size ("
                            + MAX_TOTAL_BYTES + " bytes): " + archivePath);
                }
                validateClassMagic(internalName, classBytes);
                classes.put(internalName, classBytes);
                zip.closeEntry();
            }
        }

        if (this.logger != null) {
            this.logger.info("container.jar.read", "Read class entries from JAR/ZIP container.",
                    Map.of("path", archivePath.getFileName().toString(), "class_count",
                            classes.size(), "total_bytes", totalBytes));
        }
        return Collections.unmodifiableMap(classes);
    }

    /**
     * Reads classes from a revision 592 header-stripped GZIP Pack200 archive using the supplied
     * {@link Pack200Decoder}, validating GZIP framing, {@code 0xCAFED00D} magic, entry bounds, and
     * {@code 0xCAFEBABE} class headers.
     *
     * @param pack200Path path to {@code runescape_314604542.pack200}
     * @param decoder pluggable Pack200 decoder implementation
     * @return sorted map of internal class names to raw class bytes
     * @throws IOException if GZIP validation, decoding, or class checks fail
     */
    public Map<String, byte[]> readPack200Classes(Path pack200Path, Pack200Decoder decoder)
            throws IOException {
        Objects.requireNonNull(pack200Path, "pack200Path");
        Objects.requireNonNull(decoder, "decoder");

        byte[] rawPayload = Files.readAllBytes(pack200Path);
        byte[] unwrapped = Pack200Archive.unwrapStrippedGzip(rawPayload);
        Map<String, byte[]> decoded = decoder.decodeStrippedGzip(rawPayload);
        Map<String, byte[]> validated = validateDecodedClassMap(decoded, pack200Path.toString());

        if (this.logger != null) {
            this.logger.info("container.pack200.read",
                    "Decoded classes from stripped-GZIP Pack200 container.",
                    Map.of("path", pack200Path.getFileName().toString(), "pack200_bytes",
                            unwrapped.length, "class_count", validated.size()));
        }
        return validated;
    }

    /**
     * Reads classes from the revision 592 Jagex JS5 container using an isolated class loader
     * containing only {@code unpackclass_-1911426584.pack} and {@code unpack.class} from
     * {@code loader.jar} so obfuscated class names never collide with loader classes.
     *
     * @param js5Path path to {@code runescape_-682932437.js5}
     * @param unpackClassPackPath path to {@code unpackclass_-1911426584.pack}
     * @param loaderJarPath path to {@code loader.jar} containing {@code unpack.class}
     * @param expectedInternalNames canonical internal class names to extract
     * @return sorted map of internal class names to raw class bytes
     * @throws IOException if isolated decoding or validation fails
     */
    public Map<String, byte[]> readJs5Classes(Path js5Path, Path unpackClassPackPath,
            Path loaderJarPath, Collection<String> expectedInternalNames) throws IOException {
        Objects.requireNonNull(js5Path, "js5Path");
        Objects.requireNonNull(unpackClassPackPath, "unpackClassPackPath");
        Objects.requireNonNull(loaderJarPath, "loaderJarPath");
        Objects.requireNonNull(expectedInternalNames, "expectedInternalNames");

        Map<String, byte[]> loaderClasses = readJarClasses(loaderJarPath);
        byte[] unpackClassBytes = loaderClasses.get("unpack");
        if (unpackClassBytes == null) {
            throw new IOException("Required unpack.class missing from " + loaderJarPath);
        }

        Path tempApiJar = Files.createTempFile("open592-unpack-api-", ".jar");
        try {
            try (JarOutputStream apiJar = new JarOutputStream(Files.newOutputStream(tempApiJar))) {
                apiJar.putNextEntry(new JarEntry("unpack.class"));
                apiJar.write(unpackClassBytes);
                apiJar.closeEntry();
            }

            byte[] js5Bytes = Files.readAllBytes(js5Path);
            Map<String, byte[]> extracted = new TreeMap<>();
            long totalBytes = 0L;

            URL[] urls = new URL[]{unpackClassPackPath.toUri().toURL(), tempApiJar.toUri().toURL()};
            try (URLClassLoader isolated = new URLClassLoader(urls,
                    ClassLoader.getPlatformClassLoader())) {
                Class<?> decoderClass = isolated.loadClass("unpackclass");
                Constructor<?> constructor = decoderClass.getConstructor(byte[].class,
                        boolean.class);
                Object instance = constructor.newInstance(js5Bytes, true);
                Method extractMethod = decoderClass.getMethod("a", String.class, int.class);

                for (String internalName : expectedInternalNames) {
                    if (extracted.size() >= MAX_ENTRIES) {
                        throw new IOException("JS5 extraction exceeded maximum entry count.");
                    }
                    String binaryName = internalName.replace('/', '.');
                    byte[] classBytes = (byte[]) extractMethod.invoke(instance, binaryName, 0);
                    if (classBytes == null) {
                        throw new IOException("Missing JS5 class entry: " + internalName);
                    }
                    if (classBytes.length > MAX_CLASS_BYTES) {
                        throw new IOException(
                                "JS5 class entry exceeded size bound: " + internalName);
                    }
                    totalBytes += classBytes.length;
                    if (totalBytes > MAX_TOTAL_BYTES) {
                        throw new IOException("JS5 archive exceeded maximum aggregate size.");
                    }
                    validateClassMagic(internalName, classBytes);
                    extracted.put(internalName, classBytes);
                }
            } catch (ReflectiveOperationException exception) {
                throw new IOException("Failed to decode revision 592 JS5 archive.", exception);
            }

            if (this.logger != null) {
                this.logger.info("container.js5.read",
                        "Decoded classes from revision 592 JS5 archive.",
                        Map.of("path", js5Path.getFileName().toString(), "class_count",
                                extracted.size(), "total_bytes", totalBytes));
            }
            return Collections.unmodifiableMap(extracted);
        } finally {
            Files.deleteIfExists(tempApiJar);
        }
    }

    /**
     * Reads all 537 client classes from a {@link VerifiedCorpus}, preferring the supplied
     * {@link Pack200Decoder} on {@code runescape_314604542.pack200} and cleanly falling back to the
     * SHA-256-verified {@code runescape.jar} while still validating the Pack200 GZIP framing.
     *
     * @param corpus verified revision 592 corpus
     * @param optionalPack200Decoder optional Pack200 decoder, or {@code null} for JAR fallback
     * @return sorted map of internal class names to raw class bytes
     * @throws IOException if container validation or reading fails
     */
    public Map<String, byte[]> readClientClasses(VerifiedCorpus corpus,
            Pack200Decoder optionalPack200Decoder) throws IOException {
        Objects.requireNonNull(corpus, "corpus");
        Path pack200Path = corpus.require(VerifiedCorpus.CLIENT_PACK200).absolutePath();
        if (optionalPack200Decoder != null) {
            return readPack200Classes(pack200Path, optionalPack200Decoder);
        }

        byte[] packBytes = Files.readAllBytes(pack200Path);
        byte[] unwrapped = Pack200Archive.unwrapStrippedGzip(packBytes);
        Path jarPath = corpus.require(VerifiedCorpus.CLIENT_JAR).absolutePath();
        if (this.logger != null) {
            this.logger.info("container.client.jar_fallback",
                    "Validated stripped-GZIP Pack200 header and loading verified runescape.jar.",
                    Map.of("pack200_stream_bytes", unwrapped.length, "jar",
                            jarPath.getFileName().toString()));
        }
        return readJarClasses(jarPath);
    }

    private static Map<String, byte[]> validateDecodedClassMap(Map<String, byte[]> decoded,
            String sourceName) throws IOException {
        Objects.requireNonNull(decoded, "decoded");
        if (decoded.size() > MAX_ENTRIES) {
            throw new IOException("Decoded container exceeded entry limit: " + sourceName);
        }
        Map<String, byte[]> result = new TreeMap<>();
        long totalBytes = 0L;
        for (Map.Entry<String, byte[]> entry : decoded.entrySet()) {
            String rawKey = validateEntryName(entry.getKey());
            String internalName = rawKey.endsWith(".class")
                    ? rawKey.substring(0, rawKey.length() - ".class".length())
                    : rawKey;
            byte[] bytes = Objects.requireNonNull(entry.getValue(), "classBytes");
            if (bytes.length > MAX_CLASS_BYTES) {
                throw new IOException("Decoded class exceeded size limit: " + internalName);
            }
            totalBytes += bytes.length;
            if (totalBytes > MAX_TOTAL_BYTES) {
                throw new IOException(
                        "Decoded container exceeded aggregate byte limit: " + sourceName);
            }
            validateClassMagic(internalName, bytes);
            if (result.putIfAbsent(internalName, bytes.clone()) != null) {
                throw new IOException("Duplicate decoded class entry: " + internalName);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private static String validateEntryName(String rawName) throws IOException {
        if (rawName == null || rawName.isEmpty()) {
            throw new IOException("Encountered empty archive entry name.");
        }
        String normalized = rawName.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains("../") || normalized.equals("..")
                || normalized.endsWith("/..")) {
            throw new IOException("Unsafe archive entry path: " + rawName);
        }
        return normalized;
    }

    private static byte[] readBoundedEntry(InputStream stream, String entryName)
            throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = stream.read(buffer)) != -1) {
            total += read;
            if (total > MAX_CLASS_BYTES) {
                throw new IOException("Archive entry '" + entryName
                        + "' exceeded maximum allowed size (" + MAX_CLASS_BYTES + " bytes).");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static void validateClassMagic(String internalName, byte[] classBytes)
            throws IOException {
        if (classBytes.length < 10) {
            throw new IOException("Truncated classfile for '" + internalName + "'.");
        }
        int magic = ((classBytes[0] & 0xFF) << 24) | ((classBytes[1] & 0xFF) << 16)
                | ((classBytes[2] & 0xFF) << 8) | (classBytes[3] & 0xFF);
        if (magic != CLASS_MAGIC) {
            throw new IOException("Invalid classfile magic for '" + internalName + "'.");
        }
    }
}
