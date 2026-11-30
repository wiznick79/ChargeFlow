package dev.chargeflow.common.ocpp.message;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record IdTagInfo(String status, Instant expiryDate) {

    public static final String ACCEPTED = "Accepted";
    public static final String INVALID = "Invalid";

    public static IdTagInfo accepted() {
        return new IdTagInfo(ACCEPTED, null);
    }

    public static IdTagInfo invalid() {
        return new IdTagInfo(INVALID, null);
    }

    public boolean isAccepted() {
        return ACCEPTED.equals(status);
    }
}
