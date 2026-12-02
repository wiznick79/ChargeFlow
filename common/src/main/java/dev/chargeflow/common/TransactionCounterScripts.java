package dev.chargeflow.common;

/** Lua sources for the shared transaction id counter ({@link RedisKeys#TRANSACTION_ID}). */
public final class TransactionCounterScripts {

    /** Increments the counter only if the key exists; returns false (nil) when it is missing. */
    public static final String INCREMENT_IF_EXISTS =
            "if redis.call('EXISTS', KEYS[1]) == 1 then return redis.call('INCR', KEYS[1]) else return false end";

    /**
     * Raise-only seed. ARGV[1] is the highest transaction id stored in Postgres, ARGV[2] the headroom. When the
     * key is missing or lower than ARGV[1] it is set to ARGV[1] + ARGV[2] (ids the gateway issued whose events
     * are still on Kafka are not stored yet; the headroom skips over them). A stored maximum of 0 seeds 0, so a
     * fresh environment still hands out id 1 first. The current value is compared with ARGV[1] only, never with
     * the sum, so a running counter is not pushed up on every tick. Returns 1 when it wrote, else 0.
     */
    public static final String RAISE_TO =
            "local cur = redis.call('GET', KEYS[1]); "
                    + "if (not cur) or (tonumber(cur) < tonumber(ARGV[1])) then "
                    + "local target = tonumber(ARGV[1]); "
                    + "if target > 0 then target = target + tonumber(ARGV[2]) end; "
                    + "redis.call('SET', KEYS[1], string.format('%d', target)); return 1 end; return 0";

    private TransactionCounterScripts() {
    }
}
