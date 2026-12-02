package dev.chargeflow.session;

import dev.chargeflow.session.persistence.SessionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TransactionCounterSeederTest {

    @Test
    @SuppressWarnings("unchecked")
    void redisFailureIsSwallowed() {
        SessionRepository sessions = mock(SessionRepository.class);
        when(sessions.maxTransactionId()).thenReturn(5L);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThatCode(() -> new TransactionCounterSeeder(sessions, redis, 100_000).seed()).doesNotThrowAnyException();
    }

    @Test
    void databaseFailureIsSwallowed() {
        SessionRepository sessions = mock(SessionRepository.class);
        when(sessions.maxTransactionId()).thenThrow(new QueryTimeoutException("down"));
        StringRedisTemplate redis = mock(StringRedisTemplate.class);

        assertThatCode(() -> new TransactionCounterSeeder(sessions, redis, 100_000).seed()).doesNotThrowAnyException();
    }
}
