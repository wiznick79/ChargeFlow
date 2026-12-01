package dev.chargeflow.anomaly.processing;

import dev.chargeflow.anomaly.domain.AnomalyRule;
import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.PoisonEventException;
import dev.chargeflow.anomaly.domain.SessionFact;
import dev.chargeflow.anomaly.explain.ExplanationDispatcher;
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

    private final ExplanationDispatcher explanations;

    /** Without explanations (ADR 0014 off). */
    public AnomalyService(TransactionTemplate tx, SeenSessionRepository seen, AnomalyRepository anomalies,
                          List<AnomalyRule> rules, Clock clock, MeterRegistry metrics) {
        this(tx, seen, anomalies, rules, clock, metrics, ExplanationDispatcher.disabled());
    }

    public AnomalyService(TransactionTemplate tx, SeenSessionRepository seen, AnomalyRepository anomalies,
                          List<AnomalyRule> rules, Clock clock, MeterRegistry metrics,
                          ExplanationDispatcher explanations) {
        this.tx = tx;
        this.seen = seen;
        this.anomalies = anomalies;
        this.rules = List.copyOf(rules);
        this.clock = clock;
        this.metrics = metrics;
        this.explanations = explanations;
    }

    /** What the transaction decided: whether the event was new and which findings it inserted. */
    private record Outcome(boolean first, List<Finding> created) {
    }

    /** @throws PoisonEventException if the event cannot be evaluated (missing or contradictory fields) */
    public void inspect(SessionCompleted event) {
        validate(event);
        SessionFact fact = SessionFact.of(event);
        Outcome outcome = tx.execute(status -> inspectInTransaction(fact));
        if (!outcome.first()) {
            metrics.counter("chargeflow.anomaly.sessions", "outcome", "duplicate").increment();
            return;
        }
        // Only after the commit, only for rows this call inserted, and never able to fail the consumer.
        for (Finding finding : outcome.created()) {
            try {
                explanations.submit(finding, fact);
            } catch (RuntimeException e) {
                log.warn("Could not hand {} finding to the explainer: {}", finding.rule(), e.toString());
            }
        }
    }

    private Outcome inspectInTransaction(SessionFact fact) {
        if (!anomalies.markProcessed(fact.eventId())) {
            log.debug("Event {} was already processed; ignoring replay", fact.eventId());
            return new Outcome(false, List.of());
        }
        if (fact.idTag() != null) {
            seen.lockCard(fact.idTag());
        }
        List<Finding> findings = new ArrayList<>();
        for (AnomalyRule rule : rules) {
            findings.addAll(rule.evaluate(fact, seen));
        }
        Instant now = clock.instant();
        List<Finding> inserted = new ArrayList<>();
        for (Finding finding : findings) {
            boolean created = anomalies.insertIfAbsent(finding, now);
            if (created) {
                inserted.add(finding);
            }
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
        return new Outcome(true, inserted);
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
