package io.github.dinhductai.hookferry.management.secrets;

/**
 * A stored secret that does not decrypt. The message names where it is stored and why, never a value: the usual cause
 * is a changed installation key ({@code HOOKFERRY_INSTALLATION_KEY}).
 */
public class SecretUnreadableException extends RuntimeException {

    public SecretUnreadableException(String context, String reason) {
        super("The secret stored at " + context + " cannot be read: " + reason
                + ". Check HOOKFERRY_INSTALLATION_KEY (see README.md).");
    }
}
