package dev.chargeflow.common.event;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.time.Instant;
import java.util.UUID;

/**
 * A normalized inbound message from a charging station, published on
 * {@code ocpp.station-events} keyed by {@link #stationId()}.
 *
 * <p>Schema rules: only add optional fields within a version; bump {@link #version()}
 * for anything else. Consumers ignore unknown properties.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = StationBooted.class, name = "StationBooted"),
        @JsonSubTypes.Type(value = StationStatusChanged.class, name = "StationStatusChanged"),
        @JsonSubTypes.Type(value = TransactionStarted.class, name = "TransactionStarted"),
        @JsonSubTypes.Type(value = MeterValuesReceived.class, name = "MeterValuesReceived"),
        @JsonSubTypes.Type(value = TransactionStopped.class, name = "TransactionStopped"),
        @JsonSubTypes.Type(value = StationHeartbeat.class, name = "StationHeartbeat")
})
public sealed interface StationEvent
        permits StationBooted, StationStatusChanged, TransactionStarted,
        MeterValuesReceived, TransactionStopped, StationHeartbeat {

    int CURRENT_VERSION = 1;

    /** Unique per event; used by consumers for deduplication. */
    UUID eventId();

    String stationId();

    /** When the station says it happened (UTC). */
    Instant occurredAt();

    /** When the gateway received it (UTC). */
    Instant receivedAt();

    int version();
}
