package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * One header line as the query API shows it: the name as received, and the value, masked if it may hold a secret.
 *
 * @param value the value, {@code ***} where masked; an empty value stays empty
 */
@Schema(description = "One header line, in the order received; a name sent twice appears twice.")
public record HeaderLine(
        String name,

        @Schema(
                description =
                        "The value as received, or *** (Authorization: the scheme and ***) where it may hold a secret")
        String value) {

    /** Names the header only: an unmasked value may still be sensitive. */
    @Override
    public String toString() {
        return "HeaderLine[" + name + "]";
    }
}
