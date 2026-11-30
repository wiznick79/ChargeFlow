package dev.chargeflow.common.ocpp.message;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record StopTransactionResponse(IdTagInfo idTagInfo) {
}
