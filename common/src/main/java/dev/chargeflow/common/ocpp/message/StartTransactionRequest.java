package dev.chargeflow.common.ocpp.message;

import dev.chargeflow.common.ocpp.OcppErrorCode;

import java.time.Instant;

/** {@code meterStart} is in Wh. */
public record StartTransactionRequest(
        Integer connectorId,
        String idTag,
        Long meterStart,
        Instant timestamp) implements OcppRequest {

    @Override
    public void validate() {
        OcppRequest.requirePresent(connectorId, "connectorId");
        OcppRequest.require(connectorId >= 1, OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION,
                "connectorId must be >= 1");
        OcppRequest.requireCiString(idTag, "idTag", OcppRequest.CI_STRING_20);
        OcppRequest.requirePresent(meterStart, "meterStart");
        OcppRequest.require(meterStart >= 0, OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION,
                "meterStart must be >= 0");
        OcppRequest.requirePresent(timestamp, "timestamp");
    }
}
