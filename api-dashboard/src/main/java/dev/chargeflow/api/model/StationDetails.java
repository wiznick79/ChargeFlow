package dev.chargeflow.api.model;

import java.util.List;

/** A station with its running sessions (there can be one per connector). */
public record StationDetails(StationView station, List<SessionView> activeSessions) {
}
