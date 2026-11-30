package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class EncodedBytesTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "{\"ok\":true}",
                "caf\u00e9, \u20ac, \u6f22\u5b57 and \ud83d\ude42",
                "\ufeffa byte order mark",
                "control characters \t\r\n\u0001\u001f\u007f, quotes \" and \\ and \u2028 \u2029"
            })
    void keepsUtf8WithoutNulAsText(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);

        EncodedBytes encoded = EncodedBytes.of(bytes);

        assertThat(encoded.encoding()).isEqualTo("utf-8");
        assertThat(encoded.data()).isEqualTo(text);
        assertThat(encoded.size()).isEqualTo(bytes.length);
        assertThat(decodedAfterJson(encoded)).isEqualTo(bytes);
    }

    @Test
    void usesBase64ForNulAndEverythingThatIsNoStrictUtf8() {
        List<byte[]> notText = List.of(
                new byte[] {'a', 0, 'b'},
                new byte[] {0},
                new byte[] {(byte) 0xFF},
                new byte[] {(byte) 0xC3}, // truncated sequence
                new byte[] {(byte) 0xE2, (byte) 0x82}, // truncated sequence
                new byte[] {(byte) 0xC0, (byte) 0xAF}, // overlong '/'
                new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80}, // encoded surrogate
                new byte[] {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, // beyond U+10FFFF
                new byte[] {'o', 'k', (byte) 0x80},
                "latin-1 café".getBytes(StandardCharsets.ISO_8859_1));

        for (byte[] bytes : notText) {
            EncodedBytes encoded = EncodedBytes.of(bytes);

            assertThat(encoded.encoding()).as(Arrays.toString(bytes)).isEqualTo("base64");
            assertThat(encoded.data()).isEqualTo(Base64.getEncoder().encodeToString(bytes));
            assertThat(encoded.size()).isEqualTo(bytes.length);
            assertThat(decodedAfterJson(encoded)).isEqualTo(bytes);
        }
    }

    @Test
    void givesBackExactlyTheStoredBytesForEveryByteValueAndRandomInput() {
        byte[] everyByte = new byte[256];
        for (int i = 0; i < everyByte.length; i++) {
            everyByte[i] = (byte) i;
        }
        assertThat(decodedAfterJson(EncodedBytes.of(everyByte))).isEqualTo(everyByte);

        Random random = new Random(9);
        for (int i = 0; i < 2_000; i++) {
            byte[] bytes = new byte[random.nextInt(64)];
            if (random.nextBoolean()) {
                random.nextBytes(bytes);
            } else {
                // Mostly text, so the UTF-8 path is exercised as well.
                Arrays.fill(bytes, (byte) ('a' + random.nextInt(26)));
            }
            assertThat(decodedAfterJson(EncodedBytes.of(bytes))).isEqualTo(bytes);
        }
    }

    @Test
    void encodesLargeBodiesWhole() {
        byte[] text = new byte[8 * 1024 * 1024];
        Arrays.fill(text, (byte) 'x');
        byte[] binary = new byte[12 * 1024 * 1024];
        new Random(12).nextBytes(binary);

        EncodedBytes encodedText = EncodedBytes.of(text);
        EncodedBytes encodedBinary = EncodedBytes.of(binary);

        assertThat(encodedText.encoding()).isEqualTo("utf-8");
        assertThat(encodedText.data()).hasSize(text.length);
        assertThat(encodedBinary.encoding()).isEqualTo("base64");
        assertThat(encodedBinary.size()).isEqualTo(binary.length);
        assertThat(decode(encodedBinary)).isEqualTo(binary);
    }

    @Test
    void keepsNoBytesApartFromNoneAtAll() {
        assertThat(EncodedBytes.ofNullable(null)).isNull();
        assertThat(EncodedBytes.ofNullable(new byte[0])).isEqualTo(new EncodedBytes("utf-8", "", 0));
    }

    @Test
    void namesTheEncodingAndSizeButNeverTheData() {
        assertThat(EncodedBytes.of("test-only-secret".getBytes(StandardCharsets.UTF_8))
                        .toString())
                .isEqualTo("EncodedBytes[utf-8, 16 bytes]");
    }

    /** Through JSON and back, as a client receives it. */
    private static byte[] decodedAfterJson(EncodedBytes encoded) {
        EncodedBytes received = JSON.readValue(JSON.writeValueAsString(encoded), EncodedBytes.class);
        assertThat(received.size()).isEqualTo(encoded.size());
        return decode(received);
    }

    private static byte[] decode(EncodedBytes encoded) {
        return encoded.encoding().equals("base64")
                ? Base64.getDecoder().decode(encoded.data())
                : encoded.data().getBytes(StandardCharsets.UTF_8);
    }
}
