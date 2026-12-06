package dev.chargeflow.simulator;

import tools.jackson.databind.JsonNode;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SimulatedStationTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-03-01T10:00:00Z"), ZoneOffset.UTC);

    record Sent(String action, JsonNode payload, boolean duplicate) {
    }

    /** Answers like a happy gateway and records every call. */
    static class FakeLink implements StationLink {
        final List<Sent> sent = new ArrayList<>();
        final String authorizeStatus;
        boolean connected;
        int connects;
        int aborts;

        FakeLink(String authorizeStatus) {
            this.authorizeStatus = authorizeStatus;
        }

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public void connect() {
            connected = true;
            connects++;
        }

        @Override
        public JsonNode call(String action, Object payload, boolean duplicate) {
            var mapper = ChargeFlowJson.mapper();
            sent.add(new Sent(action, mapper.valueToTree(payload), duplicate));
            String reply = switch (action) {
                case "BootNotification" -> "{\"status\":\"Accepted\",\"interval\":60}";
                case "Authorize" -> "{\"idTagInfo\":{\"status\":\"" + authorizeStatus + "\"}}";
                case "StartTransaction" -> "{\"transactionId\":7,\"idTagInfo\":{\"status\":\"Accepted\"}}";
                default -> "{}";
            };
            try {
                return mapper.readTree(reply);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void abort() {
            connected = false;
            aborts++;
        }

        @Override
        public void close() {
            connected = false;
        }

        List<String> actions() {
            return sent.stream().map(Sent::action).toList();
        }

        List<Sent> of(String action) {
            return sent.stream().filter(s -> s.action().equals(action)).toList();
        }
    }

    private static SimulatorProperties props(int meterValues, SimulatorProperties.Failure failure) {
        return new SimulatorProperties(true, "ws://unused", 1, "CF-", 2, Duration.ofSeconds(5), meterValues,
                Duration.ofSeconds(1), 1, 60, Duration.ofSeconds(1), 10, 42L, List.of("CARD-001"), failure, "", 1, "");
    }

    private static final SimulatorProperties.Failure NO_FAILURES = new SimulatorProperties.Failure(0, 0, 0);

    private static FakeLink run(SimulatorProperties props, String authorizeStatus, long seed) {
        var link = new FakeLink(authorizeStatus);
        new SimulatedStation("CF-001", props, link, CLOCK, seed, d -> { }).run();
        return link;
    }

    @Test
    void happySessionFollowsTheOcppScript() {
        FakeLink link = run(props(3, NO_FAILURES), "Accepted", 1);

        assertThat(link.actions()).containsSubsequence(
                "BootNotification", "StatusNotification", "Authorize", "StartTransaction",
                "MeterValues", "MeterValues", "MeterValues", "StopTransaction", "Heartbeat");
        assertThat(link.of("MeterValues")).hasSize(3);
        assertThat(link.of("StopTransaction")).hasSize(1);
        assertThat(link.of("StartTransaction").get(0).payload().get("idTag").asString()).isEqualTo("CARD-001");
        assertThat(link.connects).isEqualTo(1);
    }

    @Test
    void meterEnergyIncreasesFromTheStartReadingToTheStopReading() {
        FakeLink link = run(props(5, NO_FAILURES), "Accepted", 1);

        long start = link.of("StartTransaction").get(0).payload().get("meterStart").asLong();
        List<Long> readings = link.of("MeterValues").stream()
                .map(s -> s.payload().at("/meterValue/0/sampledValue/0/value").asLong()).toList();
        long stop = link.of("StopTransaction").get(0).payload().get("meterStop").asLong();

        assertThat(readings).isSorted().doesNotHaveDuplicates();
        assertThat(readings.get(0)).isGreaterThan(start);
        assertThat(stop).isEqualTo(readings.get(readings.size() - 1));
    }

    @Test
    void allMessagesOfASessionReferenceTheTransactionTheGatewayAllocated() {
        FakeLink link = run(props(2, NO_FAILURES), "Accepted", 1);

        link.of("MeterValues").forEach(s -> assertThat(s.payload().get("transactionId").asLong()).isEqualTo(7));
        assertThat(link.of("StopTransaction").get(0).payload().get("transactionId").asLong()).isEqualTo(7);
    }

    @Test
    void timestampsAdvanceBySimulatedTimePerTick() {
        FakeLink link = run(props(2, NO_FAILURES), "Accepted", 1);

        // 5 s real interval × 60 acceleration = 300 simulated seconds per tick
        List<Instant> times = link.of("MeterValues").stream()
                .map(s -> Instant.parse(s.payload().at("/meterValue/0/timestamp").asString())).toList();
        assertThat(times.get(0)).isEqualTo(CLOCK.instant().plusSeconds(300));
        assertThat(times.get(1)).isEqualTo(CLOCK.instant().plusSeconds(600));
    }

    @Test
    void stopIsTimestampedWithinTheIdleWindowAfterTheLastReading() {
        FakeLink link = run(props(2, NO_FAILURES), "Accepted", 1);

        Instant lastReading = Instant.parse(link.of("MeterValues").get(1).payload()
                .at("/meterValue/0/timestamp").asString());
        Instant stop = Instant.parse(link.of("StopTransaction").get(0).payload().get("timestamp").asString());

        assertThat(stop).isBetween(lastReading, lastReading.plusSeconds(10 * 60));
    }

    @Test
    void rejectedCardEndsTheSessionWithoutStartingATransaction() {
        FakeLink link = run(props(3, NO_FAILURES), "Invalid", 1);

        assertThat(link.actions()).contains("Authorize").doesNotContain("StartTransaction", "MeterValues");
    }

    /** The gateway answers StartTransaction with a CALLERROR while its counter is unseeded: retry, no crash. */
    @Test
    void aCallErrorOnStartTransactionReconnectsAndTheNextSessionSucceeds() {
        var link = new FakeLink("Accepted") {
            private boolean rejected;

            @Override
            public JsonNode call(String action, Object payload, boolean duplicate) {
                if (action.equals("StartTransaction") && !rejected) {
                    rejected = true;
                    super.call(action, payload, duplicate);
                    throw new OcppCallException("StartTransaction rejected: InternalError retry");
                }
                return super.call(action, payload, duplicate);
            }
        };
        var props = propsWithCards(2, "CARD-001");

        new SimulatedStation("CF-001", props, link, CLOCK, 1, d -> { }).run();

        assertThat(link.of("StartTransaction")).hasSize(2);
        assertThat(link.aborts).isGreaterThanOrEqualTo(1);
        assertThat(link.of("StopTransaction")).hasSize(1);
    }

    @Test
    void sameSeedProducesTheSameMessages() {
        var failures = new SimulatorProperties.Failure(0.1, 0.1, 0.3);

        FakeLink a = run(props(6, failures), "Accepted", 99);
        FakeLink b = run(props(6, failures), "Accepted", 99);

        assertThat(a.sent).isEqualTo(b.sent);
    }

    @Test
    void certainFaultEndsTheSessionEarlyWithAFaultedStatusAndStop() {
        FakeLink link = run(props(5, new SimulatorProperties.Failure(0, 1, 0)), "Accepted", 1);

        assertThat(link.of("MeterValues")).isEmpty();
        assertThat(link.of("StatusNotification"))
                .anySatisfy(s -> assertThat(s.payload().get("status").asString()).isEqualTo("Faulted"));
        assertThat(link.of("StopTransaction").get(0).payload().get("reason").asString()).isEqualTo("EmergencyStop");
    }

    @Test
    void certainDuplicateFlagsEveryCall() {
        FakeLink link = run(props(2, new SimulatorProperties.Failure(0, 0, 1)), "Accepted", 1);

        // BootNotification is never duplicated; everything after it is
        assertThat(link.of("MeterValues")).allMatch(Sent::duplicate);
        assertThat(link.of("StartTransaction")).allMatch(Sent::duplicate);
    }

    @Test
    void disconnectReconnectsBootsAgainAndFinishesTheSession() {
        FakeLink link = run(props(2, new SimulatorProperties.Failure(1, 0, 0)), "Accepted", 1);

        assertThat(link.aborts).isGreaterThanOrEqualTo(1);
        assertThat(link.connects).isGreaterThan(1);
        assertThat(link.of("BootNotification").size()).isEqualTo(link.connects);
        assertThat(link.of("StopTransaction")).hasSize(1);
        assertThat(link.of("MeterValues")).hasSize(2);
    }

    /** Three cards, three sessions per station, so a station's card can be seen to stay the same. */
    private static SimulatorProperties propsWithCards(int sessions, String... cards) {
        return new SimulatorProperties(true, "ws://unused", 3, "CF-", 2, Duration.ofSeconds(5), 1,
                Duration.ofSeconds(1), sessions, 60, Duration.ofSeconds(1), 10, 42L, List.of(cards), NO_FAILURES, "", 1, "");
    }

    private static FakeLink runStation(SimulatorProperties props, int stationIndex, long seed) {
        var link = new FakeLink("Accepted");
        new SimulatedStation("CF-00" + (stationIndex + 1), props, link, CLOCK, seed, stationIndex, d -> { }).run();
        return link;
    }

    private static List<String> cardsUsed(FakeLink link) {
        return link.of("StartTransaction").stream().map(s -> s.payload().get("idTag").asString()).toList();
    }

    @Test
    void aStationUsesTheSameCardForEverySessionAndStationsGetDifferentOnes() {
        var props = propsWithCards(6, "CARD-001", "CARD-002", "CARD-003");

        // whatever the seed: the card depends on the station, not on the random stream
        for (long seed : new long[]{1, 2, 3}) {
            assertThat(cardsUsed(runStation(props, 0, seed))).hasSize(6).containsOnly("CARD-001");
            assertThat(cardsUsed(runStation(props, 1, seed))).hasSize(6).containsOnly("CARD-002");
            assertThat(cardsUsed(runStation(props, 2, seed))).hasSize(6).containsOnly("CARD-003");
        }
    }

    @Test
    void stationsBeyondTheNumberOfCardsShareThemInTurn() {
        var props = propsWithCards(2, "CARD-001", "CARD-002");

        assertThat(cardsUsed(runStation(props, 2, 1))).containsOnly("CARD-001");
        assertThat(cardsUsed(runStation(props, 3, 1))).containsOnly("CARD-002");
    }
}
