package dev.chargeflow.session.cards;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** {@code card_spend}, {@code cdr_applied}, the advisory lock and the session-to-card lookup. */
public class SpendRepository {

    /** A session row; {@code idTag} is null when the session was started without a card. */
    public record SessionCard(String idTag) {
    }

    private final JdbcClient jdbc;

    public SpendRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Empty when there is no such session. */
    public Optional<SessionCard> cardOfSession(UUID sessionId) {
        return jdbc.sql("SELECT id_tag FROM charging_session WHERE id = :id").param("id", sessionId)
                .query((rs, n) -> new SessionCard(rs.getString("id_tag"))).optional();
    }

    /**
     * Takes a transaction-scoped advisory lock (released at commit or rollback). The key is a 64-bit hash
     * of the text; a collision only serializes two unrelated groups.
     */
    public void lock(String key) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", key).query().listOfRows();
    }

    /** Records the CDR id; false when it was recorded before (a redelivery or replay). */
    public boolean markApplied(UUID cdrId) {
        return jdbc.sql("INSERT INTO cdr_applied (cdr_id) VALUES (:id) ON CONFLICT DO NOTHING")
                .param("id", cdrId).update() == 1;
    }

    public void add(String idTag, LocalDate periodStart, String currency, BigDecimal amount) {
        jdbc.sql("""
                        INSERT INTO card_spend (id_tag, period_start, currency, amount) VALUES (:t, :p, :c, :a)
                        ON CONFLICT (id_tag, period_start, currency) DO UPDATE SET amount = card_spend.amount + EXCLUDED.amount
                        """)
                .param("t", idTag).param("p", periodStart).param("c", currency).param("a", amount).update();
    }

    /** The card's spend in the month starting at {@code periodStart}, by currency. */
    public Map<String, BigDecimal> spendOfCard(String idTag, LocalDate periodStart) {
        Map<String, BigDecimal> byCurrency = new HashMap<>();
        jdbc.sql("SELECT currency, amount FROM card_spend WHERE id_tag = :t AND period_start = :p")
                .param("t", idTag).param("p", periodStart)
                .query(rs -> {
                    byCurrency.put(rs.getString("currency"), rs.getBigDecimal("amount"));
                });
        return byCurrency;
    }

    /** The spend of every current card of the fleet in the month: id tag → currency → amount. */
    public Map<String, Map<String, BigDecimal>> spendOfFleet(UUID fleetId, LocalDate periodStart) {
        Map<String, Map<String, BigDecimal>> byCard = new HashMap<>();
        jdbc.sql("""
                        SELECT s.id_tag, s.currency, s.amount FROM card_spend s JOIN auth_card c ON c.id_tag = s.id_tag
                        WHERE c.fleet_id = :f AND s.period_start = :p
                        """)
                .param("f", fleetId).param("p", periodStart)
                .query(rs -> {
                    byCard.computeIfAbsent(rs.getString("id_tag"), k -> new HashMap<>())
                            .put(rs.getString("currency"), rs.getBigDecimal("amount"));
                });
        return byCard;
    }

    /** The spend of every card in the month: id tag → currency → amount. */
    public Map<String, Map<String, BigDecimal>> spendOfAll(LocalDate periodStart) {
        Map<String, Map<String, BigDecimal>> byCard = new HashMap<>();
        jdbc.sql("SELECT id_tag, currency, amount FROM card_spend WHERE period_start = :p")
                .param("p", periodStart)
                .query(rs -> {
                    byCard.computeIfAbsent(rs.getString("id_tag"), k -> new HashMap<>())
                            .put(rs.getString("currency"), rs.getBigDecimal("amount"));
                });
        return byCard;
    }
}
