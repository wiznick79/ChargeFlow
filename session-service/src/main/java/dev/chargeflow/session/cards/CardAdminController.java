package dev.chargeflow.session.cards;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Operator API for fleets, cards and their monthly limits. Writes need role {@code admin} and reads
 * {@code read} or {@code admin} when authentication is on (ADR 0010). Errors are problem+json.
 */
@RestController
@RequestMapping("/admin")
public class CardAdminController {

    // OCPP 1.6 idTag: up to 20 characters
    private static final Pattern ID_TAG = Pattern.compile("[A-Za-z0-9._:-]{1,20}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    // NUMERIC(12,2): at most 10 digits before the decimal point
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999999.99");

    private final CardLimits limits;
    private final CardRepository cards;
    private final SpendRepository spend;

    public CardAdminController(CardLimits limits, CardRepository cards, SpendRepository spend) {
        this.limits = limits;
        this.cards = cards;
        this.spend = spend;
    }

    public record FleetRequest(String name, BigDecimal monthlyLimit, String currency) {
    }

    public record FleetResponse(UUID id, String name, BigDecimal monthlyLimit, String currency) {
    }

    /** Full replacement of the card; {@code status} is required (ACCEPTED or BLOCKED). */
    public record CardRequest(String status, String ownerName, UUID fleetId, BigDecimal monthlyLimit,
                              String currency) {
    }

    /** {@code spendThisMonth}: the card's spend in the current UTC month, by currency. */
    public record CardResponse(String idTag, CardStatus status, String ownerName, UUID fleetId,
                               BigDecimal monthlyLimit, String currency, Map<String, BigDecimal> spendThisMonth) {
    }

    @PostMapping("/fleets")
    public ResponseEntity<FleetResponse> createFleet(@RequestBody FleetRequest request) {
        if (request.name() == null || request.name().isBlank() || request.name().length() > 100) {
            throw new CardLimits.InvalidCardException("name must be 1-100 characters");
        }
        BigDecimal limit = money(request.monthlyLimit());
        String currency = currency(request.currency(), limit);
        var fleet = new FleetSnapshot(UUID.randomUUID(), request.name().strip(), limit, currency);
        cards.insertFleet(fleet);
        return ResponseEntity.created(URI.create("/admin/fleets/" + fleet.id()))
                .body(new FleetResponse(fleet.id(), fleet.name(), fleet.monthlyLimit(), fleet.currency()));
    }

    @PutMapping("/cards/{idTag}")
    public CardResponse putCard(@PathVariable String idTag, @RequestBody CardRequest request) {
        if (!ID_TAG.matcher(idTag).matches()) {
            throw new CardLimits.InvalidCardException(
                    "idTag must be 1-20 characters of letters, digits, '.', '_', ':' or '-'");
        }
        CardStatus status = requestedStatus(request.status());
        BigDecimal limit = money(request.monthlyLimit());
        String currency = currency(request.currency(), limit);
        if (request.ownerName() != null && request.ownerName().length() > 200) {
            throw new CardLimits.InvalidCardException("ownerName must be at most 200 characters");
        }
        CardSnapshot card = limits.putCard(
                new CardSnapshot(idTag, status, request.ownerName(), request.fleetId(), limit, currency));
        return response(card, spend.spendOfCard(idTag, limits.currentMonth()));
    }

    @GetMapping("/cards")
    public List<CardResponse> listCards() {
        Map<String, Map<String, BigDecimal>> spendByCard = spend.spendOfAll(limits.currentMonth());
        return cards.all().stream().map(c -> response(c, spendByCard.getOrDefault(c.idTag(), Map.of()))).toList();
    }

    private static CardResponse response(CardSnapshot c, Map<String, BigDecimal> spendThisMonth) {
        return new CardResponse(c.idTag(), c.status(), c.ownerName(), c.fleetId(), c.monthlyLimit(), c.currency(),
                spendThisMonth);
    }

    private static CardStatus requestedStatus(String status) {
        if ("ACCEPTED".equals(status)) {
            return CardStatus.ACCEPTED;
        }
        if ("BLOCKED".equals(status)) {
            return CardStatus.BLOCKED;
        }
        throw new CardLimits.InvalidCardException("status must be ACCEPTED or BLOCKED "
                + "(LIMIT_REACHED is set by the limit evaluator)");
    }

    /** Null stays null (no limit); otherwise 0 or more, at most two decimals, scale 2. */
    private static BigDecimal money(BigDecimal amount) {
        if (amount == null) {
            return null;
        }
        if (amount.signum() < 0) {
            throw new CardLimits.InvalidCardException("monthlyLimit must not be negative");
        }
        if (amount.stripTrailingZeros().scale() > 2) {
            throw new CardLimits.InvalidCardException("monthlyLimit must have at most two decimals");
        }
        if (amount.compareTo(MAX_AMOUNT) > 0) {
            throw new CardLimits.InvalidCardException("monthlyLimit must be at most " + MAX_AMOUNT);
        }
        return amount.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static String currency(String currency, BigDecimal limit) {
        if (currency == null) {
            if (limit != null) {
                throw new CardLimits.InvalidCardException("currency is required with a monthlyLimit");
            }
            return null;
        }
        if (!CURRENCY.matcher(currency).matches()) {
            throw new CardLimits.InvalidCardException("currency must be an ISO 4217 code such as EUR");
        }
        return currency;
    }

    @ExceptionHandler(CardLimits.InvalidCardException.class)
    ProblemDetail invalid(CardLimits.InvalidCardException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ProblemDetail duplicate(DuplicateKeyException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "a fleet with this name already exists");
    }
}
