package dev.chargeflow.ocpi.model;

/** OCPI {@code CdrToken}: the RFID card that started the session. */
public record CdrToken(String countryCode, String partyId, String uid, String type, String contractId) {
}
