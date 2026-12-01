package dev.chargeflow.ocpi.query;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A row of {@code billing.charge_detail_record} plus the connector of its session
 * ({@code session.charging_session.connector_id}; null if the session row is missing).
 */
public record CdrRow(UUID id, UUID sessionId, String stationId, Integer connectorId, String idTag,
                     Instant startedAt, Instant stoppedAt, long energyWh, int idleMinutes,
                     BigDecimal energyAmount, BigDecimal startFee, BigDecimal idleFee, BigDecimal amount,
                     String currency, Instant createdAt) {
}
