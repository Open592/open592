package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.open592.pipeline.stage0.ContainerReader;
import org.open592.pipeline.stage0.CorpusVerificationException;
import org.open592.pipeline.stage0.InputManifest;
import org.open592.pipeline.stage0.Pack200Decoder;
import org.open592.pipeline.stage0.VerifiedCorpus;

/** Unit tests for Stage 0 {@link InputManifest} and {@link ContainerReader}. */
public final class Stage0ContainerTest {

    /**
     * Verifies SHA-256 verification succeeds for exact matches and rejects tampered or missing
     * allowlisted files.
     *
     * @param tempDir temporary corpus root
     * @throws Exception if file setup fails
     */
    @Test
    public void verifiesAllowlistAndRejectsTamperedOrMissingEntries(@TempDir Path tempDir)
            throws Exception {
        Path clientDir = Files.createDirectories(tempDir.resolve("ClientFiles"));
        Path fileA = clientDir.resolve("sample.bin");
        Files.writeString(fileA, "immutable-592-bytes", StandardCharsets.UTF_8);
        String validHash = InputVerifier.sha256Hex(fileA);

        InputManifest validManifest = InputManifest.of(Map.of("ClientFiles/sample.bin", validHash));
        VerifiedCorpus verified = validManifest.verify(tempDir, null);
        assertEquals(1, verified.size());
        assertEquals(validHash, verified.require("ClientFiles/sample.bin").sha256Hex());

        Files.writeString(fileA, "tampered-bytes", StandardCharsets.UTF_8);
        CorpusVerificationException mismatch = assertThrows(CorpusVerificationException.class,
                () -> validManifest.verify(tempDir, null));
        assertEquals(1, mismatch.mismatchedPaths().size());
        assertTrue(mismatch.missingPaths().isEmpty());

        InputManifest missingManifest = InputManifest
                .of(Map.of("ClientFiles/missing.bin", validHash));
        CorpusVerificationException missing = assertThrows(CorpusVerificationException.class,
                () -> missingManifest.verify(tempDir, null));
        assertEquals(1, missing.missingPaths().size());
    }

    /** Verifies {@link InputManifest} rejects path traversal segments. */
    @Test
    public void rejectsPathTraversalInManifest() {
        String zeroDigest = "0000000000000000000000000000000000000000000000000000000000000000";
        assertThrows(IllegalArgumentException.class,
                () -> InputManifest.of(Map.of("../escape.jar", zeroDigest)));
    }

    /**
     * Verifies {@link ContainerReader#readPack200Classes(Path, Pack200Decoder)} validates GZIP
     * framing and {@code 0xCAFED00D} magic before invoking a pluggable {@link Pack200Decoder}.
     *
     * @param tempDir temporary directory
     * @throws Exception if writing the synthetic stripped GZIP payload fails
     */
    @Test
    public void invokesPluggablePack200DecoderAfterHeaderValidation(@TempDir Path tempDir)
            throws Exception {
        byte[] pack200Stream = new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xD0, 0x0D, 0x00, 0x01};
        ByteArrayOutputStream gzipOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzipOut)) {
            gzip.write(pack200Stream);
        }
        byte[] fullGzip = gzipOut.toByteArray();
        byte[] stripped = new byte[fullGzip.length - 2];
        System.arraycopy(fullGzip, 2, stripped, 0, stripped.length);

        Path packPath = tempDir.resolve("synthetic.pack200");
        Files.write(packPath, stripped);

        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_4, Opcodes.ACC_PUBLIC, "DecodedSample", null, "java/lang/Object", null);
        cw.visitEnd();
        byte[] classBytes = cw.toByteArray();

        ContainerReader reader = new ContainerReader(null);
        Map<String, byte[]> result = reader.readPack200Classes(packPath,
                payload -> Map.of("DecodedSample", classBytes));
        assertEquals(1, result.size());
        assertTrue(result.containsKey("DecodedSample"));
    }
}
