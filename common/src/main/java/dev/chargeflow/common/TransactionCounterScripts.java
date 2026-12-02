package dev.chargeflow.common;

/** Lua sources for the shared transaction id counter ({@link RedisKeys#TRANSACTION_ID}). */
public final class TransactionCounterScripts {

    /** Increments the counter only if the key exists; returns false (nil) when it is missing. */
    public static final String INCREMENT_IF_EXISTS =
            "if redis.call('EXISTS', KEYS[1]) == 1 then return redis.call('INCR', KEYS[1]) else return false end";

    /** Sets the counter to ARGV[1] if the key is missing or lower; returns 1 when it wrote, else 0. */
    public static final String RAISE_TO =
            "local cur = redis.call('GET', KEYS[1]); "
                    + "if (not cur) or (tonumber(cur) < tonumber(ARGV[1])) then "
                    + "redis.call('SET', KEYS[1], ARGV[1]); return 1 end; return 0";

    private TransactionCounterScripts() {
    }
}
