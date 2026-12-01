package dev.chargeflow.ocpi.model;

import java.math.BigDecimal;

/** OCPI {@code Price}. Only the amount without VAT is known: tariffs carry no tax information. */
public record Price(BigDecimal exclVat) {
}
