package dev.chargeflow.anomaly.processing;

import dev.chargeflow.anomaly.domain.AnomalyRule;
import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.PoisonEventException;
import dev.chargeflow.anomaly.domain.SessionFact;
import dev.chargeflow.anomaly.persistence.AnomalyRepository;
import dev.chargeflow.anomaly.persistence.SeenSessionRepository;
import dev.chargeflow.common.event.SessionCompleted;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs the rules over a completed session and records what they find, once.
 *
 * <p>One database transaction: the {@code processed_event} marker (a redelivered event does nothing),
 * the card lock, the rules against the sessions seen before, the findings ({@code UNIQUE (session_id,
 * rule)} makes a replay with a new event id harmless) and finally the session itself into
 * {@code seen_session}. Everything commits together or not at all.
 */
public class AnomalyService {

    private static final Logger log = LoggerFactory.getLogger(AnomalyService.class);

    private final TransactionTemplate tx;
    private final SeenSessionRepository seen;
    private final AnomalyRepository anomalies;
    private final List<AnomalyRule> rules;
    private final Clock clock;
    private final MeterRegistry metrics;

    public AnomalyService(TransactionTemplate tx, SeenSessionRepository seen, AnomalyRepository anomalies,
                          List<AnomalyRule> rules, Clock clock, MeterRegistry metrics) {
        this.tx = tx;
        this.seen = seen;
        this.anomalies = anomalies;
        this.rules = List.copyOf(rules);
        this.clock = clock;
        this.metrics = metrics;
    }

    /** @throws PoisonEventException if the event cannot be evaluated (missing or contradictory fields) */
    public void inspect(SessionCompleted event) {
        validate(event);
        SessionFact fact = SessionFact.of(event);
        boolean first = Boolean.TRUE.equals(tx.execute(status -> inspectInTransaction(fact)));
        if (!first) {
            metrics.counter("chargeflow.anomaly.sessions", "outcome", "duplicate").increment();
        }
    }

    private boolean inspectInTransaction(SessionFact fact) {
        if (!anomalies.markProcessed(fact.eventId())) {
            log.debug("Event {} was already processed; ignoring replay", fact.eventId());
            return false;
        }
        if (fact.idTag() != null) {
            seen.lockCard(fact.idTag());
        }
        List<Finding> findings = new ArrayList<>();
        for (AnomalyRule rule : rules) {
            findings.addAll(rule.evaluate(fact, seen));
        }
        Instant now = clock.instant();
        for (Finding finding : findings) {
            boolean created = anomalies.insertIfAbsent(finding, now);
            metrics.counter("chargeflow.anomaly.findings", "rule", finding.rule(), "severity",
                    finding.severity().name(), "outcome", created ? "new" : "duplicate").increment();
            if (created) {
                log.warn("Anomaly {} ({}) on session {} at {}: {}", finding.rule(), finding.severity(),
                        fact.sessionId(), fact.stationId(), finding.detail());
            }
        }
        seen.insertIfAbsent(fact);
        metrics.counter("chargeflow.anomaly.sessions", "outcome", findings.isEmpty() ? "clean" : "flagged")
                .increment();
        return true;
    }

    private static void validate(SessionCompleted e) {
        if (e.eventId() == null || e.sessionId() == null || e.stationId() == null || e.startedAt() == null
                || e.stoppedAt() == null) {
            throw new PoisonEventException("SessionCompleted is missing mandatory fields");
        }
        if (e.energyWh() < 0) {
            throw new PoisonEventException("Session " + e.sessionId() + " has negative energy");
        }
        if (e.stoppedAt().isBefore(e.startedAt())) {
            throw new PoisonEventException("Session " + e.sessionId() + " stopped before it started");
        }
    }
}
