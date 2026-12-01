package dev.chargeflow.session.cards;

import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.common.event.ChargeDetailRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Applies charge detail records to the monthly card spend and keeps card statuses and the Redis card set
 * in line with the limits (ADR 0011).
 *
 * <p>Every evaluation runs in ONE database transaction that first takes a transaction-scoped advisory
 * lock on the card's group (its fleet, or the card alone). Without it, two CDRs of two cards of one
 * fleet, applied on two listener threads, would each add their own spend, miss the other's uncommitted
 * row, and both stay under a fleet limit their sum exceeds.
 *
 * <p>Redis is updated after the commit, from the committed statuses. A Redis failure is logged and does
 * not roll back the database; {@link CardReconciler} repairs the set every hour.
 */
public class CardLimits {

    private static final Logger log = LoggerFactory.getLogger(CardLimits.class);

    public enum Outcome { APPLIED, DUPLICATE, SKIPPED }

    /**
     * The CDR names a session this service does not know (yet). In the normal flow a session is
     * committed before billing can price it, so this is retried for the bounded window of the consumer
     * failure policy and then dead-lettered, from where it can be replayed (ADR 0011).
     */
    public static class UnknownSessionException extends RuntimeException {
        public UnknownSessionException(String message) {
            super(message);
        }
    }

    /** A request the admin API rejects with 400. */
    public static class InvalidCardException extends RuntimeException {
        public InvalidCardException(String message) {
            super(message);
        }
    }

    private record Result(Outcome outcome, Set<String> touched) {
    }

    private final TransactionTemplate tx;
    private final CardRepository cards;
    private final SpendRepository spend;
    private final StringRedisTemplate redis;
    private final Clock clock;

    public CardLimits(TransactionTemplate tx, CardRepository cards, SpendRepository spend,
                      StringRedisTemplate redis, Clock clock) {
        this.tx = tx;
        this.cards = cards;
        this.spend = spend;
        this.redis = redis;
        this.clock = clock;
    }

    // ---- CDRs ----------------------------------------------------------------------------------

    /**
     * Counts the CDR toward its card's month (once, however often it is delivered) and re-evaluates the
     * card's group. A session without a card, or a card missing from {@code auth_card}, is logged and
     * skipped without being marked applied, so a replay after fixing the data still counts it.
     *
     * @throws UnknownSessionException when the session is not in {@code charging_session}
     */
    public Outcome applyCdr(ChargeDetailRecord cdr) {
        Result result = tx.execute(status -> applyInTransaction(cdr));
        publishToRedis(result.touched());
        return result.outcome();
    }

    private Result applyInTransaction(ChargeDetailRecord cdr) {
        SpendRepository.SessionCard session = spend.cardOfSession(cdr.sessionId()).orElseThrow(() ->
                new UnknownSessionException("CDR " + cdr.id() + " names unknown session " + cdr.sessionId()));
        if (session.idTag() == null) {
            log.warn("CDR {}: session {} has no card; not counted toward any limit", cdr.id(), cdr.sessionId());
            return new Result(Outcome.SKIPPED, Set.of());
        }
        Optional<CardSnapshot> unlocked = cards.find(session.idTag());
        if (unlocked.isEmpty()) {
            log.warn("CDR {}: card {} of session {} is not in auth_card; not counted", cdr.id(), session.idTag(),
                    cdr.sessionId());
            return new Result(Outcome.SKIPPED, Set.of());
        }
        CardSnapshot card = lockGroupOf(unlocked.get());
        if (!spend.markApplied(cdr.id())) {
            log.debug("CDR {} was applied before", cdr.id());
            return new Result(Outcome.DUPLICATE, Set.of());
        }
        spend.add(card.idTag(), monthOf(cdr.createdAt()), cdr.currency(), cdr.amount());
        warnOnCurrencyMismatch(cdr, card);
        return new Result(Outcome.APPLIED, evaluate(CardGroup.of(card)));
    }

    /** Locks the card's group and returns the card as read under the lock. */
    private CardSnapshot lockGroupOf(CardSnapshot unlocked) {
        CardGroup group = CardGroup.of(unlocked);
        spend.lock(group.lockKey());
        CardSnapshot card = cards.find(unlocked.idTag()).orElseThrow();
        CardGroup now = CardGroup.of(card);
        if (!now.equals(group)) {
            // moved to another fleet between the read and the lock: lock the new group as well
            spend.lock(now.lockKey());
        }
        return card;
    }

    private void warnOnCurrencyMismatch(ChargeDetailRecord cdr, CardSnapshot card) {
        if (card.monthlyLimit() != null && !cdr.currency().equals(card.currency())) {
            log.warn("CDR {} is in {} but card {} has a limit in {}; not counted toward that limit",
                    cdr.id(), cdr.currency(), card.idTag(), card.currency());
        }
        if (card.fleetId() != null) {
            cards.fleet(card.fleetId())
                    .filter(f -> f.monthlyLimit() != null && !cdr.currency().equals(f.currency()))
                    .ifPresent(f -> log.warn("CDR {} is in {} but fleet {} has a limit in {}; not counted toward "
                            + "that limit", cdr.id(), cdr.currency(), f.name(), f.currency()));
        }
    }

