package dev.chargeflow.ocpi.model;

/** Decimal degrees as strings, as OCPI requires (5 to 7 decimals). */
public record GeoLocation(String latitude, String longitude) {
}
