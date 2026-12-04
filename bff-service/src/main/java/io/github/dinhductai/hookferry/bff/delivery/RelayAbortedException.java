package io.github.dinhductai.hookferry.bff.delivery;

/**
 * Delivery's answer broke off after the BFF had sent its status and headers on. Nothing can be answered any more: this
 * exception is left to reach Tomcat, which then closes the connection, so the client sees the answer fail rather than
 * a shorter body that looks complete.
 */
public final class RelayAbortedException extends RuntimeException {

    RelayAbortedException() {
        // A fixed message, no cause and no stack trace: Tomcat logs it, and the relay has already logged the failure.
        super("Delivery's answer broke off after its status was sent on", null, false, false);
    }
}
