package org.open592.runtime.pack200;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.util.TraceClassVisitor;

/** Unit and corpus structural verification tests for {@link Pack200Archive}. */
public final class Pack200ArchiveTest {

    /**
     * Verifies stripped GZIP header restoration and Pack200 magic verification.
     *
     * @throws IOException if test framing fails unexpectedly
     */
    @Test
    public void unwrapRestoresMagicAndValidatesHeader() throws IOException {
        byte[] payload = new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xD0, 0x0D, 0x01, 0x02};
        byte[] stripped = stripGzipHeader(payload);

        assertArrayEquals(payload, Pack200Archive.unwrapStrippedGzip(stripped));
    }

    /**
     * Verifies payloads lacking the Pack200 magic number are rejected.
     *
     * @throws IOException if test framing fails unexpectedly
     */
    @Test
    public void unwrapRejectsInvalidPack200Magic() throws IOException {
        byte[] stripped = stripGzipHeader(new byte[]{0x00, 0x01, 0x02, 0x03});

        assertThrows(IOException.class, () -> Pack200Archive.unwrapStrippedGzip(stripped));
    }

    /**
     * Verifies truncated or non-Pack200 streams are rejected by
     * {@link Pack200Archive#unpackStream}.
     */
    @Test
    public void unpackStreamRejectsMalformedInputs() {
        assertThrows(IOException.class, () -> Pack200Archive.unpackStream(new byte[]{1, 2}));
        assertThrows(IOException.class, () -> Pack200Archive.unpackStream(new byte[]{0, 0, 0, 0}));
        assertThrows(IOException.class, () -> Pack200Archive
                .unpackStream(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xD0, 0x0D, 7, 99, 0}));
    }

    /**
     * Verifies end-to-end decoding of a synthetic single-class Pack200 150.7 stream without
     * external fixtures.
     *
     * @throws IOException if test stream construction or unpacking fails
     */
    @Test
    public void unpacksSyntheticSingleClassStream() throws IOException {
        byte[] packStream = buildSyntheticSingleClassPack200();
        Map<String, byte[]> direct = Pack200Archive.unpackStream(packStream);
        assertEquals(1, direct.size());
        assertTrue(direct.containsKey("Sample.class"));
        assertThrows(UnsupportedOperationException.class,
                () -> direct.put("Other.class", new byte[0]));

        Map<String, byte[]> fromGzip = Pack200Archive
                .unpackStrippedGzip(stripGzipHeader(packStream));
        assertArrayEquals(direct.get("Sample.class"), fromGzip.get("Sample.class"));

        ClassNode node = new ClassNode();
        new ClassReader(direct.get("Sample.class")).accept(node, 0);
        assertEquals("Sample", node.name);
        assertEquals("java/lang/Object", node.superName);
        assertEquals(45, node.version & 0xFFFF);
        assertEquals(1, node.methods.size());
        assertEquals("<init>", node.methods.get(0).name);
        assertEquals("()V", node.methods.get(0).desc);
    }

    /**
     * Unpacks the authoritative revision 592 {@code runescape_gl.pack200} archive and verifies
     * 537/537 structural equivalence against {@code runescape.jar} using canonical ASM Textifier
     * normalization.
     *
     * @throws IOException if reading corpus files or unpacking fails
     */
    @Test
    public void unpacksRevision592CorpusMatchingOracleStructurally() throws IOException {
        Path clientFilesDir = locateNonfreeClientFiles();
        Assumptions.assumeTrue(clientFilesDir != null,
                "Skipping corpus verification: open592-nonfree/ClientFiles not present.");

        Path packPath = clientFilesDir.resolve("runescape_gl.pack200");
        Path jarPath = clientFilesDir.resolve("runescape.jar");
        Assumptions.assumeTrue(Files.exists(packPath) && Files.exists(jarPath),
                "Skipping corpus verification: revision 592 fixtures missing.");

        byte[] strippedPack = Files.readAllBytes(packPath);
        Map<String, byte[]> unpacked = Pack200Archive.unpackStrippedGzip(strippedPack);
        assertEquals(537, unpacked.size());

        int major45 = 0;
        int major47 = 0;
        int major48 = 0;
        for (byte[] classBytes : unpacked.values()) {
            int major = ((classBytes[6] & 0xFF) << 8) | (classBytes[7] & 0xFF);
            switch (major) {
                case 45 -> major45++;
                case 47 -> major47++;
                case 48 -> major48++;
                default -> throw new AssertionError("Unexpected classfile major version: " + major);
            }
        }
        assertEquals(528, major45);
        assertEquals(4, major47);
        assertEquals(5, major48);

        Set<String> oracleNames = new TreeSet<>();
        List<String> mismatches = new ArrayList<>();
        try (ZipFile oracleJar = new ZipFile(jarPath.toFile())) {
            for (ZipEntry entry : oracleJar.stream().filter(e -> e.getName().endsWith(".class"))
                    .toList()) {
                String name = entry.getName();
                oracleNames.add(name);
                byte[] decodedBytes = unpacked.get(name);
                if (decodedBytes == null) {
                    mismatches.add(name + " (missing from unpacked output)");
                    continue;
                }
                byte[] oracleBytes = oracleJar.getInputStream(entry).readAllBytes();
                ClassNode fullCheck = new ClassNode();
                new ClassReader(decodedBytes).accept(fullCheck, 0);
                String left = normalizeClass(decodedBytes);
                String right = normalizeClass(oracleBytes);
                if (!left.equals(right)) {
                    mismatches.add(name + ": " + firstDifference(left, right));
                }
            }
        }

        assertEquals(oracleNames, new TreeSet<>(unpacked.keySet()));
        assertTrue(mismatches.isEmpty(), "Structural mismatches (" + mismatches.size() + "/537): "
                + mismatches.subList(0, Math.min(5, mismatches.size())));
    }

    private static String normalizeClass(byte[] classBytes) {
        ClassNode node = new ClassNode();
        new ClassReader(classBytes).accept(node, ClassReader.SKIP_DEBUG);
        node.fields.sort(Comparator.comparing(f -> f.name + " " + f.desc));
        node.methods.sort(Comparator.comparing(m -> m.name + " " + m.desc));
        StringWriter out = new StringWriter();
        node.accept(new TraceClassVisitor(new PrintWriter(out)));
        return out.toString();
    }

    private static String firstDifference(String left, String right) {
        List<String> lLines = left.lines().toList();
        List<String> rLines = right.lines().toList();
        int limit = Math.min(lLines.size(), rLines.size());
        for (int i = 0; i < limit; i++) {
            if (!lLines.get(i).equals(rLines.get(i))) {
                return "line " + (i + 1) + " unpacked=<" + lLines.get(i) + "> oracle=<"
                        + rLines.get(i) + ">";
            }
        }
        return "line count unpacked=" + lLines.size() + " oracle=" + rLines.size();
    }

    private static Path locateNonfreeClientFiles() {
        Path current = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 8 && current != null; i++) {
            Path candidate = current.resolve("open592-nonfree").resolve("ClientFiles");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        return null;
    }

    private static byte[] stripGzipHeader(byte[] payload) throws IOException {
        ByteArrayOutputStream gzipBytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzipBytes)) {
            gzip.write(payload);
        }
        byte[] fullGzip = gzipBytes.toByteArray();
        return Arrays.copyOfRange(fullGzip, 2, fullGzip.length);
    }

    private static byte[] buildSyntheticSingleClassPack200() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xCA);
        out.write(0xFE);
        out.write(0xD0);
        out.write(0x0D);
        out.write(7);
        out.write(150);
        out.write(0);

        String[] utf8 = {"", "()V", "<init>", "Sample", "java/lang/Object"};
        out.write(utf8.length);
        out.write(0);
        out.write(2);
        out.write(1);
        out.write(1);
        out.write(0);
        out.write(1);
        out.write(0);

        out.write(0);
        out.write(3);
        out.write(45);
        out.write(1);

        out.write(0);
        out.write(0);
        out.write(0);

        out.write(utf8[1].length());
        out.write(utf8[2].length());
        out.write(utf8[3].length());
        out.write(utf8[4].length());
        for (int i = 1; i < utf8.length; i++) {
            for (int j = 0; j < utf8[i].length(); j++) {
                out.write(utf8[i].charAt(j));
            }
        }

        out.write(3);
        out.write(1);

        out.write(2);
        out.write(4);

        out.write(0);

        out.write(2);
        out.write(0);

        out.write(0);
        out.write(2);
        out.write(0);
        out.write(0);
        out.write(2);

        out.write(0);

        out.write(193);
        out.write(253);
        out.write(28);

        out.write(33);

        out.write(2);

        out.write(42);
        out.write(183);
        out.write(177);
        out.write(255);

        out.write(0);

        return out.toByteArray();
    }
}
