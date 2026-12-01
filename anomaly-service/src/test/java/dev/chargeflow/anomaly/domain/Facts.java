package dev.chargeflow.anomaly.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Test helpers: session facts with fixed instants and an in-memory {@link SessionHistory}. */
final class Facts {

    static final Instant T0 = Instant.parse("2026-03-01T10:00:00Z");

    private Facts() {
    }

    static SessionFact fact(String station, String idTag, Instant started, Instant chargingEnded, Instant stopped,
                            long energyWh) {
        return new SessionFact(UUID.randomUUID(), UUID.randomUUID(), station, idTag, started, stopped, chargingEnded,
                energyWh);
    }

    /** Remembers the facts it is given, like the {@code seen_session} table does. */
    static final class InMemoryHistory implements SessionHistory {

        private final List<SessionFact> seen = new ArrayList<>();

        void remember(SessionFact fact) {
            seen.add(fact);
        }

        @Override
        public List<SessionFact> sessionsOfCard(String idTag, Instant from, Instant to) {
            return seen.stream()
                    .filter(s -> idTag.equals(s.idTag()))
                    .filter(s -> !s.startedAt().isAfter(to) && !s.stoppedAt().isBefore(from))
                    .toList();
        }
    }
}
