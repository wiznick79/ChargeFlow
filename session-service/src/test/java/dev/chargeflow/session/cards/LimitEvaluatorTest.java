package dev.chargeflow.session.cards;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static dev.chargeflow.session.cards.CardStatus.ACCEPTED;
import static dev.chargeflow.session.cards.CardStatus.BLOCKED;
import static dev.chargeflow.session.cards.CardStatus.LIMIT_REACHED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class LimitEvaluatorTest {

    private static final UUID FLEET_ID = UUID.fromString("00000000-0000-0000-0000-00000000f1ee");

    private static BigDecimal eur(String amount) {
        return new BigDecimal(amount);
    }

    private static CardSnapshot card(CardStatus status, String limit, String currency) {
        return new CardSnapshot("CARD-1", status, null, null, limit == null ? null : eur(limit), currency);
    }

    private static CardSnapshot fleetCard(CardStatus status) {
        return new CardSnapshot("CARD-1", status, null, FLEET_ID, null, null);
    }

    private static Optional<FleetSnapshot> fleet(String limit) {
        return Optional.of(new FleetSnapshot(FLEET_ID, "Acme", limit == null ? null : eur(limit), "EUR"));
    }

    static Stream<Arguments> cases() {
        return Stream.of(
                arguments("no limits stays accepted",
                        card(ACCEPTED, null, null), "1000.00", Optional.empty(), "0", ACCEPTED),
                arguments("card spend below the limit",
                        card(ACCEPTED, "10.00", "EUR"), "9.99", Optional.empty(), "0", ACCEPTED),
                arguments("card spend equal to the limit",
                        card(ACCEPTED, "10.00", "EUR"), "10.00", Optional.empty(), "0", LIMIT_REACHED),
                arguments("card spend above the limit",
                        card(ACCEPTED, "10.00", "EUR"), "12.50", Optional.empty(), "0", LIMIT_REACHED),
                arguments("zero limit blocks at once",
                        card(ACCEPTED, "0.00", "EUR"), "0", Optional.empty(), "0", LIMIT_REACHED),
                arguments("limit reached is cleared when spend is back under (new month)",
                        card(LIMIT_REACHED, "10.00", "EUR"), "0", Optional.empty(), "0", ACCEPTED),
                arguments("limit reached is cleared when the limit is removed",
                        card(LIMIT_REACHED, null, null), "50.00", Optional.empty(), "0", ACCEPTED),
                arguments("fleet: this card alone is under, the sum of two cards crosses the fleet limit",
                        fleetCard(ACCEPTED), "2.00", fleet("3.00"), "4.00", LIMIT_REACHED),
                arguments("fleet: the sum of two cards is under the fleet limit",
                        fleetCard(ACCEPTED), "1.00", fleet("3.00"), "2.50", ACCEPTED),
                arguments("fleet without a limit does not block",
                        fleetCard(ACCEPTED), "2.00", fleet(null), "400.00", ACCEPTED),
                arguments("card limit applies inside a fleet too",
                        new CardSnapshot("CARD-1", ACCEPTED, null, FLEET_ID, eur("1.00"), "EUR"),
                        "1.00", fleet("100.00"), "1.00", LIMIT_REACHED),
                arguments("blocked is never changed to accepted",
                        card(BLOCKED, null, null), "0", Optional.empty(), "0", BLOCKED),
                arguments("blocked stays blocked over the limit too",
                        card(BLOCKED, "1.00", "EUR"), "5.00", Optional.empty(), "0", BLOCKED),
                arguments("blocked fleet card stays blocked when the fleet is under its limit",
                        fleetCard(BLOCKED), "0", fleet("3.00"), "0", BLOCKED));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void status(String name, CardSnapshot card, String cardSpend, Optional<FleetSnapshot> fleet, String fleetSpend,
                CardStatus expected) {
        assertThat(LimitEvaluator.status(card, eur(cardSpend), fleet, eur(fleetSpend))).isEqualTo(expected);
    }

    static Stream<Arguments> spendCases() {
        return Stream.of(
                arguments("only the limit currency counts", Map.of("EUR", eur("2.00"), "USD", eur("7.00")), "EUR", "2.00"),
                arguments("a CDR in another currency is not counted", Map.of("USD", eur("7.00")), "EUR", "0"),
                arguments("no spend at all", Map.of(), "EUR", "0"),
                arguments("no limit currency counts nothing", Map.of("EUR", eur("2.00")), null, "0"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("spendCases")
    void spendIn(String name, Map<String, BigDecimal> spend, String limitCurrency, String expected) {
        assertThat(LimitEvaluator.spendIn(spend, limitCurrency)).isEqualByComparingTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("currencyMismatch")
    void currencyMismatchIsNotCountedTowardTheLimit(String name, Map<String, BigDecimal> spend, CardStatus expected) {
        CardSnapshot limited = card(ACCEPTED, "1.00", "EUR");
        assertThat(LimitEvaluator.status(limited, LimitEvaluator.spendIn(spend, limited.currency()), Optional.empty(),
                BigDecimal.ZERO)).isEqualTo(expected);
    }

    static Stream<Arguments> currencyMismatch() {
        return Stream.of(
                arguments("5.00 USD against a 1.00 EUR limit", Map.of("USD", eur("5.00")), ACCEPTED),
                arguments("2.00 EUR against a 1.00 EUR limit", Map.of("EUR", eur("2.00"), "USD", eur("5.00")),
                        LIMIT_REACHED));
    }
}
