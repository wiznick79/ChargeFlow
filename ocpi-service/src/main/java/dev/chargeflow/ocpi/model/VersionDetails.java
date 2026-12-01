package dev.chargeflow.ocpi.model;

import java.util.List;

/** {@code GET /ocpi/2.2.1}: the modules this party offers in that version. */
public record VersionDetails(String version, List<Endpoint> endpoints) {

    /** @param role {@code SENDER} (this party owns the data: the CPO side) or {@code RECEIVER} */
    public record Endpoint(String identifier, String role, String url) {
    }
}
