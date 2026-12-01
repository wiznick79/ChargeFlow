package dev.chargeflow.ocpi.model;

/** An entry of {@code GET /ocpi/versions}. */
public record Version(String version, String url) {
}
