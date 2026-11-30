package dev.chargeflow.common.event;

import com.fasterxml.jackson.databind.JsonNode;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class EventSerializationTest {

    private static final Instant T = Instant.parse("2026-01-15T10:15:30Z");

    private static List<StationEvent> allEvents() {
        UUID id = UUID.randomUUID();
        int v = StationEvent.CURRENT_VERSION;
        return List.of(
                new StationBooted(id, "CF-001", T, T, v, "Acme", "AC22", "1.0.0"),
                new StationStatusChanged(id, "CF-001", T, T, v, 1, ConnectorStatus.CHARGING, "NoError"),
                new TransactionStarted(id, "CF-001", T, T, v, 42L, 1, "CARD-1", 1000L),
                new MeterValuesReceived(id, "CF-001", T, T, v, 1, 42L, 1500L, 7400),
                new MeterValuesReceived(id, "CF-001", T, T, v, 1, null, 1500L, null),
                new TransactionStopped(id, "CF-001", T, T, v, 42L, "CARD-1", 2000L, "Local"),
                new StationHeartbeat(id, "CF-001", T, T, v));
    }

    @Test
    void everyStationEventRoundTripsThroughJsonAsStationEvent() throws Exception {
        for (StationEvent event : allEvents()) {
            String json = ChargeFlowJson.mapper().writeValueAsString(event);
            StationEvent parsed = ChargeFlowJson.mapper().readValue(json, StationEvent.class);
            assertThat(parsed).isEqualTo(event);
        }
    }

    @Test
    void jsonCarriesTypeDiscriminatorAndIsoTimestamps() throws Exception {
        String json = ChargeFlowJson.mapper().writeValueAsString(allEvents().get(0));
        JsonNode node = ChargeFlowJson.mapper().readTree(json);
        assertThat(node.get("type").asText()).isEqualTo("StationBooted");
        assertThat(node.get("occurredAt").asText()).isEqualTo("2026-01-15T10:15:30Z");
        assertThat(node.get("version").asInt()).isEqualTo(1);
    }

    @Test
    void unknownPropertiesAreIgnoredForForwardCompatibility() throws Exception {
        String json = """
                {"type":"StationHeartbeat","eventId":"%s","stationId":"CF-001",
                 "occurredAt":"2026-01-15T10:15:30Z","receivedAt":"2026-01-15T10:15:31Z",
                 "version":1,"addedInTheFuture":"x"}
                """.formatted(UUID.randomUUID());
        StationEvent parsed = ChargeFlowJson.mapper().readValue(json, StationEvent.class);
        assertThat(parsed).isInstanceOf(StationHeartbeat.class);
    }

    @Test
    void moneyKeepsItsScaleThroughJson() throws Exception {
        var cdr = new ChargeDetailRecord(UUID.randomUUID(), UUID.randomUUID(), "CF-001",
                12_345L, new BigDecimal("4.20"), "EUR", 3, T, ChargeDetailRecord.CURRENT_VERSION);
        String json = ChargeFlowJson.mapper().writeValueAsString(cdr);
        ChargeDetailRecord parsed = ChargeFlowJson.mapper().readValue(json, ChargeDetailRecord.class);
        assertThat(parsed.amount()).isEqualByComparingTo("4.20");
        assertThat(parsed).isEqualTo(cdr);
    }

    @Test
    void sessionCompletedRoundTrips() throws Exception {
        var event = new SessionCompleted(UUID.randomUUID(), UUID.randomUUID(), "CF-001", 1, "CARD-1",
                T, T.plusSeconds(1800), T.plusSeconds(1500), 11_000L, SessionCompleted.CURRENT_VERSION);
        String json = ChargeFlowJson.mapper().writeValueAsString(event);
        assertThat(ChargeFlowJson.mapper().readValue(json, SessionCompleted.class)).isEqualTo(event);
    }

    @Test
    void deadLetterTopicNamesFollowConvention() {
        assertThat(Topics.dlt(Topics.STATION_EVENTS)).isEqualTo("ocpp.station-events.dlt");
        assertThat(Topics.dlt(Topics.SESSION_COMPLETED)).isEqualTo("session.completed.dlt");
    }
}
