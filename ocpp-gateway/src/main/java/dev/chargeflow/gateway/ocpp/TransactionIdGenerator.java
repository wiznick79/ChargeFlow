package dev.chargeflow.gateway.ocpp;

/** Allocates transaction ids that are unique across the whole network. */
public interface TransactionIdGenerator {

    long next();
}
