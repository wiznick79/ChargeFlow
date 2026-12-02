package dev.chargeflow.session.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;

/**
 * Deletes old rows of the {@code processed_event} ledger, a bounded batch at a time so that no single
 * statement holds locks for long or produces a huge WAL burst. Rows already locked by a concurrent run
 * (another replica) are skipped, so two runs never contend for the same rows.
 */
public class ProcessedEventRetention {

    private final JdbcClient jdbc;

    public ProcessedEventRetention(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param age       rows with {@code processed_at} older than this are deleted; zero (or negative) deletes nothing
     * @param batchSize the most rows one DELETE removes; the loop stops after a batch that removed fewer
     * @return the number of rows deleted
     */
    public int deleteOlderThan(Duration age, int batchSize) {
        if (age.isZero() || age.isNegative()) {
            return 0;
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        double seconds = age.toMillis() / 1000.0;
        int total = 0;
        int batch;
        do {
            batch = jdbc.sql("DELETE FROM processed_event WHERE ctid IN ("
                            + "SELECT ctid FROM processed_event"
                            + " WHERE processed_at < now() - make_interval(secs => :secs)"
                            + " LIMIT :batch FOR UPDATE SKIP LOCKED)")
                    .param("secs", seconds)
                    .param("batch", batchSize)
                    .update();
            total += batch;
        } while (batch >= batchSize);
        return total;
    }
}
