package dev.chargeflow.billing.domain;

import java.time.Instant;

/**
 * No tariff was valid when the session started. Retrying immediately cannot help, so the record is
 * dead-lettered; once an operator adds the missing tariff it can be replayed from the DLT.
 */
public class NoApplicableTariffException extends PoisonEventException {

    public NoApplicableTariffException(Instant startedAt) {
        super("No tariff valid at " + startedAt);
    }
}
