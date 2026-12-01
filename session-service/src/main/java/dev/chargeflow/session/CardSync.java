package dev.chargeflow.session;

import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.session.cards.CardRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

/**
 * Publishes the eligible cards of {@code auth_card} (the source of truth; status {@code ACCEPTED}, so
 * neither blocked nor over a spend limit) into the Redis set the gateway checks on
 * Authorize/StartTransaction. Runs at startup and from the hourly {@code CardReconciler}; the set is
 * swapped atomically. An empty table leaves Redis untouched, so a fresh install does not lock everyone
 * out; a table whose cards are all ineligible empties the set.
 */
public class CardSync implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CardSync.class);

    private final CardRepository cards;
    private final StringRedisTemplate redis;

    public CardSync(CardRepository cards, StringRedisTemplate redis) {
        this.cards = cards;
        this.redis = redis;
    }

    @Override
    public void run(ApplicationArguments args) {
        publish();
    }

    /** Synchronized: the startup run and the reconciler share the temporary key. */
    public synchronized void publish() {
        if (cards.isEmpty()) {
            log.info("auth_card is empty; leaving Redis card set unchanged");
            return;
        }
        List<String> eligible = cards.eligibleIdTags();
        if (eligible.isEmpty()) {
            redis.delete(RedisKeys.CARDS);
            log.info("auth_card has no eligible cards; emptied the Redis card set");
            return;
        }
        String temp = RedisKeys.CARDS + ":sync";
        redis.delete(temp);
        redis.opsForSet().add(temp, eligible.toArray(String[]::new));
        redis.rename(temp, RedisKeys.CARDS);
        log.info("Synced {} eligible cards to Redis", eligible.size());
    }
}
