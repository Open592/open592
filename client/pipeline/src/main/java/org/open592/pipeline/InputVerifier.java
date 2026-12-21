package org.open592.pipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** SHA-256 integrity verifier for immutable revision 592 pipeline inputs. */
public final class InputVerifier {

    private InputVerifier() {
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 digest of a file.
     *
     * @param path file to hash
     * @return 64-character lowercase hexadecimal SHA-256 digest
     * @throws IOException if reading the file fails
     */
    public static String sha256Hex(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        MessageDigest digest = createSha256();
        byte[] content = Files.readAllBytes(path);
        return HexFormat.of().formatHex(digest.digest(content));
    }

    private static MessageDigest createSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm unavailable.", exception);
        }
    }
}
