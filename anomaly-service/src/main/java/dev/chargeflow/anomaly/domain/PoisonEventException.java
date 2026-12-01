package dev.chargeflow.anomaly.domain;

/** A record that cannot be evaluated no matter how often it is retried; goes straight to the dead-letter topic. */
public class PoisonEventException extends RuntimeException {

    public PoisonEventException(String message) {
        super(message);
    }

    public PoisonEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
