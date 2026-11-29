package io.github.dinhductai.hookferry.ingestion.config;

/**
 * Management's answer is not a valid endpoint list, so none of it is applied. The message names the position and the
 * field, never a value, so it is safe to log.
 */
public class InvalidConfigurationException extends RuntimeException {

    InvalidConfigurationException(String message) {
        super(message);
    }
}