    // ---- admin ---------------------------------------------------------------------------------

    /**
     * Creates or replaces a card (status ACCEPTED or BLOCKED as the operator says) and re-evaluates it at
     * once, so a raised limit unblocks the card and a lowered one blocks it. When the card leaves a fleet,
     * the old fleet is re-evaluated too.
     */
    public CardSnapshot putCard(CardSnapshot requested) {
        if (requested.status() == CardStatus.LIMIT_REACHED) {
            throw new InvalidCardException("status must be ACCEPTED or BLOCKED");
        }
        Set<String> touched = tx.execute(status -> {
            Optional<CardSnapshot> existing = cards.find(requested.idTag());
            // sorted, so two concurrent moves between the same fleets take the locks in the same order
            Set<String> keys = new TreeSet<>();
            existing.ifPresent(c -> keys.add(CardGroup.of(c).lockKey()));
            keys.add(CardGroup.of(requested).lockKey());
            keys.forEach(spend::lock);
            if (requested.fleetId() != null && cards.fleet(requested.fleetId()).isEmpty()) {
                throw new InvalidCardException("fleet " + requested.fleetId() + " does not exist");
            }
            cards.upsert(requested);
            Set<String> changed = new LinkedHashSet<>(evaluate(CardGroup.of(requested)));
            existing.map(CardGroup::of).filter(old -> !old.equals(CardGroup.of(requested)))
                    .ifPresent(old -> changed.addAll(evaluate(old)));
            changed.add(requested.idTag());
            return changed;
        });
        publishToRedis(touched);
        return cards.find(requested.idTag()).orElseThrow();
    }

    // ---- evaluation ----------------------------------------------------------------------------

    /**
     * Re-evaluates one group for the current UTC month in its own transaction, under its lock. Used by
     * the reconciler; Redis is left to the caller.
     */
    public Set<String> reevaluate(CardGroup group) {
        return tx.execute(status -> {
            spend.lock(group.lockKey());
            return evaluate(group);
        });
    }

    /** Must run inside a transaction holding the group's lock. Returns the id tags whose status changed. */
    private Set<String> evaluate(CardGroup group) {
        LocalDate month = currentMonth();
        Set<String> changed = new LinkedHashSet<>();
        if (group.fleetId() != null) {
            Optional<FleetSnapshot> fleet = cards.fleet(group.fleetId());
            List<CardSnapshot> members = cards.inFleet(group.fleetId());
            Map<String, Map<String, BigDecimal>> spendByCard = spend.spendOfFleet(group.fleetId(), month);
            String fleetCurrency = fleet.map(FleetSnapshot::currency).orElse(null);
            BigDecimal fleetSpend = BigDecimal.ZERO;
            for (Map<String, BigDecimal> cardSpend : spendByCard.values()) {
                fleetSpend = fleetSpend.add(LimitEvaluator.spendIn(cardSpend, fleetCurrency));
            }
            for (CardSnapshot member : members) {
                BigDecimal own = LimitEvaluator.spendIn(spendByCard.getOrDefault(member.idTag(), Map.of()),
                        member.currency());
                apply(member, LimitEvaluator.status(member, own, fleet, fleetSpend), changed);
            }
        } else {
            Optional<CardSnapshot> card = cards.find(group.idTag());
            if (card.isPresent()) {
                BigDecimal own = LimitEvaluator.spendIn(spend.spendOfCard(group.idTag(), month), card.get().currency());
                apply(card.get(), LimitEvaluator.status(card.get(), own, Optional.empty(), BigDecimal.ZERO), changed);
            }
        }
        return changed;
    }

    private void apply(CardSnapshot card, CardStatus next, Set<String> changed) {
        if (next != card.status() && cards.updateStatus(card.idTag(), card.status(), next)) {
            log.info("Card {}: {} -> {}", card.idTag(), card.status(), next);
            changed.add(card.idTag());
        }
    }

    /** First day of the current calendar month in UTC. */
    public LocalDate currentMonth() {
        return YearMonth.now(clock.withZone(ZoneOffset.UTC)).atDay(1);
    }

    static LocalDate monthOf(Instant instant) {
        return YearMonth.from(instant.atZone(ZoneOffset.UTC)).atDay(1);
    }

    // ---- Redis ---------------------------------------------------------------------------------

    /**
     * After the commit: adds or removes each card according to its committed status. Re-reading the
     * status (instead of using what this transaction decided) keeps a slower thread from writing an
     * outdated decision over a newer one in most interleavings; the reconciler fixes the rest.
     */
    private void publishToRedis(Set<String> idTags) {
        for (String idTag : new ArrayList<>(idTags)) {
            try {
                Optional<CardSnapshot> card = cards.find(idTag);
                if (card.isPresent() && card.get().status().eligible()) {
                    redis.opsForSet().add(RedisKeys.CARDS, idTag);
                } else {
                    redis.opsForSet().remove(RedisKeys.CARDS, idTag);
                }
            } catch (RuntimeException e) {
                log.warn("Could not update card {} in Redis (the reconciler will repair it): {}", idTag, e.toString());
            }
        }
    }
}
