package dev.chargeflow.session.cards;

import dev.chargeflow.session.CardSync;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Hourly (and once at startup): re-evaluates every card group that has a limit or a card at
 * {@code LIMIT_REACHED} for the current UTC month, which clears last month's limits on the first run of
 * a new month, then rebuilds the Redis card set from the database, which repairs any drift left by a
 * failed or out-of-order Redis update.
 */
public class CardReconciler {

    private static final Logger log = LoggerFactory.getLogger(CardReconciler.class);

    private final CardRepository cards;
    private final CardLimits limits;
    private final CardSync cardSync;

    public CardReconciler(CardRepository cards, CardLimits limits, CardSync cardSync) {
        this.cards = cards;
        this.limits = limits;
        this.cardSync = cardSync;
    }

    // fixedDelay with no initial delay: the first run is at startup
    @Scheduled(fixedDelayString = "${chargeflow.session.cards.reconcile-interval:PT1H}")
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
