package dev.chargeflow.common.ocpp.message;

import java.time.Instant;

/** {@code interval} is the heartbeat interval in seconds. */
public record BootNotificationResponse(String status, Instant currentTime, int interval) {

    public static final String ACCEPTED = "Accepted";
}
