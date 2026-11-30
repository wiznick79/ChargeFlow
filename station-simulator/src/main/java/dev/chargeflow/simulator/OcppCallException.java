package dev.chargeflow.simulator;

public class OcppCallException extends RuntimeException {

    public OcppCallException(String message) {
        super(message);
    }

    public OcppCallException(String message, Throwable cause) {
        super(message, cause);
    }
}
