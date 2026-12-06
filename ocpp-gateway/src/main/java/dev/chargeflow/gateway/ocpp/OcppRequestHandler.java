package dev.chargeflow.gateway.ocpp;

import com.fasterxml.jackson.databind.JsonNode;
import dev.chargeflow.common.event.MeterValuesReceived;
import dev.chargeflow.common.event.StationBooted;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.event.StationHeartbeat;
import dev.chargeflow.common.event.StationStatusChanged;
import dev.chargeflow.common.event.TransactionStarted;
import dev.chargeflow.common.event.TransactionStopped;
import dev.chargeflow.common.ocpp.OcppErrorCode;
import dev.chargeflow.common.ocpp.OcppFrame;
import dev.chargeflow.common.ocpp.OcppPayloads;
import dev.chargeflow.common.ocpp.OcppProtocolException;
import dev.chargeflow.common.ocpp.message.AuthorizeRequest;
import dev.chargeflow.common.ocpp.message.AuthorizeResponse;
import dev.chargeflow.common.ocpp.message.BootNotificationRequest;
import dev.chargeflow.common.ocpp.message.BootNotificationResponse;
import dev.chargeflow.common.ocpp.message.HeartbeatRequest;
import dev.chargeflow.common.ocpp.message.HeartbeatResponse;
import dev.chargeflow.common.ocpp.message.IdTagInfo;
import dev.chargeflow.common.ocpp.message.MeterValuesRequest;
import dev.chargeflow.common.ocpp.message.MeterValuesResponse;
import dev.chargeflow.common.ocpp.message.StartTransactionRequest;
import dev.chargeflow.common.ocpp.message.StartTransactionResponse;
import dev.chargeflow.common.ocpp.message.StatusNotificationRequest;
import dev.chargeflow.common.ocpp.message.StatusNotificationResponse;
import dev.chargeflow.common.ocpp.message.StopTransactionRequest;
import dev.chargeflow.common.ocpp.message.StopTransactionResponse;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * The protocol logic of the gateway, free of WebSocket, Kafka and Redis specifics: turns one CALL
 * into a response payload and (usually) a normalized {@link StationEvent}.
 *
 * <p>Event ids are derived from {@code stationId + uniqueId + fingerprint(action, payload)}. If a
 * message is ever processed twice (e.g. the gateway crashed between publishing and remembering the
 * reply), the duplicate event has the same id and downstream consumers drop it.
 */
public final class OcppRequestHandler {

    /** What to answer, and what (if anything) to publish. */
    public record Outcome(JsonNode responsePayload, Optional<StationEvent> event) {
    }

    private final Clock clock;
    private final CardRegistry cards;
    private final TransactionIdGenerator transactionIds;
    private final int heartbeatIntervalSeconds;

    public OcppRequestHandler(Clock clock, CardRegistry cards, TransactionIdGenerator transactionIds,
                              int heartbeatIntervalSeconds) {
        this.clock = clock;
        this.cards = cards;
        this.transactionIds = transactionIds;
        this.heartbeatIntervalSeconds = heartbeatIntervalSeconds;
    }

    /** The OCPP actions {@link #handle} accepts; every other action is answered with NotImplemented. */
    public static final java.util.Set<String> SUPPORTED_ACTIONS = java.util.Set.of("BootNotification", "Heartbeat",
            "StatusNotification", "Authorize", "StartTransaction", "MeterValues", "StopTransaction");

    /** @throws OcppProtocolException for invalid payloads or unsupported actions (never null-id) */
    public Outcome handle(String stationId, OcppFrame.Call call) {
        try {
            Instant receivedAt = clock.instant();
            UUID eventId = eventId(stationId, call);
            return switch (call.action()) {
                case "BootNotification" -> boot(stationId, eventId, receivedAt, call.payload());
                case "Heartbeat" -> heartbeat(stationId, eventId, receivedAt, call.payload());
                case "StatusNotification" -> status(stationId, eventId, receivedAt, call.payload());
                case "Authorize" -> authorize(call.payload());
                case "StartTransaction" -> start(stationId, eventId, receivedAt, call.payload());
                case "MeterValues" -> meterValues(stationId, eventId, receivedAt, call.payload());
                case "StopTransaction" -> stop(stationId, eventId, receivedAt, call.payload());
                default -> throw new OcppProtocolException(OcppErrorCode.NOT_IMPLEMENTED,
                        "Action not supported: " + call.action());
            };
        } catch (OcppProtocolException e) {
            throw e.withUniqueId(call.uniqueId());
        }
    }

    /**
     * Stable identity of a message: the same message re-sent yields the same event id, while a
     * different message that merely reuses a unique id (stations may restart their counters on
     * reboot) yields a different one.
     */
    public static UUID eventId(String stationId, OcppFrame.Call call) {
        return UUID.nameUUIDFromBytes(
                (stationId + ":" + call.uniqueId() + ":" + fingerprint(call)).getBytes(StandardCharsets.UTF_8));
    }

