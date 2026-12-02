package dev.chargeflow.common;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StationSecretsTest {

    private static final String SEED = "0123456789abcdef0123456789abcdef";

    @Test
    void derivesTheKnownHmacVector() throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SEED.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal("station:CF-001".getBytes(StandardCharsets.UTF_8)));

        assertThat(StationSecrets.derive(SEED, "CF-001")).isEqualTo(expected);
    }

    @Test
    void differentStationsGetDifferentSecrets() {
        assertThat(StationSecrets.derive(SEED, "CF-001")).isNotEqualTo(StationSecrets.derive(SEED, "CF-002"));
    }

    @Test
    void differentSeedsGetDifferentSecrets() {
        assertThat(StationSecrets.derive(SEED, "CF-001"))
                .isNotEqualTo(StationSecrets.derive("fedcba9876543210fedcba9876543210", "CF-001"));
    }

    @Test
    void secretIsUrlSafeWithoutPaddingAnd43Chars() {
        assertThat(StationSecrets.derive(SEED, "CF-001")).hasSize(43).matches("[A-Za-z0-9_-]+");
    }

    @Test
    void shortSeedIsRejectedWithoutEchoingIt() {
        String shortSeed = "abcdefghijklmnopqrstuvwxyz01234";
        assertThat(shortSeed).hasSize(31);

        assertThatThrownBy(() -> StationSecrets.derive(shortSeed, "CF-001"))
                .isInstanceOf(IllegalArgumentException.class)
                .message().doesNotContain(shortSeed);
    }

    @Test
    void nullOrBlankInputsAreRejected() {
        assertThatThrownBy(() -> StationSecrets.derive(null, "CF-001")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StationSecrets.derive(SEED, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StationSecrets.derive(SEED, "  ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sha256HexMatchesTheKnownVector() {
        assertThat(StationSecrets.sha256Hex("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }
}
