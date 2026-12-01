package dev.chargeflow.session.cards;

import dev.chargeflow.session.CardSync;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * At the top of every hour in UTC (and once at startup): re-evaluates every card group that has a limit
 * or a card at {@code LIMIT_REACHED} for the current UTC month, which clears last month's limits within
 * seconds of midnight UTC on the first of a month, then rebuilds the Redis card set from the database,
 * which repairs any drift left by a failed or out-of-order Redis update.
 */
public class CardReconciler implements ApplicationRunner {

    /** Spring cron (second minute hour day-of-month month day-of-week): every full hour. */
    public static final String DEFAULT_CRON = "0 0 * * * *";
    /** The month boundary of the limits is midnight UTC (ADR 0011), so the schedule runs in UTC too. */
    public static final String ZONE = "UTC";

    private static final Logger log = LoggerFactory.getLogger(CardReconciler.class);

    private final CardRepository cards;
    private final CardLimits limits;
    private final CardSync cardSync;

    public CardReconciler(CardRepository cards, CardLimits limits, CardSync cardSync) {
        this.cards = cards;
        this.limits = limits;
        this.cardSync = cardSync;
    }

    /** The startup run. A failure is logged, never fatal: the next full hour tries again. */
    @Override
    public void run(ApplicationArguments args) {
        try {
            reconcile();
        } catch (RuntimeException e) {
            log.warn("Startup reconcile of card limits failed, retrying at the next full hour: {}", e.toString());
        }
    }

    @Scheduled(cron = "${chargeflow.session.cards.reconcile-cron:" + DEFAULT_CRON + "}", zone = ZONE)
    public void reconcile() {
        int changed = 0;
        for (CardGroup group : cards.groupsToReconcile()) {
            try {
                changed += limits.reevaluate(group).size();
            } catch (RuntimeException e) {
                log.warn("Could not re-evaluate card group {}: {}", group.lockKey(), e.toString());
            }
        }
        if (changed > 0) {
            log.info("Reconciler changed the status of {} cards", changed);
        }
        try {
            cardSync.publish();
        } catch (RuntimeException e) {
            log.warn("Could not rebuild the Redis card set: {}", e.toString());
        }
    }
}