    /** SHA-256 over action and payload text; identical re-sends produce the identical fingerprint. */
    public static String fingerprint(OcppFrame.Call call) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((call.action() + "|" + call.payload()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", e);
        }
    }

    private Outcome boot(String stationId, UUID eventId, Instant receivedAt, JsonNode payload) {
        BootNotificationRequest request = OcppPayloads.read(payload, BootNotificationRequest.class);
        var event = new StationBooted(eventId, stationId, receivedAt, receivedAt, StationEvent.CURRENT_VERSION,
                request.chargePointVendor(), request.chargePointModel(), request.firmwareVersion());
        var response = new BootNotificationResponse(BootNotificationResponse.ACCEPTED, receivedAt,
                heartbeatIntervalSeconds);
        return new Outcome(OcppPayloads.toJson(response), Optional.of(event));
    }

    private Outcome heartbeat(String stationId, UUID eventId, Instant receivedAt, JsonNode payload) {
        OcppPayloads.read(payload, HeartbeatRequest.class);
        var event = new StationHeartbeat(eventId, stationId, receivedAt, receivedAt, StationEvent.CURRENT_VERSION);
        return new Outcome(OcppPayloads.toJson(new HeartbeatResponse(receivedAt)), Optional.of(event));
    }

    private Outcome status(String stationId, UUID eventId, Instant receivedAt, JsonNode payload) {
        StatusNotificationRequest request = OcppPayloads.read(payload, StatusNotificationRequest.class);
        Instant occurredAt = request.timestamp() != null ? request.timestamp() : receivedAt;
        var event = new StationStatusChanged(eventId, stationId, occurredAt, receivedAt,
                StationEvent.CURRENT_VERSION, request.connectorId(), request.connectorStatus(),
                request.errorCode());
        return new Outcome(OcppPayloads.toJson(new StatusNotificationResponse()), Optional.of(event));
    }

    private Outcome authorize(JsonNode payload) {
        AuthorizeRequest request = OcppPayloads.read(payload, AuthorizeRequest.class);
        return new Outcome(OcppPayloads.toJson(new AuthorizeResponse(tagInfo(request.idTag()))), Optional.empty());
    }

    /**
     * An unknown card still gets a transactionId and an {@code Invalid} idTagInfo (the station is
     * expected to stop), but no event is published: no session exists for it.
     */
    private Outcome start(String stationId, UUID eventId, Instant receivedAt, JsonNode payload) {
        StartTransactionRequest request = OcppPayloads.read(payload, StartTransactionRequest.class);
        IdTagInfo info = tagInfo(request.idTag());
        long transactionId;
        try {
            transactionId = transactionIds.next();
        } catch (TransactionIdUnavailableException e) {
            throw new OcppProtocolException(OcppErrorCode.INTERNAL_ERROR,
                    "Transaction ids are not available yet, please retry");
        }
        Optional<StationEvent> event = info.isAccepted()
                ? Optional.of(new TransactionStarted(eventId, stationId, request.timestamp(), receivedAt,
                StationEvent.CURRENT_VERSION, transactionId, request.connectorId(), request.idTag(),
                request.meterStart()))
                : Optional.empty();
        return new Outcome(OcppPayloads.toJson(new StartTransactionResponse(transactionId, info)), event);
    }

    private Outcome meterValues(String stationId, UUID eventId, Instant receivedAt, JsonNode payload) {
        MeterValuesRequest request = OcppPayloads.read(payload, MeterValuesRequest.class);
        MeterValuesRequest.Reading reading = request.latestReading();
        var event = new MeterValuesReceived(eventId, stationId, reading.timestamp(), receivedAt,
                StationEvent.CURRENT_VERSION, request.connectorId(), request.transactionId(),
                reading.energyWh(), reading.powerW());
        return new Outcome(OcppPayloads.toJson(new MeterValuesResponse()), Optional.of(event));
    }

    private Outcome stop(String stationId, UUID eventId, Instant receivedAt, JsonNode payload) {
        StopTransactionRequest request = OcppPayloads.read(payload, StopTransactionRequest.class);
        var event = new TransactionStopped(eventId, stationId, request.timestamp(), receivedAt,
                StationEvent.CURRENT_VERSION, request.transactionId(), request.idTag(), request.meterStop(),
                request.reason());
        IdTagInfo info = request.idTag() == null ? null : tagInfo(request.idTag());
        return new Outcome(OcppPayloads.toJson(new StopTransactionResponse(info)), Optional.of(event));
    }

    private IdTagInfo tagInfo(String idTag) {
        return cards.isKnown(idTag) ? IdTagInfo.accepted() : IdTagInfo.invalid();
    }
}
