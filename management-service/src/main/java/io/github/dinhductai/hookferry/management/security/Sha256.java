package io.github.dinhductai.hookferry.management.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** SHA-256 of a text's UTF-8 bytes. */
public final class Sha256 {

    private Sha256() {}

    /** The 32-byte digest. */
    public static byte[] digest(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime provides SHA-256", e);
        }
    }

    /**
     * The digest as 64 lowercase hexadecimal characters. This is the wire format of {@code ingestTokenSha256}: a
     * consumer decodes it back to the 32 bytes (for example with {@link HexFormat#parseHex}) and compares them with the
     * digest of the token in a request path, so it never needs the token itself.
     */
    public static String hex(String text) {
        return HexFormat.of().formatHex(digest(text));
    }
}
