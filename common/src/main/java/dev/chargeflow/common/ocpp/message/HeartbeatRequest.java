package dev.chargeflow.common.ocpp.message;

/** Heartbeat has an empty payload. */
public record HeartbeatRequest() implements OcppRequest {

    @Override
    public void validate() {
        // nothing to validate
    }
}
