package dev.chargeflow.ocpi.model;

import java.time.Instant;
import java.util.List;

/** OCPI {@code Location} (the fields this service fills; optional ones are left out when null). */
public record Location(String countryCode, String partyId, String id, boolean publish, String name, String address,
                       String city, String postalCode, String country, GeoLocation coordinates, String timeZone,
                       List<Evse> evses, Instant lastUpdated) {
}
