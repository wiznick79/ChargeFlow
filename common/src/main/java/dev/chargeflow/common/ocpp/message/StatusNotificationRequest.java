package dev.chargeflow.common.ocpp.message;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.chargeflow.common.event.ConnectorStatus;
import dev.chargeflow.common.ocpp.OcppErrorCode;

import java.time.Instant;
import java.util.Locale;

/**
 * Only the six statuses of the Phase 1 subset are accepted; others (e.g. SuspendedEV, Reserved)
 * are rejected with PropertyConstraintViolation.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StatusNotificationRequest(
        Integer connectorId,
        String errorCode,
        String status,
        Instant timestamp) implements OcppRequest {

    public static final String NO_ERROR = "NoError";

    @Override
    public void validate() {
        OcppRequest.requirePresent(connectorId, "connectorId");
        OcppRequest.require(connectorId >= 0, OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION,
                "connectorId must be >= 0");
        OcppRequest.requirePresent(errorCode, "errorCode");
        OcppRequest.requirePresent(status, "status");
        connectorStatus(); // throws for unsupported values
    }

    public ConnectorStatus connectorStatus() {
        for (ConnectorStatus candidate : ConnectorStatus.values()) {
            if (wireName(candidate).equals(status)) {
                return candidate;
            }
        }
        throw new dev.chargeflow.common.ocpp.OcppProtocolException(OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION,
                "Unsupported status: " + status);
    }

    /** OCPP spells statuses in PascalCase, e.g. "Available". */
    public static String wireName(ConnectorStatus status) {
        String lower = status.name().toLowerCase(Locale.ROOT);
        return Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }
}
