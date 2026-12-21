package org.open592.runtime.pack200;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link Pack200Archive}. */
public final class Pack200ArchiveTest {

    /** Verifies stripped GZIP header restoration and Pack200 magic verification. */
    @Test
    public void unwrapRestoresMagicAndValidatesHeader() throws IOException {
        byte[] payload = new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xD0, 0x0D, 0x01, 0x02};
        ByteArrayOutputStream gzipBytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzipBytes)) {
            gzip.write(payload);
        }
        byte[] fullGzip = gzipBytes.toByteArray();
        byte[] stripped = Arrays.copyOfRange(fullGzip, 2, fullGzip.length);

        assertArrayEquals(payload, Pack200Archive.unwrapStrippedGzip(stripped));
    }

    /** Verifies payloads lacking the Pack200 magic number are rejected. */
    @Test
    public void unwrapRejectsInvalidPack200Magic() throws IOException {
        ByteArrayOutputStream gzipBytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzipBytes)) {
            gzip.write(new byte[]{0x00, 0x01, 0x02, 0x03});
        }
        byte[] fullGzip = gzipBytes.toByteArray();
        byte[] stripped = Arrays.copyOfRange(fullGzip, 2, fullGzip.length);

        assertThrows(IOException.class, () -> Pack200Archive.unwrapStrippedGzip(stripped));
    }
}
