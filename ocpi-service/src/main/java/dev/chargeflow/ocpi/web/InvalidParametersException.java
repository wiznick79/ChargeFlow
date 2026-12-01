package dev.chargeflow.ocpi.web;

/** Answered with HTTP 200 and OCPI status 2001 (invalid or missing parameters). */
public class InvalidParametersException extends RuntimeException {

    public InvalidParametersException(String message) {
        super(message);
    }
}
