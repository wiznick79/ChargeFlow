package dev.chargeflow.common.ocpp.message;

public record StartTransactionResponse(long transactionId, IdTagInfo idTagInfo) {
}
