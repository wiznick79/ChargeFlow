package dev.chargeflow.ocpi.model;

import java.time.Instant;
import java.util.List;

/** OCPI {@code EVSE}. */
public record Evse(String uid, String evseId, EvseStatus status, List<Connector> connectors, Instant lastUpdated) {
}
