package dev.chargeflow.session.domain;

/** The result of applying one event to a session: what to persist, and whether the session just finished. */
public record Transition(Kind kind, ChargingSession session, String note) {

    public enum Kind {
        /** A new row must be inserted. */
        CREATED,
        /** The existing row must be updated. */
        UPDATED,
        /** The existing row must be updated and the session is now complete (publish SessionCompleted). */
        COMPLETED,
        /** Nothing to persist; {@code note} says why (duplicate, stale, unknown transaction, ...). */
        IGNORED
    }

    public static Transition created(ChargingSession session, String note) {
        return new Transition(Kind.CREATED, session, note);
    }

    public static Transition updated(ChargingSession session) {
        return new Transition(Kind.UPDATED, session, null);
    }

    public static Transition completed(ChargingSession session) {
        return new Transition(Kind.COMPLETED, session, null);
    }

    /** {@code session} is the unchanged existing session, or null if there was none. */
    public static Transition ignored(ChargingSession session, String note) {
        return new Transition(Kind.IGNORED, session, note);
    }
}
