package org.open592.pipeline.stage0;

import java.io.IOException;
import java.util.Map;
import org.open592.runtime.pack200.Pack200Archive;

/**
 * Pluggable Pack200 archive decoder contract for Stage 0 container reading, ready to bind directly
 * to {@code Pack200Archive::unpackStrippedGzip}.
 */
@FunctionalInterface
public interface Pack200Decoder {

    /**
     * Decodes a revision 592 header-stripped GZIP Pack200 payload into a map of internal class
     * names (without the {@code .class} suffix) to classfile bytecode.
     *
     * @param strippedPayload raw bytes of a revision 592 {@code .pack200} file
     * @return map of internal class names to bytecode arrays
     * @throws IOException if GZIP framing or Pack200 decoding fails
     */
    Map<String, byte[]> decodeStrippedGzip(byte[] strippedPayload) throws IOException;

    /**
     * Returns a validating placeholder decoder that verifies GZIP framing and {@code 0xCAFED00D}
     * magic via {@link Pack200Archive#unwrapStrippedGzip(byte[])} before reporting that full
     * Pack200 band decoding is not yet bound.
     *
     * @return placeholder validating decoder
     */
    static Pack200Decoder validatingUnsupported() {
        return strippedPayload -> {
            Pack200Archive.unwrapStrippedGzip(strippedPayload);
            throw new UnsupportedOperationException(
                    "Pack200 band decoder is not bound; supply Pack200Archive::unpackStrippedGzip"
                            + " or use a JAR container input.");
        };
    }
}
