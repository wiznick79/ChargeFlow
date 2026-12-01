package dev.chargeflow.session.cards;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * One row of {@code auth_card}.
 *
 * @param fleetId      null when the card belongs to no fleet
 * @param monthlyLimit null for no card limit; when set, {@code currency} is set too
 */
public record CardSnapshot(String idTag, CardStatus status, String ownerName, UUID fleetId,
                           BigDecimal monthlyLimit, String currency) {
}
