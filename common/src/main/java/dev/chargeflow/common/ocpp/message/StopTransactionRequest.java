package dev.chargeflow.common.ocpp.message;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.chargeflow.common.ocpp.OcppErrorCode;

import java.time.Instant;

/** {@code meterStop} is in Wh. {@code idTag} and {@code reason} are optional. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StopTransactionRequest(
        Long transactionId,
        String idTag,
        Long meterStop,
        Instant timestamp,
        String reason) implements OcppRequest {

    @Override
    public void validate() {
        OcppRequest.requirePresent(transactionId, "transactionId");
        OcppRequest.requirePresent(meterStop, "meterStop");
        OcppRequest.require(meterStop >= 0, OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION,
                "meterStop must be >= 0");
        OcppRequest.requirePresent(timestamp, "timestamp");
        if (idTag != null) {
            OcppRequest.requireCiString(idTag, "idTag", OcppRequest.CI_STRING_20);
        }
    }
}
