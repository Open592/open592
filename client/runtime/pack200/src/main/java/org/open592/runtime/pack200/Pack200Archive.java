package org.open592.runtime.pack200;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

/** Clean-room JSR 200 Pack200 archive reader for revision 592 class payloads. */
public final class Pack200Archive {

    private static final byte GZIP_MAGIC_0 = 0x1F;
    private static final byte GZIP_MAGIC_1 = (byte) 0x8B;
    private static final int PACK200_MAGIC = 0xCAFED00D;
    private static final int MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024;

    private Pack200Archive() {
    }

    /**
     * Restores the omitted two-byte GZIP magic header and validates the uncompressed Pack200 magic.
     *
     * @param strippedPayload revision 592 Pack200 payload missing the leading {@code 1F 8B} bytes
     * @return decompressed Pack200 stream bytes starting with {@code 0xCAFED00D}
     * @throws IOException if GZIP framing, size bounds, or Pack200 magic validation fails
     */
    public static byte[] unwrapStrippedGzip(byte[] strippedPayload) throws IOException {
        Objects.requireNonNull(strippedPayload, "strippedPayload");
        byte[] framed = new byte[strippedPayload.length + 2];
        framed[0] = GZIP_MAGIC_0;
        framed[1] = GZIP_MAGIC_1;
        System.arraycopy(strippedPayload, 0, framed, 2, strippedPayload.length);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(framed))) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = gzip.read(buffer)) != -1) {
                total += read;
                if (total > MAX_DECOMPRESSED_BYTES) {
                    throw new IOException("Pack200 stream exceeded maximum allowed size.");
                }
                output.write(buffer, 0, read);
            }
        }

        byte[] unpacked = output.toByteArray();
        if (unpacked.length < 4 || readBigEndianInt(unpacked, 0) != PACK200_MAGIC) {
            throw new IOException("Decoded payload does not start with Pack200 magic 0xCAFED00D.");
        }
        return unpacked;
    }

    /**
     * Restores the stripped GZIP header, decompresses the Pack200 stream, and decodes all class
     * entries into an unmodifiable insertion-ordered map keyed by internal class entry path.
     *
     * @param strippedPayload revision 592 Pack200 payload missing the leading {@code 1F 8B} bytes
     * @return unmodifiable insertion-ordered map from internal {@code .class} entry path to class
     *         bytecode
     * @throws IOException if GZIP decompression or Pack200 decoding fails
     */
    public static Map<String, byte[]> unpackStrippedGzip(byte[] strippedPayload)
            throws IOException {
        return unpackStream(unwrapStrippedGzip(strippedPayload));
    }

    /**
     * Decodes a raw {@code 0xCAFED00D} Pack200 stream (including multi-segment streams) into all
     * contained JVM class files.
     *
     * @param pack200Bytes raw Pack200 archive bytes starting with {@code 0xCAFED00D}
     * @return unmodifiable insertion-ordered map from internal {@code .class} entry path to class
     *         bytecode
     * @throws IOException if the stream is empty, truncated, malformed, or uses unsupported format
     *             features
     */
    public static Map<String, byte[]> unpackStream(byte[] pack200Bytes) throws IOException {
        Objects.requireNonNull(pack200Bytes, "pack200Bytes");
        if (pack200Bytes.length < 4) {
            throw new IOException("Pack200 stream is too short to contain magic header.");
        }
        Map<String, byte[]> classes = new LinkedHashMap<>();
        int[] posRef = new int[]{0};
        while (posRef[0] < pack200Bytes.length) {
            Pack200SegmentDecoder.decodeSegment(pack200Bytes, posRef, classes);
        }
        return Collections.unmodifiableMap(classes);
    }

    private static int readBigEndianInt(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24) | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
    }
}
