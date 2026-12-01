package dev.chargeflow.ocpi.model;

/** OCPI {@code CdrLocation}: where the session took place, flattened as the CDR module wants it. */
public record CdrLocation(String id, String name, String address, String city, String postalCode, String country,
                          GeoLocation coordinates, String evseUid, String evseId, String connectorId,
                          String connectorStandard, String connectorFormat, String connectorPowerType) {
}
