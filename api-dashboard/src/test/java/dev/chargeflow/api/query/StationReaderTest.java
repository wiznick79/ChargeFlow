package dev.chargeflow.api.query;

import dev.chargeflow.api.model.ConnectorView;
import dev.chargeflow.api.model.StationView;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StationReaderTest {

    @Test
    void mapsTheRedisHashToAStationView() {
        Map<Object, Object> hash = new HashMap<>();
        hash.put("status", "AVAILABLE");
        hash.put("vendor", "Acme");
        hash.put("model", "AC22");
        hash.put("firmwareVersion", "1.0.0");
        hash.put("lastSeen", "2026-03-01T10:00:00Z");
        hash.put("lastHeartbeat", "2026-03-01T09:59:00Z");
        hash.put("latestPowerW", "7200");
        hash.put("latestEnergyWh", "36794");
        hash.put("activeSessionId", "abc");
        hash.put("connector.0.status", "AVAILABLE");   // station level, not a connector
        hash.put("connector.2.status", "CHARGING");
        hash.put("connector.2.session", "abc");
        hash.put("connector.2.powerW", "7200");
        hash.put("connector.1.status", "AVAILABLE");

        StationView view = StationReader.fromHash("CF-001", hash, true);

        assertThat(view.id()).isEqualTo("CF-001");
        assertThat(view.online()).isTrue();
        assertThat(view.status()).isEqualTo("AVAILABLE");
        assertThat(view.lastSeen()).isEqualTo(Instant.parse("2026-03-01T10:00:00Z"));
        assertThat(view.lastHeartbeat()).isEqualTo(Instant.parse("2026-03-01T09:59:00Z"));
        assertThat(view.latestPowerW()).isEqualTo(7200);
        assertThat(view.latestEnergyWh()).isEqualTo(36794L);
        assertThat(view.activeSessionId()).isEqualTo("abc");
        assertThat(view.connectors()).containsExactly(
                new ConnectorView(1, "AVAILABLE", null, null),
                new ConnectorView(2, "CHARGING", "abc", 7200));
    }

    @Test
    void anEmptyHashGivesAStationWithNothingKnown() {
        StationView view = StationReader.fromHash("CF-009", Map.of(), false);

        assertThat(view.online()).isFalse();
        assertThat(view.status()).isNull();
        assertThat(view.lastSeen()).isNull();
        assertThat(view.latestPowerW()).isNull();
        assertThat(view.connectors()).isEmpty();
    }

    @Test
    void garbageValuesBecomeNullInsteadOfFailingTheWholeList() {
        Map<Object, Object> hash = Map.of("lastSeen", "yesterday", "latestPowerW", "lots",
                "latestEnergyWh", "n/a", "connector.1.powerW", "x");

        StationView view = StationReader.fromHash("CF-010", hash, true);

        assertThat(view.lastSeen()).isNull();
        assertThat(view.latestPowerW()).isNull();
        assertThat(view.latestEnergyWh()).isNull();
        assertThat(view.connectors()).containsExactly(new ConnectorView(1, null, null, null));
    }
}
