package dev.chargeflow.session.cards;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** {@code auth_card} and {@code fleet}. */
public class CardRepository {

    private static final String CARD_COLUMNS = "id_tag, status, owner_name, fleet_id, monthly_limit, currency";

    private static final RowMapper<CardSnapshot> CARD = (rs, n) -> new CardSnapshot(
            rs.getString("id_tag"), CardStatus.valueOf(rs.getString("status")), rs.getString("owner_name"),
            rs.getObject("fleet_id", UUID.class), rs.getBigDecimal("monthly_limit"), rs.getString("currency"));

    private static final RowMapper<FleetSnapshot> FLEET = (rs, n) -> new FleetSnapshot(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getBigDecimal("monthly_limit"),
            rs.getString("currency"));

    private final JdbcClient jdbc;

    public CardRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The cards the gateway may accept, i.e. the content of the Redis card set. The one definition
     * shared by the startup sync and the reconciler.
     */
    public List<String> eligibleIdTags() {
        return jdbc.sql("SELECT id_tag FROM auth_card WHERE status = 'ACCEPTED'").query(String.class).list();
    }

    public boolean isEmpty() {
        return !jdbc.sql("SELECT EXISTS (SELECT 1 FROM auth_card)").query(Boolean.class).single();
    }

    public Optional<CardSnapshot> find(String idTag) {
        return jdbc.sql("SELECT " + CARD_COLUMNS + " FROM auth_card WHERE id_tag = :t")
                .param("t", idTag).query(CARD).optional();
    }

    public List<CardSnapshot> all() {
        return jdbc.sql("SELECT " + CARD_COLUMNS + " FROM auth_card ORDER BY id_tag").query(CARD).list();
    }

    public List<CardSnapshot> inFleet(UUID fleetId) {
        return jdbc.sql("SELECT " + CARD_COLUMNS + " FROM auth_card WHERE fleet_id = :f ORDER BY id_tag")
                .param("f", fleetId).query(CARD).list();
    }

    /** Inserts or replaces the card. */
    public void upsert(CardSnapshot card) {
        jdbc.sql("""
                        INSERT INTO auth_card (id_tag, status, owner_name, fleet_id, monthly_limit, currency)
                        VALUES (:t, :s, :o, :f, :l, :c)
                        ON CONFLICT (id_tag) DO UPDATE SET status = EXCLUDED.status, owner_name = EXCLUDED.owner_name,
                            fleet_id = EXCLUDED.fleet_id, monthly_limit = EXCLUDED.monthly_limit,
                            currency = EXCLUDED.currency
                        """)
                .param("t", card.idTag()).param("s", card.status().name()).param("o", card.ownerName())
                .param("f", card.fleetId()).param("l", card.monthlyLimit()).param("c", card.currency())
                .update();
    }

    /** Changes the status only if it is still {@code from}; true when it changed. */
    public boolean updateStatus(String idTag, CardStatus from, CardStatus to) {
        return jdbc.sql("UPDATE auth_card SET status = :to WHERE id_tag = :t AND status = :from")
                .param("t", idTag).param("from", from.name()).param("to", to.name()).update() == 1;
    }

    public Optional<FleetSnapshot> fleet(UUID id) {
        return jdbc.sql("SELECT id, name, monthly_limit, currency FROM fleet WHERE id = :id")
                .param("id", id).query(FLEET).optional();
    }

    /** @throws org.springframework.dao.DuplicateKeyException when the name is taken */
    public void insertFleet(FleetSnapshot fleet) {
        jdbc.sql("INSERT INTO fleet (id, name, monthly_limit, currency) VALUES (:id, :n, :l, :c)")
                .param("id", fleet.id()).param("n", fleet.name()).param("l", fleet.monthlyLimit())
                .param("c", fleet.currency()).update();
    }

    /**
     * The groups whose status could change without a new CDR: every group with a limit (a new month
     * clears it) or with a card at {@code LIMIT_REACHED}. Blocked cards are left alone.
     */
    public List<CardGroup> groupsToReconcile() {
        List<CardSnapshot> candidates = jdbc.sql("""
                SELECT c.id_tag, c.status, c.owner_name, c.fleet_id, c.monthly_limit, c.currency
                FROM auth_card c LEFT JOIN fleet f ON f.id = c.fleet_id
                WHERE c.status <> 'BLOCKED'
                  AND (c.status = 'LIMIT_REACHED' OR c.monthly_limit IS NOT NULL OR f.monthly_limit IS NOT NULL)
                ORDER BY c.id_tag
                """).query(CARD).list();
        Set<CardGroup> groups = new LinkedHashSet<>();
        for (CardSnapshot card : candidates) {
            groups.add(CardGroup.of(card));
        }
        return new ArrayList<>(groups);
    }
}
