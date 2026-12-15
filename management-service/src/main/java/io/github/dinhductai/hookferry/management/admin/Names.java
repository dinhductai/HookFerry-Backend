package io.github.dinhductai.hookferry.management.admin;

import org.jspecify.annotations.Nullable;

/** The rule for project and endpoint names: 1 to 100 characters after trimming, with no control characters. */
final class Names {

    static final int MAX_LENGTH = 100;

    private Names() {}

    /**
     * The trimmed name.
     *
     * @throws RequestRefusedException 400 if it is missing, empty, too long or has a control character
     */
    static String require(@Nullable String name) {
        if (name == null || name.isBlank()) {
            throw RequestRefusedException.invalid("A name is required.");
        }
        String trimmed = name.strip();
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_LENGTH) {
            throw RequestRefusedException.invalid("A name has at most " + MAX_LENGTH + " characters.");
        }
        if (trimmed.codePoints().anyMatch(Character::isISOControl)) {
            throw RequestRefusedException.invalid("A name cannot contain control characters.");
        }
        return trimmed;
    }
}
