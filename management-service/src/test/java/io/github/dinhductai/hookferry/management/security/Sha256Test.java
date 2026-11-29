package io.github.dinhductai.hookferry.management.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The encoding of {@code ingestTokenSha256}, which S4's consumers decode. Expected values come from FIPS 180-2 test
 * vectors and {@code printf %s <text> | sha256sum}, not from this code.
 */
class Sha256Test {

    @ParameterizedTest
    @CsvSource({
        "'', e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        "abc, ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        "test-only-ingest-token, 50089b62e3e055198ea7a9b04b597203e56cc6a080b90aeb0a5a532922138910"
    })
    void encodesTheDigestOfTheUtf8BytesAs64LowercaseHexCharacters(String text, String expected) {
        String encoded = Sha256.hex(text);

        assertThat(encoded).isEqualTo(expected).hasSize(64).matches("[0-9a-f]{64}");
    }

    @ParameterizedTest
    @CsvSource({"abc", "test-only-ingest-token"})
    void decodesBackToTheDigestAConsumerComparesWith(String token) {
        byte[] decoded = HexFormat.of().parseHex(Sha256.hex(token));

        assertThat(decoded).hasSize(32).isEqualTo(Sha256.digest(token));
    }
}
