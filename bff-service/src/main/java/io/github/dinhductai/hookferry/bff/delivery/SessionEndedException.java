package io.github.dinhductai.hookferry.bff.delivery;

/**
 * Keycloak refused to refresh the session's tokens, or the session held none (M1-4): the BFF has ended the session,
 * and the request is answered with 401, as one without a session.
 */
public final class SessionEndedException extends RuntimeException {

    SessionEndedException() {
        // A fixed message, no cause and no stack trace: Keycloak's answer is logged by its error code only.
        super("The session's tokens cannot be refreshed", null, false, false);
    }
}
