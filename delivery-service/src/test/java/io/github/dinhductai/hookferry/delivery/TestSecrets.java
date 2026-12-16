package io.github.dinhductai.hookferry.delivery;

import io.github.dinhductai.hookferry.delivery.secrets.DestinationContexts;
import io.github.dinhductai.hookferry.delivery.secrets.SecretBox;
import java.security.SecureRandom;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Destinations as Delivery stores them (M1-8): encrypted with the test profile's installation key, the bytes 0 to 31,
 * for tests that write or read rows directly.
 */
public final class TestSecrets {

    public static final SecretBox BOX;

    static {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) i;
        }
        BOX = new SecretBox(key, new SecureRandom());
    }

    private TestSecrets() {}

    public static String replicaDestination(UUID endpointId, String destinationUrl) {
        return BOX.encrypt(destinationUrl, DestinationContexts.replica(endpointId));
    }

    public static String readReplicaDestination(UUID endpointId, String stored) {
        return BOX.decrypt(stored, DestinationContexts.replica(endpointId));
    }

    public static String runDestination(UUID runId, String destinationUrl) {
        return BOX.encrypt(destinationUrl, DestinationContexts.run(runId));
    }

    public static @Nullable String readRunDestination(UUID runId, @Nullable String stored) {
        return stored == null ? null : BOX.decrypt(stored, DestinationContexts.run(runId));
    }

    public static byte[] digest(String destinationUrl) {
        return BOX.digest(destinationUrl);
    }
}
