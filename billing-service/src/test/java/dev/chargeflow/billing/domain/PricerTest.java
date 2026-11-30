package dev.chargeflow.billing.domain;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PricerTest {

    private static Tariff tariff(String perKwh, String startFee, String idlePerMin) {
        return new Tariff(1, new BigDecimal(perKwh), new BigDecimal(startFee), new BigDecimal(idlePerMin), "EUR",
                Instant.parse("2026-01-01T00:00:00Z"));
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    @Test
    void pricesEnergyStartFeeAndIdleTimeSeparately() {
        // 12.345 kWh × 0.40 = 4.938 → 4.94; start 1.00; 25 full idle minutes × 0.10 = 2.50
        Price price = Pricer.price(tariff("0.40", "1.00", "0.10"), 12_345, 25 * 60 + 30);

        assertThat(price.energyAmount()).isEqualTo(bd("4.94"));
        assertThat(price.startFee()).isEqualTo(bd("1.00"));
        assertThat(price.idleFee()).isEqualTo(bd("2.50"));
        assertThat(price.idleMinutes()).isEqualTo(25);
        assertThat(price.total()).isEqualTo(bd("8.44"));
    }

    @Test
    void everyAmountHasScaleTwoEvenWhenTheTariffHasMoreDecimals() {
        Price price = Pricer.price(tariff("0.3900", "0.5", "0.1000"), 1_000, 60);

        assertThat(price.energyAmount().scale()).isEqualTo(2);
        assertThat(price.startFee().scale()).isEqualTo(2);
        assertThat(price.idleFee().scale()).isEqualTo(2);
        assertThat(price.total().scale()).isEqualTo(2);
        assertThat(price.total()).isEqualTo(bd("0.99"));
    }

    @Test
    void roundsHalfUpAtTheMidpoint() {
        // 1 kWh × 0.0050 = 0.0050 → 0.01 (HALF_UP); HALF_EVEN would give 0.00
        assertThat(Pricer.price(tariff("0.0050", "0", "0"), 1_000, 0).energyAmount()).isEqualTo(bd("0.01"));
        // 1 kWh × 0.0149 → 0.01 ; 0.0150 → 0.02
        assertThat(Pricer.price(tariff("0.0149", "0", "0"), 1_000, 0).energyAmount()).isEqualTo(bd("0.01"));
        assertThat(Pricer.price(tariff("0.0150", "0", "0"), 1_000, 0).energyAmount()).isEqualTo(bd("0.02"));
    }

    @Test
    void doesNotAccumulateBinaryFloatingPointError() {
        // classic float traps: 3 kWh × 0.10 must be exactly 0.30
        assertThat(Pricer.price(tariff("0.10", "0", "0"), 3_000, 0).energyAmount()).isEqualTo(bd("0.30"));
        // 33 333 Wh × 0.3333 = 11.1096... → 11.11
        assertThat(Pricer.price(tariff("0.3333", "0", "0"), 33_333, 0).energyAmount()).isEqualTo(bd("11.11"));
    }

    @Test
    void totalIsTheExactSumOfTheRoundedLines() {
        Price price = Pricer.price(tariff("0.3333", "0.335", "0.0333"), 7_777, 7 * 60);

        assertThat(price.total()).isEqualTo(price.energyAmount().add(price.startFee()).add(price.idleFee()));
    }

    @Test
    void onlyFullIdleMinutesAreCharged() {
        assertThat(Pricer.price(tariff("1", "0", "0.10"), 1_000, 59).idleMinutes()).isZero();
        assertThat(Pricer.price(tariff("1", "0", "0.10"), 1_000, 60).idleMinutes()).isEqualTo(1);
        assertThat(Pricer.price(tariff("1", "0", "0.10"), 1_000, 119).idleMinutes()).isEqualTo(1);
    }

    @Test
    void zeroEnergySessionIsFree() {
        Price price = Pricer.price(tariff("0.40", "1.00", "0.10"), 0, 3_600);

        assertThat(price.total()).isEqualTo(bd("0.00"));
        assertThat(price.startFee()).isEqualTo(bd("0.00"));
        assertThat(price.idleFee()).isEqualTo(bd("0.00"));
        assertThat(price.idleMinutes()).isZero();
    }

    @Test
    void freeTariffGivesZero() {
        assertThat(Pricer.price(tariff("0", "0", "0"), 50_000, 600).total()).isEqualTo(bd("0.00"));
    }

    @Test
    void largeSessionsStayExact() {
        // 1 000 000 kWh (10^9 Wh) at 0.3999 = 399 900.00 exactly
        assertThat(Pricer.price(tariff("0.3999", "0", "0"), 1_000_000_000L, 0).total()).isEqualTo(bd("399900.00"));
        // 999 999 999 Wh at 0.3999 = 399 899.9996...  → 399 900.00
        assertThat(Pricer.price(tariff("0.3999", "0", "0"), 999_999_999L, 0).total()).isEqualTo(bd("399900.00"));
    }

    @Test
    void negativeInputsAreRejected() {
        assertThatThrownBy(() -> Pricer.price(tariff("1", "0", "0"), -1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Pricer.price(tariff("1", "0", "0"), 1, -1)).isInstanceOf(IllegalArgumentException.class);
    }
}
