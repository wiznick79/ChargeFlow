package dev.chargeflow.api.query;

import dev.chargeflow.api.model.StatsSummary;
import dev.chargeflow.api.model.StatsSummary.Revenue;
import dev.chargeflow.api.model.StatsSummary.SessionCounts;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;

/** Aggregates over sessions and CDRs; station counts come from {@link StationReader}. */
public class StatsQueries {

    private final JdbcClient jdbc;
    private final StationReader stations;

    public StatsQueries(JdbcClient jdbc, StationReader stations) {
        this.jdbc = jdbc;
        this.stations = stations;
    }

    public StatsSummary summary() {
        long[] counts = new long[3]; // active, completed, incomplete
        long[] energy = new long[1];
        jdbc.sql("SELECT status, count(*) AS n, COALESCE(sum(energy_wh), 0) AS wh"
                        + " FROM session.charging_session GROUP BY status")
                .query(rs -> {
                    long n = rs.getLong("n");
                    switch (rs.getString("status")) {
                        case "ACTIVE" -> counts[0] = n;
                        case "COMPLETED" -> {
                            counts[1] = n;
                            energy[0] = rs.getLong("wh"); // only finished sessions have final energy
                        }
                        case "INCOMPLETE" -> counts[2] = n;
                        default -> { }
                    }
                });

        List<Revenue> revenue = jdbc.sql("SELECT currency, sum(amount) AS total FROM billing.charge_detail_record"
                        + " GROUP BY currency ORDER BY currency")
                .query((rs, row) -> new Revenue(rs.getString("currency").trim(), rs.getBigDecimal("total")))
                .list();
        long cdrCount = jdbc.sql("SELECT count(*) FROM billing.charge_detail_record").query(Long.class).single();

        return new StatsSummary(energy[0],
                new SessionCounts(counts[0] + counts[1] + counts[2], counts[0], counts[1], counts[2]),
                cdrCount, revenue, stations.countOnline(), stations.countKnown());
    }
}
