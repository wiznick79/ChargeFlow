package dev.chargeflow.session.cards;

import dev.chargeflow.session.CardSync;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The hourly reconciler, against mocked repositories and a fixed clock. */
class CardReconcilerTest {

    private static final LocalDate NOVEMBER = LocalDate.of(2026, 11, 1);
    private static final LocalDate DECEMBER = LocalDate.of(2026, 12, 1);
    private static final UUID FLEET = UUID.fromString("00000000-0000-0000-0000-0000000f1ee7");

    private final CardRepository cards = mock(CardRepository.class);
    private final SpendRepository spend = mock(SpendRepository.class);
    private final CardSync cardSync = mock(CardSync.class);

    private CardReconciler reconcilerAt(String instant) {
        Clock clock = Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
        var tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
        var limits = new CardLimits(tx, cards, spend, mock(StringRedisTemplate.class), clock);
        return new CardReconciler(cards, limits, cardSync);
    }

    private void cardBlockedByNovemberSpend() {
        when(cards.groupsToReconcile()).thenReturn(List.of(CardGroup.ofCard("CARD-NOV")));
        when(cards.find("CARD-NOV")).thenReturn(Optional.of(new CardSnapshot("CARD-NOV", CardStatus.LIMIT_REACHED,
                "Nora", null, new BigDecimal("1.00"), "EUR")));
        when(spend.spendOfCard("CARD-NOV", NOVEMBER)).thenReturn(Map.of("EUR", new BigDecimal("2.00")));
        when(spend.spendOfCard("CARD-NOV", DECEMBER)).thenReturn(Map.of());
    }

    @Test
    void onTheFirstDayOfANewUtcMonthACardBlockedOnlyByLastMonthsSpendIsAcceptedAgain() {
        cardBlockedByNovemberSpend();

        reconcilerAt("2026-12-01T00:30:00Z").reconcile();

        verify(cards).updateStatus("CARD-NOV", CardStatus.LIMIT_REACHED, CardStatus.ACCEPTED);
        verify(cardSync).publish();
    }

    @Test
    void beforeTheUtcMonthEndsTheCardStaysBlocked() {
        cardBlockedByNovemberSpend();

        // 00:30 on 1 December in Berlin, still November in UTC
        reconcilerAt("2026-11-30T23:30:00Z").reconcile();

        verify(cards, never()).updateStatus(anyString(), any(), any());
        verify(cardSync).publish();
    }

    @Test
    void aNewMonthAlsoClearsAFleetLimit() {
        when(cards.groupsToReconcile()).thenReturn(List.of(CardGroup.ofFleet(FLEET)));
        when(cards.fleet(FLEET)).thenReturn(Optional.of(new FleetSnapshot(FLEET, "Acme", new BigDecimal("3.00"), "EUR")));
        when(cards.inFleet(FLEET)).thenReturn(List.of(
                new CardSnapshot("FLEET-A", CardStatus.LIMIT_REACHED, null, FLEET, null, null),
                new CardSnapshot("FLEET-B", CardStatus.LIMIT_REACHED, null, FLEET, null, null)));
        when(spend.spendOfFleet(FLEET, NOVEMBER)).thenReturn(Map.of(
                "FLEET-A", Map.of("EUR", new BigDecimal("2.00")), "FLEET-B", Map.of("EUR", new BigDecimal("2.00"))));
        when(spend.spendOfFleet(FLEET, DECEMBER)).thenReturn(Map.of());

        reconcilerAt("2026-12-01T00:00:00Z").reconcile();

        verify(cards).updateStatus("FLEET-A", CardStatus.LIMIT_REACHED, CardStatus.ACCEPTED);
        verify(cards).updateStatus("FLEET-B", CardStatus.LIMIT_REACHED, CardStatus.ACCEPTED);
    }

    @Test
    void aFailingGroupDoesNotStopTheOthersNorTheRedisRepair() {
        when(cards.groupsToReconcile()).thenReturn(List.of(CardGroup.ofCard("BROKEN"), CardGroup.ofCard("CARD-NOV")));
        when(cards.find("BROKEN")).thenThrow(new IllegalStateException("boom"));
        when(cards.find("CARD-NOV")).thenReturn(Optional.of(new CardSnapshot("CARD-NOV", CardStatus.LIMIT_REACHED,
                null, null, new BigDecimal("1.00"), "EUR")));

        reconcilerAt("2026-12-01T00:30:00Z").reconcile();

        verify(cards).updateStatus("CARD-NOV", CardStatus.LIMIT_REACHED, CardStatus.ACCEPTED);
        verify(cardSync).publish();
    }
}
