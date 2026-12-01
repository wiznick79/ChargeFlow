package dev.chargeflow.ocpi.mapping;

import dev.chargeflow.common.event.ConnectorStatus;
import dev.chargeflow.ocpi.model.EvseStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** OCPP 1.6 connector status to OCPI 2.2.1 EVSE status, one row per {@link ConnectorStatus} (ADR 0012). */
class EvseStatusMapperTest {

    static final Map<ConnectorStatus, EvseStatus> TABLE = new EnumMap<>(Map.of(
            ConnectorStatus.AVAILABLE, EvseStatus.AVAILABLE,
            ConnectorStatus.PREPARING, EvseStatus.BLOCKED,
            ConnectorStatus.CHARGING, EvseStatus.CHARGING,
            ConnectorStatus.FINISHING, EvseStatus.CHARGING,
            ConnectorStatus.UNAVAILABLE, EvseStatus.INOPERATIVE,
            ConnectorStatus.FAULTED, EvseStatus.OUTOFORDER));

    @ParameterizedTest
    @EnumSource(ConnectorStatus.class)
    void everyConnectorStatusHasItsOcpiStatus(ConnectorStatus status) {
        assertThat(TABLE).as("table row for %s", status).containsKey(status);
        assertThat(EvseStatusMapper.of(status)).isEqualTo(TABLE.get(status));
    }

    @ParameterizedTest
    @EnumSource(ConnectorStatus.class)
    void theRedisValueIsTheEnumName(ConnectorStatus status) {
        assertThat(EvseStatusMapper.fromLiveState(status.name(), true)).isEqualTo(TABLE.get(status));
    }

    @Test
    void anOfflineStationIsUnknown() {
        assertThat(EvseStatusMapper.fromLiveState("AVAILABLE", false)).isEqualTo(EvseStatus.UNKNOWN);
    }

    @Test
    void aMissingOrUnrecognisedStatusIsUnknown() {
        assertThat(EvseStatusMapper.fromLiveState(null, true)).isEqualTo(EvseStatus.UNKNOWN);
        assertThat(EvseStatusMapper.fromLiveState("SuspendedEV", true)).isEqualTo(EvseStatus.UNKNOWN);
    }
}
