package dev.chargeflow.session.cards;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

/**
 * Decides a card's status from its spend in the current month (ADR 0011). Pure; no I/O.
 *
 * <ul>
 *   <li>{@code BLOCKED} is an operator decision and is returned unchanged.</li>
 *   <li>Otherwise the card is {@code LIMIT_REACHED} when its own spend, or the spend of all cards of its
 *       fleet, is greater than or equal to the respective limit, and {@code ACCEPTED} when not (which
 *       clears an earlier {@code LIMIT_REACHED}: new month, raised or removed limit).</li>
 *   <li>Spend passed in is already in the limit's currency; see {@link #spendIn}.</li>
 * </ul>
 */
public final class LimitEvaluator {

    private LimitEvaluator() {
    }

    /**
     * @param cardSpend  this card's spend this month, in the card limit's currency
     * @param fleetSpend the spend of all cards of the fleet this month, in the fleet limit's currency
     */
    public static CardStatus status(CardSnapshot card, BigDecimal cardSpend, Optional<FleetSnapshot> fleet,
                                    BigDecimal fleetSpend) {
        if (card.status() == CardStatus.BLOCKED) {
            return CardStatus.BLOCKED;
        }
        if (reached(card.monthlyLimit(), cardSpend)) {
            return CardStatus.LIMIT_REACHED;
        }
        if (fleet.isPresent() && reached(fleet.get().monthlyLimit(), fleetSpend)) {
            return CardStatus.LIMIT_REACHED;
        }
        return CardStatus.ACCEPTED;
    }

    /**
     * The part of the spend that counts toward a limit in {@code limitCurrency}: amounts in any other
     * currency are not counted (there is no conversion). Zero when there is no limit currency.
     */
    public static BigDecimal spendIn(Map<String, BigDecimal> spendByCurrency, String limitCurrency) {
        if (limitCurrency == null) {
            return BigDecimal.ZERO;
        }
        return spendByCurrency.getOrDefault(limitCurrency, BigDecimal.ZERO);
    }

    private static boolean reached(BigDecimal limit, BigDecimal spend) {
        return limit != null && spend.compareTo(limit) >= 0;
    }
}
