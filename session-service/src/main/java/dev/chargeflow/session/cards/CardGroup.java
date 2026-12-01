package dev.chargeflow.session.cards;

import java.util.UUID;

/**
 * The unit of limit evaluation: all cards of one fleet (their spend adds up to the fleet limit), or a
 * single card without a fleet. Its {@link #lockKey()} serializes evaluations of the group.
 */
public record CardGroup(UUID fleetId, String idTag) {

    public static CardGroup ofFleet(UUID fleetId) {
        return new CardGroup(fleetId, null);
    }

    public static CardGroup ofCard(String idTag) {
        return new CardGroup(null, idTag);
    }

    public static CardGroup of(CardSnapshot card) {
        return card.fleetId() != null ? ofFleet(card.fleetId()) : ofCard(card.idTag());
    }

    /** Hashed by Postgres into the key of a transaction-scoped advisory lock. */
    public String lockKey() {
        return fleetId != null ? "fleet:" + fleetId : "card:" + idTag;
    }
}
