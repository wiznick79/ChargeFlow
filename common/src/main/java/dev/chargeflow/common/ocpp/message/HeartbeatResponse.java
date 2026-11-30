package dev.chargeflow.common.ocpp.message;

import java.time.Instant;

public record HeartbeatResponse(Instant currentTime) {
}
