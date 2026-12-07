package dev.chargeflow.billing.config;

import dev.chargeflow.billing.domain.NoApplicableTariffException;
import dev.chargeflow.billing.domain.PoisonEventException;
import dev.chargeflow.common.Topics;
import org.apache.kafka.common.TopicPartition;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BackOffHandler;
import org.springframework.kafka.listener.ContainerPausingBackOffHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultBackOffHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.ExponentialBackOff;

import java.sql.SQLException;
import java.time.Duration;

/**
 * The consumer failure policy (ADR 0008). session-service has a copy of the same shape.
 *
 * <ul>
 *   <li>Transient failures (database or Kafka unreachable) are retried without a deadline, with a
 *       back-off capped at 30 s, and the whole listener container is paused while it backs off. An
 *       outage never sends a good record to the DLT; the records simply wait.</li>
 *   <li>Every other failure is retried for a bounded window, sleeping only the failing consumer
 *       thread, then dead-lettered, so a bug cannot block a partition forever.</li>
 *   <li>{@link PoisonEventException} (including {@link NoApplicableTariffException}) is not retried at
 *       all and goes straight to the DLT.</li>
 * </ul>
 */
final class ConsumerErrorHandling {

    private static final long INITIAL_INTERVAL_MS = 500;
    private static final double MULTIPLIER = 2.0;
    private static final long MAX_INTERVAL_MS = 30_000;

    private ConsumerErrorHandling() {
    }

    /**
     * @param template          used to publish to {@code <topic>.dlt}
     * @param poisonRetryWindow how long a failure that is not transient is retried before it is dead-lettered
     */
    static DefaultErrorHandler create(KafkaTemplate<String, String> template, Duration poisonRetryWindow) {
        // Let the DLT choose the partition (-1): it has fewer partitions than the source topic.
        var recoverer = new DeadLetterPublishingRecoverer((KafkaOperations<?, ?>) template,
                (record, ex) -> new TopicPartition(Topics.dlt(record.topic()), -1));

        var bounded = new ExponentialBackOff(INITIAL_INTERVAL_MS, MULTIPLIER);
        bounded.setMaxElapsedTime(poisonRetryWindow.toMillis());

        var handler = new DefaultErrorHandler(recoverer, bounded, new ByFailureBackOffHandler(
                new ContainerPausingBackOffHandler(new ListenerContainerPauseService(null, backOffScheduler())),
                new DefaultBackOffHandler()));
        // null selects the bounded default above
        handler.setBackOffFunction((record, ex) -> isTransient(ex) ? untilItHeals() : null);
        // NoApplicableTariffException is a PoisonEventException; named for the reader
        handler.addNotRetryableExceptions(PoisonEventException.class, NoApplicableTariffException.class);
        return handler;
    }

    /**
     * True when anything in the cause chain says "a dependency is unavailable right now": a database
     * outage, or a Kafka send that was not acknowledged in time. {@code KafkaOutboxPublisher} wraps the
     * producer's {@code ExecutionException}/{@code TimeoutException} in an {@code IllegalStateException},
     * so the chain is what tells a broker outage apart from a bug.
     * An {@link SQLException} with SQLState class {@code 08} (connection exception) also counts: when
     * the connection dies mid-transaction, the failed rollback is what surfaces, as a
     * {@code TransactionSystemException} without the original error in its cause chain.
     */
    static boolean isTransient(Throwable t) {
        for (Throwable cause = t; cause != null; cause = next(cause)) {
            if (cause instanceof TransientDataAccessException
                    || cause instanceof DataAccessResourceFailureException
                    || cause instanceof CannotCreateTransactionException
                    || cause instanceof org.apache.kafka.common.errors.TimeoutException
                    || cause instanceof java.util.concurrent.TimeoutException
                    || isConnectionFailure(cause)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isConnectionFailure(Throwable t) {
        return t instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08");
    }

    private static Throwable next(Throwable t) {
        Throwable cause = t.getCause();
        return cause == t ? null : cause;
    }

    /**
     * Pauses the whole listener container (every partition of the service) while a transient failure
     * backs off: the dependency is down for all of them. Any other failure only sleeps the failing
     * consumer thread, so one bad record does not stall the other consumers.
     */
    static final class ByFailureBackOffHandler implements BackOffHandler {

        private final BackOffHandler pausing;
        private final BackOffHandler sleeping;

        ByFailureBackOffHandler(BackOffHandler pausing, BackOffHandler sleeping) {
            this.pausing = pausing;
            this.sleeping = sleeping;
        }

        @Override
        public void onNextBackOff(@Nullable MessageListenerContainer container, Exception exception,
                                  long nextBackOff) {
            (isTransient(exception) ? pausing : sleeping).onNextBackOff(container, exception, nextBackOff);
        }
    }

    /** No max elapsed time: the record is retried until the dependency is back. */
    private static ExponentialBackOff untilItHeals() {
        var backOff = new ExponentialBackOff(INITIAL_INTERVAL_MS, MULTIPLIER);
        backOff.setMaxInterval(MAX_INTERVAL_MS);
        return backOff;
    }

    /** Resumes paused containers; daemon threads, so it never holds up shutdown. */
    private static ThreadPoolTaskScheduler backOffScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("consumer-backoff-");
        scheduler.setDaemon(true);
        scheduler.initialize();
        return scheduler;
    }
}
