package dev.chargeflow.session.cards;

/**
 * Status of an RFID card in {@code auth_card}. Only {@link #ACCEPTED} cards are published to the
 * Redis set the gateway authorizes against.
 */
public enum CardStatus {
    ACCEPTED,
    /** An operator decision; the limit evaluator never changes it. */
    BLOCKED,
    /** Set and cleared only by the limit evaluator (monthly card or fleet limit reached). */
    LIMIT_REACHED;

    public boolean eligible() {
        return this == ACCEPTED;
    }
}
