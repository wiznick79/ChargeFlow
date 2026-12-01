package dev.chargeflow.gateway.redis;

import dev.chargeflow.gateway.config.GatewayProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CardSeederTest {

    @SuppressWarnings("unchecked")
    private final SetOperations<String, String> sets = mock(SetOperations.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final List<Duration> pauses = new ArrayList<>();

    CardSeederTest() {
        when(redis.opsForSet()).thenReturn(sets);
    }

    private CardSeeder seeder(List<String> cards) {
        var props = new GatewayProperties("CF-[0-9]{3,}", 60, Duration.ofMinutes(10), Duration.ofSeconds(5), cards,
                new GatewayProperties.StationAuth(false));
        return new CardSeeder(redis, props, pauses::add);
    }

    @Test
    void seedsTheConfiguredCards() throws Exception {
        seeder(List.of("CARD-001", "CARD-002")).run(null);

        verify(sets).add(RedisCardRegistry.KEY, "CARD-001", "CARD-002");
        assertThat(pauses).isEmpty();
    }

    @Test
    void doesNothingWithoutCards() throws Exception {
        seeder(List.of()).run(null);

        verify(sets, never()).add(any(), any(String[].class));
    }

    /** On Kubernetes the gateway may start before Redis: wait for it instead of failing the startup. */
    @Test
    void retriesWithBackOffUntilRedisIsReachable() throws Exception {
        var down = new RedisConnectionFailureException("Unable to connect to Redis");
        when(sets.add(eq(RedisCardRegistry.KEY), any(String[].class)))
                .thenThrow(down, down, down, down, down, down, down)
                .thenReturn(1L);

        seeder(List.of("CARD-001")).run(null);

        verify(sets, times(8)).add(RedisCardRegistry.KEY, "CARD-001");
        assertThat(pauses).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4),
                Duration.ofSeconds(8), Duration.ofSeconds(16), Duration.ofSeconds(30), Duration.ofSeconds(30));
    }
}
