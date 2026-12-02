package dev.chargeflow.gateway.redis;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RedisTransactionIdGeneratorTest {

    @Test
    void theUnavailableCounterExistsAtZeroBeforeAnyRefusal() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();

        new RedisTransactionIdGenerator(mock(StringRedisTemplate.class), meters);

        assertThat(meters.find("chargeflow.gateway.transaction.id.unavailable").counter()).isNotNull();
        assertThat(meters.find("chargeflow.gateway.transaction.id.unavailable").counter().count()).isZero();
    }
}
