package dev.chargeflow.session.domain;

/**
 * An event that can never be processed successfully (unparsable, or contradicting itself).
 * Retrying is pointless, so it goes straight to the dead-letter topic.
 */
public class PoisonEventException extends RuntimeException {

    public PoisonEventException(String message) {
        super(message);
    }

    public PoisonEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
