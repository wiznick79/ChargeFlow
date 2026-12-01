package dev.chargeflow.session.cards;

import java.math.BigDecimal;
import java.util.UUID;

/** One row of {@code fleet}. {@code monthlyLimit} is null for no fleet limit. */
public record FleetSnapshot(UUID id, String name, BigDecimal monthlyLimit, String currency) {
}
