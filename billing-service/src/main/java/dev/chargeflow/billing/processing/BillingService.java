package dev.chargeflow.billing.processing;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.chargeflow.billing.domain.NoApplicableTariffException;
import dev.chargeflow.billing.domain.PoisonEventException;
import dev.chargeflow.billing.domain.Price;
import dev.chargeflow.billing.domain.Pricer;
import dev.chargeflow.billing.domain.Tariff;
import dev.chargeflow.billing.persistence.CdrRepository;
import dev.chargeflow.billing.persistence.CdrRepository.CdrRow;
import dev.chargeflow.billing.persistence.OutboxRepository;
import dev.chargeflow.billing.persistence.TariffRepository;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.ChargeDetailRecord;
import dev.chargeflow.common.event.SessionCompleted;
import dev.chargeflow.common.json.ChargeFlowJson;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Prices a completed session and records the CDR, exactly once per session.
 *
 * <p>One database transaction: insert the CDR (the {@code UNIQUE(session_id)} constraint turns a
 * replay into a no-op) and, only when the CDR is new, an outbox row announcing it. A separate relay
 * ({@link dev.chargeflow.billing.messaging.OutboxRelay}) publishes outbox rows to
 * {@code billing.cdr-created}. The CDR and its announcement therefore commit together or not at all,
 * and a crash can never leave a CDR that nobody hears about.
 */
public class BillingService {

    private static final Logger log = LoggerFactory.getLogger(BillingService.class);

    private final TransactionTemplate tx;
    private final TariffRepository tariffs;
    private final CdrRepository cdrs;
    private final OutboxRepository outbox;
    private final Clock clock;
    private final MeterRegistry metrics;

    public BillingService(TransactionTemplate tx, TariffRepository tariffs, CdrRepository cdrs,
                          OutboxRepository outbox, Clock clock, MeterRegistry metrics) {
        this.tx = tx;
        this.tariffs = tariffs;
        this.cdrs = cdrs;
        this.outbox = outbox;
        this.clock = clock;
        this.metrics = metrics;
    }

    /** @throws PoisonEventException if the session cannot be billed (invalid data, no tariff) */
    public void bill(SessionCompleted session) {
        validate(session);
        boolean created = Boolean.TRUE.equals(tx.execute(status -> billInTransaction(session)));
        metrics.counter("chargeflow.billing.sessions", "outcome", created ? "billed" : "duplicate").increment();
    }

    private boolean billInTransaction(SessionCompleted session) {
        Tariff tariff = tariffs.findApplicable(session.startedAt())
                .orElseThrow(() -> new NoApplicableTariffException(session.startedAt()));

        Price price = Pricer.price(tariff, session.energyWh(), idleSeconds(session));
        Instant now = clock.instant();
        var row = new CdrRow(cdrId(session.sessionId()), session.sessionId(), session.stationId(), session.idTag(),
                session.startedAt(), session.stoppedAt(), session.energyWh(), price, tariff.currency(),
                tariff.version(), now);

        if (!cdrs.insertIfAbsent(row)) {
            log.info("Session {} was already billed; ignoring replay", session.sessionId());
            return false;
        }

        var announcement = new ChargeDetailRecord(row.id(), row.sessionId(), row.stationId(), row.energyWh(),
                price.total(), row.currency(), row.tariffVersion(), now, ChargeDetailRecord.CURRENT_VERSION);
        try {
            outbox.insert(Topics.CDR_CREATED, session.sessionId().toString(),
                    ChargeFlowJson.mapper().writeValueAsString(announcement));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize ChargeDetailRecord", e);
        }
        log.info("Billed session {} on {}: {} Wh = {} {} (tariff v{})", session.sessionId(), session.stationId(),
                session.energyWh(), price.total(), tariff.currency(), tariff.version());
        return true;
    }

    /** Time between the last energy increase and the stop; zero when unknown or inconsistent. */
    private static long idleSeconds(SessionCompleted session) {
        if (session.chargingEndedAt() == null) {
            return 0;
        }
        return Math.max(0, Duration.between(session.chargingEndedAt(), session.stoppedAt()).getSeconds());
    }

    /** Deterministic, so a replayed session always maps to the same CDR id. */
    static UUID cdrId(UUID sessionId) {
        return UUID.nameUUIDFromBytes(("cdr:" + sessionId).getBytes(StandardCharsets.UTF_8));
    }

    private static void validate(SessionCompleted s) {
        if (s.sessionId() == null || s.stationId() == null || s.startedAt() == null || s.stoppedAt() == null) {
            throw new PoisonEventException("SessionCompleted is missing mandatory fields");
        }
        if (s.energyWh() < 0) {
            throw new PoisonEventException("Session " + s.sessionId() + " has negative energy");
        }
        if (s.stoppedAt().isBefore(s.startedAt())) {
            throw new PoisonEventException("Session " + s.sessionId() + " stopped before it started");
        }
    }
}
