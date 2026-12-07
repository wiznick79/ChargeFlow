package dev.chargeflow.gateway.ocpp;

import tools.jackson.databind.JsonNode;
import dev.chargeflow.common.event.ConnectorStatus;
import dev.chargeflow.common.event.MeterValuesReceived;
import dev.chargeflow.common.event.StationBooted;
import dev.chargeflow.common.event.StationHeartbeat;
import dev.chargeflow.common.event.StationStatusChanged;
import dev.chargeflow.common.event.TransactionStarted;
import dev.chargeflow.common.event.TransactionStopped;
import dev.chargeflow.common.json.ChargeFlowJson;
import dev.chargeflow.common.ocpp.OcppErrorCode;
import dev.chargeflow.common.ocpp.OcppFrame;
import dev.chargeflow.common.ocpp.OcppProtocolException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OcppRequestHandlerTest {

    private static final Instant NOW = Instant.parse("2026-03-01T12:00:00Z");
    private static final String STATION = "CF-001";

    private final AtomicLong ids = new AtomicLong(100);
    private final Set<String> knownCards = Set.of("CARD-1");
    private final OcppRequestHandler handler = new OcppRequestHandler(
            Clock.fixed(NOW, ZoneOffset.UTC), knownCards::contains, ids::incrementAndGet, 60);

    private static OcppFrame.Call call(String uniqueId, String action, String payload) {
        try {
            return new OcppFrame.Call(uniqueId, action, ChargeFlowJson.mapper().readTree(payload));
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Test
    void bootNotificationIsAcceptedAndPublished() {
        var outcome = handler.handle(STATION, call("u1", "BootNotification",
                "{\"chargePointVendor\":\"Acme\",\"chargePointModel\":\"AC22\",\"firmwareVersion\":\"1.2\"}"));

        JsonNode response = outcome.responsePayload();
        assertThat(response.get("status").asString()).isEqualTo("Accepted");
        assertThat(response.get("interval").asInt()).isEqualTo(60);
        assertThat(response.get("currentTime").asString()).isEqualTo("2026-03-01T12:00:00Z");
        assertThat(outcome.event()).get().isInstanceOfSatisfying(StationBooted.class, e -> {
            assertThat(e.stationId()).isEqualTo(STATION);
            assertThat(e.vendor()).isEqualTo("Acme");
            assertThat(e.firmwareVersion()).isEqualTo("1.2");
            assertThat(e.receivedAt()).isEqualTo(NOW);
        });
    }

    @Test
    void heartbeatRepliesWithCurrentTime() {
        var outcome = handler.handle(STATION, call("u2", "Heartbeat", "{}"));

        assertThat(outcome.responsePayload().get("currentTime").asString()).isEqualTo("2026-03-01T12:00:00Z");
        assertThat(outcome.event()).get().isInstanceOf(StationHeartbeat.class);
    }

    @Test
    void statusNotificationUsesStationTimestampWhenPresent() {
        var outcome = handler.handle(STATION, call("u3", "StatusNotification", """
                {"connectorId":1,"errorCode":"NoError","status":"Charging","timestamp":"2026-03-01T11:59:00Z"}"""));

        assertThat(outcome.responsePayload().isEmpty()).isTrue();
        assertThat(outcome.event()).get().isInstanceOfSatisfying(StationStatusChanged.class, e -> {
            assertThat(e.status()).isEqualTo(ConnectorStatus.CHARGING);
            assertThat(e.occurredAt()).isEqualTo(Instant.parse("2026-03-01T11:59:00Z"));
            assertThat(e.receivedAt()).isEqualTo(NOW);
        });
    }

    @Test
    void authorizeAcceptsKnownAndRejectsUnknownCardsWithoutEvents() {
        var known = handler.handle(STATION, call("u4", "Authorize", "{\"idTag\":\"CARD-1\"}"));
        var unknown = handler.handle(STATION, call("u5", "Authorize", "{\"idTag\":\"NOPE\"}"));

        assertThat(known.responsePayload().at("/idTagInfo/status").asString()).isEqualTo("Accepted");
        assertThat(unknown.responsePayload().at("/idTagInfo/status").asString()).isEqualTo("Invalid");
        assertThat(known.event()).isEmpty();
        assertThat(unknown.event()).isEmpty();
    }

    @Test
    void startTransactionAllocatesIdAndPublishesEvent() {
        var outcome = handler.handle(STATION, call("u6", "StartTransaction", """
                {"connectorId":2,"idTag":"CARD-1","meterStart":1000,"timestamp":"2026-03-01T11:58:00Z"}"""));

        assertThat(outcome.responsePayload().get("transactionId").asLong()).isEqualTo(101);
        assertThat(outcome.responsePayload().at("/idTagInfo/status").asString()).isEqualTo("Accepted");
        assertThat(outcome.event()).get().isInstanceOfSatisfying(TransactionStarted.class, e -> {
            assertThat(e.transactionId()).isEqualTo(101);
            assertThat(e.connectorId()).isEqualTo(2);
            assertThat(e.meterStartWh()).isEqualTo(1000);
            assertThat(e.occurredAt()).isEqualTo(Instant.parse("2026-03-01T11:58:00Z"));
        });
    }

    @Test
    void startTransactionIsAnInternalErrorWhenNoIdCanBeIssued() {
        var unseeded = new OcppRequestHandler(Clock.fixed(NOW, ZoneOffset.UTC), knownCards::contains,
                () -> {
                    throw new TransactionIdUnavailableException("not seeded");
                }, 60);

        assertThatThrownBy(() -> unseeded.handle(STATION, call("u12", "StartTransaction", """
                {"connectorId":2,"idTag":"CARD-1","meterStart":1000,"timestamp":"2026-03-01T11:58:00Z"}""")))
                .isInstanceOfSatisfying(OcppProtocolException.class, e -> {
                    assertThat(e.code()).isEqualTo(OcppErrorCode.INTERNAL_ERROR);
                    assertThat(e.getMessage()).contains("please retry");
                    assertThat(e.uniqueIdOrUnknown()).isEqualTo("u12");
                });
    }

    @Test
    void startTransactionWithUnknownCardIsInvalidAndPublishesNothing() {
        var outcome = handler.handle(STATION, call("u7", "StartTransaction", """
                {"connectorId":1,"idTag":"NOPE","meterStart":0,"timestamp":"2026-03-01T11:58:00Z"}"""));

        assertThat(outcome.responsePayload().at("/idTagInfo/status").asString()).isEqualTo("Invalid");
        assertThat(outcome.event()).isEmpty();
    }

    @Test
    void meterValuesProduceEnergyAndPower() {
        var outcome = handler.handle(STATION, call("u8", "MeterValues", """
                {"connectorId":1,"transactionId":101,"meterValue":[{"timestamp":"2026-03-01T11:59:30Z",
                 "sampledValue":[{"value":"1250"},{"value":"7400","measurand":"Power.Active.Import","unit":"W"}]}]}"""));

        assertThat(outcome.event()).get().isInstanceOfSatisfying(MeterValuesReceived.class, e -> {
            assertThat(e.transactionId()).isEqualTo(101L);
            assertThat(e.energyWh()).isEqualTo(1250);
            assertThat(e.powerW()).isEqualTo(7400);
        });
    }

    @Test
    void stopTransactionPublishesEventAndOmitsIdTagInfoWhenNoIdTag() {
        var outcome = handler.handle(STATION, call("u9", "StopTransaction", """
                {"transactionId":101,"meterStop":3000,"timestamp":"2026-03-01T12:00:00Z","reason":"Local"}"""));

        assertThat(outcome.responsePayload().has("idTagInfo")).isFalse();
        assertThat(outcome.event()).get().isInstanceOfSatisfying(TransactionStopped.class, e -> {
            assertThat(e.transactionId()).isEqualTo(101);
            assertThat(e.meterStopWh()).isEqualTo(3000);
            assertThat(e.reason()).isEqualTo("Local");
        });
    }

    @Test
    void eventIdIsDeterministicPerStationUniqueIdAndContent() {
        var first = handler.handle(STATION, call("same", "Heartbeat", "{}")).event().orElseThrow();
        var again = handler.handle(STATION, call("same", "Heartbeat", "{}")).event().orElseThrow();
        var otherStation = handler.handle("CF-002", call("same", "Heartbeat", "{}")).event().orElseThrow();
        var otherId = handler.handle(STATION, call("different", "Heartbeat", "{}")).event().orElseThrow();

        assertThat(again.eventId()).isEqualTo(first.eventId());
        assertThat(otherStation.eventId()).isNotEqualTo(first.eventId());
        assertThat(otherId.eventId()).isNotEqualTo(first.eventId());
    }

    @Test
    void aDifferentMessageReusingAnOldUniqueIdGetsADifferentEventId() {
        String body = "{\"connectorId\":1,\"errorCode\":\"NoError\",\"status\":\"%s\"}";
        var available = handler.handle(STATION, call("1", "StatusNotification", body.formatted("Available")))
                .event().orElseThrow();
        var charging = handler.handle(STATION, call("1", "StatusNotification", body.formatted("Charging")))
                .event().orElseThrow();

        assertThat(charging.eventId()).isNotEqualTo(available.eventId());
    }

    @Test
    void unknownActionIsNotImplementedAndCarriesTheCallId() {
        assertThatThrownBy(() -> handler.handle(STATION, call("u10", "ReserveNow", "{}")))
                .isInstanceOfSatisfying(OcppProtocolException.class, e -> {
                    assertThat(e.code()).isEqualTo(OcppErrorCode.NOT_IMPLEMENTED);
                    assertThat(e.uniqueIdOrUnknown()).isEqualTo("u10");
                });
    }

    /** SUPPORTED_ACTIONS bounds the gateway's metric tags, so it must list exactly the actions handled. */
    @Test
    void everySupportedActionIsHandled() {
        for (String action : OcppRequestHandler.SUPPORTED_ACTIONS) {
            try {
                handler.handle(STATION, call("u-" + action, action, "{}"));
            } catch (OcppProtocolException invalidPayload) {
                assertThat(invalidPayload.code()).as(action).isNotEqualTo(OcppErrorCode.NOT_IMPLEMENTED);
            }
        }
    }

    @Test
    void invalidPayloadCarriesTheCallId() {
        assertThatThrownBy(() -> handler.handle(STATION, call("u11", "Authorize", "{}")))
                .isInstanceOfSatisfying(OcppProtocolException.class, e -> {
                    assertThat(e.code()).isEqualTo(OcppErrorCode.OCCURRENCE_CONSTRAINT_VIOLATION);
                    assertThat(e.uniqueIdOrUnknown()).isEqualTo("u11");
                });
    }
}
