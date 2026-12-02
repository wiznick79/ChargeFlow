package dev.chargeflow.gateway.redis;

import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.gateway.ocpp.TransactionIdUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The generator against a real Redis: it must never create the counter key itself. */
@Testcontainers
class RedisTransactionIdGeneratorIT {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RedisTransactionIdGenerator generator = new RedisTransactionIdGenerator(redis, meters);

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    @BeforeEach
    void clean() {
        redis.delete(RedisKeys.TRANSACTION_ID);
    }

    @Test
    void refusesToIssueAnIdAndDoesNotCreateTheKeyWhileItIsMissing() {
        assertThatThrownBy(generator::next).isInstanceOf(TransactionIdUnavailableException.class);

        assertThat(redis.hasKey(RedisKeys.TRANSACTION_ID)).isFalse();
        assertThat(meters.counter("chargeflow.gateway.transaction.id.unavailable").count()).isEqualTo(1.0);
    }

    @Test
    void continuesFromTheSeededValue() {
        redis.opsForValue().set(RedisKeys.TRANSACTION_ID, "41");

        assertThat(generator.next()).isEqualTo(42);
        assertThat(generator.next()).isEqualTo(43);
    }
}
