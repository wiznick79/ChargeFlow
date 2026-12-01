package dev.chargeflow.ocpi.web;

/** Answered with HTTP 404 and OCPI status 2003 (unknown location). */
public class UnknownLocationException extends RuntimeException {

    public UnknownLocationException(String locationId) {
        super("Unknown location: " + locationId);
    }
}
