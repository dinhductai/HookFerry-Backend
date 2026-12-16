package io.github.dinhductai.hookferry.management.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/**
 * The test vectors are shared with Delivery's copy of {@link SecretBox}. The derived values were computed apart from
 * this code, with Python's {@code hmac} module, for the key made of the bytes 0 to 31.
 */
class SecretBoxTest {

    private static final byte[] KEY = new byte[32];

    static {
        for (int i = 0; i < KEY.length; i++) {
            KEY[i] = (byte) i;
        }
    }

    private static final String KEY_ID = "7645fe1318b8adcf";
    private static final String ENCRYPTION_KEY = "3e78094fd04100113b4c902004c0f08d105d631aee4740eb11f22ab62a46156d";
    private static final String DESTINATION = "https://example.com/hook?key=abc";
    private static final String DESTINATION_DIGEST = "19f5cd9b77d4b0508fe2485fff34d63d4f59092cb2955410e61f7f154187396a";
    private static final String CONTEXT = "endpoint.destination_url:00000000-0000-0000-0000-000000000001";

    private final SecretBox box = new SecretBox(KEY, new SecureRandom());

    @Test
    void derivesTheKeyIdAndTheDigestKeyFromTheInstallationKey() {
        assertThat(box.keyId()).isEqualTo(KEY_ID);
        assertThat(HexFormat.of().formatHex(box.digest(DESTINATION))).isEqualTo(DESTINATION_DIGEST);
    }

    @Test
    void readsAValueSealedWithTheDerivedEncryptionKeyInTheDocumentedFormat() throws Exception {
        byte[] nonce = new byte[12];
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.ENCRYPT_MODE,
                new SecretKeySpec(HexFormat.of().parseHex(ENCRYPTION_KEY), "AES"),
                new GCMParameterSpec(128, nonce));
        cipher.updateAAD(CONTEXT.getBytes(StandardCharsets.UTF_8));
        byte[] sealed = cipher.doFinal(DESTINATION.getBytes(StandardCharsets.UTF_8));
        byte[] stored = new byte[nonce.length + sealed.length];
        System.arraycopy(sealed, 0, stored, nonce.length, sealed.length);

        String value = "hfenc1:" + KEY_ID + ":"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(stored);

        assertThat(box.decrypt(value, CONTEXT)).isEqualTo(DESTINATION);
    }

    @Test
    void encryptsWithAFreshNonceEveryTimeAndDecryptsInTheSameContext() {
        Set<String> values = new HashSet<>();
        for (int i = 0; i < 100; i++) {
            String value = box.encrypt(DESTINATION, CONTEXT);
            assertThat(value).startsWith("hfenc1:" + KEY_ID + ":").doesNotContain("example");
            assertThat(box.decrypt(value, CONTEXT)).isEqualTo(DESTINATION);
            values.add(value);
        }
        assertThat(values).hasSize(100);
        assertThat(box.decrypt(box.encrypt("", CONTEXT), CONTEXT)).isEmpty();
    }

    @Test
    void refusesAValueMovedToAnotherRowOrColumnOrChanged() {
        String value = box.encrypt(DESTINATION, CONTEXT);
        String other = "endpoint.destination_url:00000000-0000-0000-0000-000000000002";
        char last = value.charAt(value.length() - 1);
        String changed = value.substring(0, value.length() - 1) + (last == 'A' ? 'B' : 'A');

        assertThatThrownBy(() -> box.decrypt(value, other))
                .isInstanceOf(SecretUnreadableException.class)
                .hasMessageContaining(other)
                .hasMessageContaining("another row or column")
                .hasMessageNotContaining(DESTINATION)
                .hasMessageNotContaining(value);
        assertThatThrownBy(() -> box.decrypt(changed, CONTEXT)).isInstanceOf(SecretUnreadableException.class);
    }

    @Test
    void namesBothKeyIdsWhenAValueWasWrittenWithAnotherInstallationKey() {
        byte[] otherKey = new byte[32];
        String value = new SecretBox(otherKey, new SecureRandom()).encrypt(DESTINATION, CONTEXT);

        assertThatThrownBy(() -> box.decrypt(value, CONTEXT))
                .isInstanceOf(SecretUnreadableException.class)
                .hasMessageContaining(KEY_ID)
                .hasMessageContaining("installation key")
                .hasMessageContaining("HOOKFERRY_INSTALLATION_KEY");
    }

    @Test
    void refusesAPlainValueAndMalformedValuesWithoutQuotingThem() {
        for (String value : new String[] {
            DESTINATION,
            "hfenc1:",
            "hfenc1:" + KEY_ID,
            "hfenc1:" + KEY_ID + ":!!!",
            "hfenc1:" + KEY_ID + ":AAAA",
            "hfenc1:" + KEY_ID + ":a:b"
        }) {
            assertThatThrownBy(() -> box.decrypt(value, CONTEXT))
                    .isInstanceOf(SecretUnreadableException.class)
                    .hasMessageContaining("not an encrypted value")
                    .hasMessageNotContaining("example.com");
        }
    }

    @Test
    void refusesAKeyThatIsNot32Bytes() {
        assertThatThrownBy(() -> new SecretBox(new byte[16], new SecureRandom()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
