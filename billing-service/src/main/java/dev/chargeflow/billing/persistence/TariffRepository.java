package dev.chargeflow.billing.persistence;

import dev.chargeflow.billing.domain.Tariff;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

public class TariffRepository {

    private final JdbcClient jdbc;

    public TariffRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The tariff in force at {@code at}: the one with the latest valid_from not after it. */
    public Optional<Tariff> findApplicable(Instant at) {
        return jdbc.sql("""
                        SELECT version, price_per_kwh, start_fee, idle_fee_per_min, currency, valid_from
                        FROM tariff
                        WHERE valid_from <= :at
                        ORDER BY valid_from DESC, version DESC
                        LIMIT 1""")
                .param("at", at.atOffset(ZoneOffset.UTC))
                .query((rs, row) -> new Tariff(
                        rs.getInt("version"),
                        rs.getBigDecimal("price_per_kwh"),
                        rs.getBigDecimal("start_fee"),
                        rs.getBigDecimal("idle_fee_per_min"),
                        rs.getString("currency").trim(),
                        rs.getObject("valid_from", OffsetDateTime.class).toInstant()))
                .optional();
    }
}
