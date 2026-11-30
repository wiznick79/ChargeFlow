package dev.chargeflow.billing.config;

import dev.chargeflow.billing.domain.NoApplicableTariffException;
import dev.chargeflow.billing.domain.PoisonEventException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.transaction.TransactionSystemException;

import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class ConsumerErrorHandlingTest {

    @Test
    void databaseOutageIsTransient() {
        var outage = new DataAccessResourceFailureException("connection refused");

        assertThat(ConsumerErrorHandling.isTransient(outage)).isTrue();
        assertThat(ConsumerErrorHandling.isTransient(
                new ListenerExecutionFailedException("listener failed", outage))).isTrue();
    }

    @Test
    void failedRollbackOnALostConnectionIsTransient() {
        // TransactionTemplate rethrows the rollback failure; the query's own exception is not in the chain
        var rollbackFailed = new TransactionSystemException("JDBC rollback failed",
                new SQLException("This connection has been closed.", "08003"));

        assertThat(ConsumerErrorHandling.isTransient(rollbackFailed)).isTrue();
        assertThat(ConsumerErrorHandling.isTransient(
                new TransactionSystemException("JDBC rollback failed", new SQLException("bug", "42601")))).isFalse();
    }

    @Test
    void poisonEventIsNotTransient() {
        assertThat(ConsumerErrorHandling.isTransient(new PoisonEventException("cannot parse"))).isFalse();
        assertThat(ConsumerErrorHandling.isTransient(new NoApplicableTariffException(Instant.EPOCH))).isFalse();
    }

    @Test
    void unclassifiedExceptionIsNotTransient() {
        assertThat(ConsumerErrorHandling.isTransient(new IllegalStateException("a bug"))).isFalse();
    }

    @Test
    void kafkaPublishFailureIsTransient() {
        // what KafkaOutboxPublisher throws when the broker does not acknowledge in time
        var ackTimeout = new IllegalStateException("Could not publish to billing.cdr-created",
                new TimeoutException("no ack"));
        var producerTimeout = new IllegalStateException("Could not publish to billing.cdr-created",
                new ExecutionException(new org.apache.kafka.common.errors.TimeoutException("metadata")));

        assertThat(ConsumerErrorHandling.isTransient(new ListenerExecutionFailedException("x", ackTimeout))).isTrue();
        assertThat(ConsumerErrorHandling.isTransient(producerTimeout)).isTrue();
    }
}
