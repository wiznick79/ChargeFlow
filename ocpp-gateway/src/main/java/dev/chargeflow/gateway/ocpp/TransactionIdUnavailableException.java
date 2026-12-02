package dev.chargeflow.gateway.ocpp;

/** The shared transaction id counter has not been seeded yet, so no safe id can be issued. */
public class TransactionIdUnavailableException extends RuntimeException {

    public TransactionIdUnavailableException(String message) {
        super(message);
    }
}
