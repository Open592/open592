package org.open592.runtime.pack200;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

/** Clean-room container reader for revision 592 header-stripped GZIP Pack200 payloads. */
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

    private static int readBigEndianInt(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24) | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
    }
}
