package dev.chargeflow.gateway.ws;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LogSafeTest {

    @Test
    void plainTextIsUnchanged() {
        assertThat(LogSafe.of("CF-001 BootNotification")).isEqualTo("CF-001 BootNotification");
    }

    @Test
    void lineBreaksAndOtherControlCharactersCannotForgeLogLines() {
        assertThat(LogSafe.of("x\r\n2026-12-06 INFO forged\tline\u0000 "))
                .isEqualTo("x??2026-12-06 INFO forged?line??");
    }

    @Test
    void longTextIsCut() {
        String result = LogSafe.of("a".repeat(LogSafe.MAX_LENGTH + 50));
        assertThat(result).hasSize(LogSafe.MAX_LENGTH + 3).endsWith("a...");
    }

    @Test
    void nullIsLoggedAsNull() {
        assertThat(LogSafe.of(null)).isEqualTo("null");
    }
}
