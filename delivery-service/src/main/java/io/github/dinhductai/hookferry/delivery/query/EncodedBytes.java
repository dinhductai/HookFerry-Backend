package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.jspecify.annotations.Nullable;

/**
 * Stored bytes, a webhook's body or a response excerpt, in a form JSON can carry exactly: as text when the bytes are
 * UTF-8 without a NUL, otherwise in base64. The bytes decide, never a {@code Content-Type}; decoding {@code data}
 * with its {@code encoding} gives back exactly the stored bytes. Nothing is masked: a body can hold secrets.
 *
 * @param encoding {@value #UTF_8} or {@value #BASE64}
 * @param data the text, or the bytes in standard base64 with padding (RFC 4648)
 * @param size the number of stored bytes
 */
@Schema(
        description = "Stored bytes, exactly: UTF-8 text when the bytes are UTF-8 without a NUL, otherwise base64."
                + " Not masked: it may contain sensitive data.")
public record EncodedBytes(
        @Schema(allowableValues = {UTF_8, BASE64}) String encoding,

        @Schema(description = "The text, or standard base64 with padding (RFC 4648)")
        String data,

        @Schema(description = "The number of bytes stored") int size) {

    public static final String UTF_8 = "utf-8";
    public static final String BASE64 = "base64";

    /** Decodes strictly: a malformed or truncated sequence, an overlong form or an encoded surrogate is no UTF-8. */
    public static EncodedBytes of(byte[] bytes) {
        String text = utf8WithoutNul(bytes);
        return text != null
                ? new EncodedBytes(UTF_8, text, bytes.length)
                : new EncodedBytes(BASE64, Base64.getEncoder().encodeToString(bytes), bytes.length);
    }

    /** @return {@code null} for no bytes at all, which differs from an empty array */
    public static @Nullable EncodedBytes ofNullable(byte @Nullable [] bytes) {
        return bytes == null ? null : of(bytes);
    }

    private static @Nullable String utf8WithoutNul(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return null;
            }
        }
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** Names the encoding and size only: the data may be sensitive. */
    @Override
    public String toString() {
        return "EncodedBytes[" + encoding + ", " + size + " bytes]";
    }
}
