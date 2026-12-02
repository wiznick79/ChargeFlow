package dev.chargeflow.session.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionPropertiesTest {

    private static SessionProperties withHeadroom(long headroom) {
        return new SessionProperties(Duration.ofMinutes(3), Duration.ofSeconds(5), Duration.ofSeconds(60), headroom,
                new SessionProperties.Retry(Duration.ofSeconds(32)),
                new SessionProperties.Retention(Duration.ofDays(14), 5000, Duration.ofHours(1), 100));
    }

    @Test
    void zeroHeadroomIsAllowedAndNegativeIsRejected() {
        assertThatCode(() -> withHeadroom(0)).doesNotThrowAnyException();
        assertThatThrownBy(() -> withHeadroom(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retentionRejectsAZeroIntervalAndAZeroBatchCap() {
        assertThatThrownBy(() -> new SessionProperties.Retention(Duration.ofDays(14), 5000, Duration.ZERO, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionProperties.Retention(Duration.ofDays(14), 5000, Duration.ofHours(1), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
