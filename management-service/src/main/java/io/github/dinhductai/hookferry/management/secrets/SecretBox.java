package io.github.dinhductai.hookferry.management.secrets;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts the endpoint secrets Management stores (M1-8, ADR 0014) with the installation key, using the JDK only.
 *
 * <p>A stored value is {@code hfenc1:<keyId>:<base64url(nonce ‖ ciphertext ‖ tag)>}: AES-256-GCM with a random 96-bit
 * nonce for every write, and the value's context (table, column and row ID) as additional authenticated data, so a
 * value copied to another row or column does not decrypt. The key ID names the installation key without revealing it,
 * so a value written with another key is reported as such, not as damaged.
 *
 * <p>Three keys are derived from the installation key with HKDF-Expand (RFC 5869, one block of HMAC-SHA256; the
 * installation key is 32 random bytes, so it serves as the pseudorandom key): one encrypts, one computes {@link
 * #digest digests}, one names the key. Delivery holds a copy of this class with the same test vectors: services share
 * no code.
 *
 * <p>No message of this class holds a plain value, a stored value or the key.
 */
public final class SecretBox {

    public static final String PREFIX = "hfenc1:";

    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final SecretKeySpec encryptionKey;
    private final SecretKeySpec digestKey;
    private final String keyId;
    private final SecureRandom random;

    /**
     * @param installationKey the 32-byte installation key
     * @param random the source of nonces
     */
    public SecretBox(byte[] installationKey, SecureRandom random) {
        if (installationKey.length != KEY_BYTES) {
            throw new IllegalArgumentException("The installation key must be " + KEY_BYTES + " bytes");
        }
        this.encryptionKey = new SecretKeySpec(expand(installationKey, "hookferry/v1/encryption"), "AES");
        this.digestKey = new SecretKeySpec(expand(installationKey, "hookferry/v1/digest"), "HmacSHA256");
        this.keyId = HexFormat.of().formatHex(expand(installationKey, "hookferry/v1/key-id"), 0, 8);
        this.random = random;
    }

    /** The installation key's ID: 16 hexadecimal characters, safe to log. */
    public String keyId() {
        return keyId;
    }

    /**
     * Encrypts a value for one place.
     *
     * @param context where the value is stored, such as {@code endpoint.destination_url:<id>}; the same context
     *     decrypts it
     */
    public String encrypt(String plain, String context) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] stored = ByteBuffer.allocate(nonce.length + sealed.length)
                    .put(nonce)
                    .put(sealed)
                    .array();
            return PREFIX + keyId + ":" + ENCODER.encodeToString(stored);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every Java runtime provides AES-GCM", e);
        }
    }

    /**
     * Decrypts a value stored by {@link #encrypt} for the same context.
     *
     * @throws SecretUnreadableException if the value is not in this format, was written with another installation
     *     key, or was changed or moved
     */
    public String decrypt(String stored, String context) {
        if (!stored.startsWith(PREFIX)) {
            throw new SecretUnreadableException(context, "it is not an encrypted value");
        }
        String[] parts = stored.substring(PREFIX.length()).split(":", -1);
        if (parts.length != 2) {
            throw new SecretUnreadableException(context, "it is not an encrypted value");
        }
        if (!parts[0].equals(keyId)) {
            throw new SecretUnreadableException(
                    context, "it was encrypted with installation key " + parts[0] + ", not with this one, " + keyId);
        }
        byte[] sealed;
        try {
            sealed = DECODER.decode(parts[1]);
        } catch (IllegalArgumentException e) {
            throw new SecretUnreadableException(context, "it is not an encrypted value");
        }
        if (sealed.length < NONCE_BYTES + TAG_BITS / 8) {
            throw new SecretUnreadableException(context, "it is not an encrypted value");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    encryptionKey,
                    new GCMParameterSpec(TAG_BITS, Arrays.copyOfRange(sealed, 0, NONCE_BYTES)));
            cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES), StandardCharsets.UTF_8);
        } catch (AEADBadTagException e) {
            throw new SecretUnreadableException(context, "it was changed, or belongs to another row or column");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every Java runtime provides AES-GCM", e);
        }
    }

    /**
     * A keyed digest of a value (HMAC-SHA256 with the digest key): equal values have equal digests, so SQL can compare
     * them, but a database dump does not let anyone test guesses without the installation key. It does not depend on
     * the context.
     */
    public byte[] digest(String plain) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(digestKey);
            return mac.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every Java runtime provides HMAC-SHA256", e);
        }
    }

    // HKDF-Expand for one block: T(1) = HMAC(PRK, info ‖ 0x01).
    private static byte[] expand(byte[] pseudorandomKey, String info) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pseudorandomKey, "HmacSHA256"));
            mac.update(info.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 1);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every Java runtime provides HMAC-SHA256", e);
        }
    }
}
