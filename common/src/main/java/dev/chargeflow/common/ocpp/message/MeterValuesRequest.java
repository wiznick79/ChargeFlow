package dev.chargeflow.common.ocpp.message;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.chargeflow.common.ocpp.OcppErrorCode;
import dev.chargeflow.common.ocpp.OcppProtocolException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MeterValuesRequest(
        Integer connectorId,
        Long transactionId,
        List<MeterValue> meterValue) implements OcppRequest {

    public static final String ENERGY = "Energy.Active.Import.Register";
    public static final String POWER = "Power.Active.Import";

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MeterValue(Instant timestamp, List<SampledValue> sampledValue) {
    }

    /** {@code value} is a decimal string; measurand defaults to energy, unit to Wh (or W). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SampledValue(String value, String context, String measurand, String unit) {
    }

    /** The energy (and optionally power) reading extracted from a MeterValues message. */
    public record Reading(Instant timestamp, long energyWh, Integer powerW) {
    }

    @Override
    public void validate() {
        OcppRequest.requirePresent(connectorId, "connectorId");
        OcppRequest.require(connectorId >= 0, OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION,
                "connectorId must be >= 0");
        OcppRequest.require(meterValue != null && !meterValue.isEmpty(),
                OcppErrorCode.OCCURRENCE_CONSTRAINT_VIOLATION, "meterValue must contain at least one entry");
        for (MeterValue mv : meterValue) {
            OcppRequest.require(mv != null && mv.timestamp() != null,
                    OcppErrorCode.OCCURRENCE_CONSTRAINT_VIOLATION, "meterValue.timestamp is required");
            OcppRequest.require(mv.sampledValue() != null && !mv.sampledValue().isEmpty(),
                    OcppErrorCode.OCCURRENCE_CONSTRAINT_VIOLATION, "meterValue.sampledValue must not be empty");
            for (SampledValue sv : mv.sampledValue()) {
                OcppRequest.require(sv != null && sv.value() != null,
                        OcppErrorCode.OCCURRENCE_CONSTRAINT_VIOLATION, "sampledValue.value is required");
            }
        }
    }

    /**
     * Picks the latest meterValue entry that carries an energy register sample and normalizes it:
     * energy to Wh (accepting Wh or kWh), power to W (accepting W or kW).
     *
     * @throws OcppProtocolException if no entry has an energy register sample or a value is not numeric
     */
    public Reading latestReading() {
        MeterValue latest = meterValue.stream()
                .filter(mv -> mv.sampledValue().stream().anyMatch(sv -> isMeasurand(sv, ENERGY)))
                .max(Comparator.comparing(MeterValue::timestamp))
                .orElseThrow(() -> new OcppProtocolException(OcppErrorCode.OCCURRENCE_CONSTRAINT_VIOLATION,
                        "A " + ENERGY + " sample is required"));

        long energyWh = latest.sampledValue().stream()
                .filter(sv -> isMeasurand(sv, ENERGY))
                .findFirst()
                .map(sv -> toBase(sv, "Wh", "kWh"))
                .orElseThrow()
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact();

        Integer powerW = latest.sampledValue().stream()
                .filter(sv -> POWER.equals(sv.measurand()))
                .findFirst()
                .map(sv -> toBase(sv, "W", "kW").setScale(0, RoundingMode.HALF_UP).intValueExact())
                .orElse(null);

        return new Reading(latest.timestamp(), energyWh, powerW);
    }

    private static boolean isMeasurand(SampledValue sv, String measurand) {
        return sv.measurand() == null ? ENERGY.equals(measurand) : measurand.equals(sv.measurand());
    }

    /** Converts to the base unit (Wh or W); {@code kiloUnit} values are multiplied by 1000. */
    private static BigDecimal toBase(SampledValue sv, String baseUnit, String kiloUnit) {
        BigDecimal value;
        try {
            value = new BigDecimal(sv.value().trim());
        } catch (NumberFormatException e) {
            throw new OcppProtocolException(OcppErrorCode.TYPE_CONSTRAINT_VIOLATION,
                    "sampledValue.value is not numeric: " + sv.value());
        }
        String unit = sv.unit() == null ? baseUnit : sv.unit();
        if (unit.equals(kiloUnit)) {
            value = value.multiply(BigDecimal.valueOf(1000));
        } else if (!unit.equals(baseUnit)) {
            throw new OcppProtocolException(OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION,
                    "Unsupported unit " + unit + " (expected " + baseUnit + " or " + kiloUnit + ")");
        }
        if (value.signum() < 0) {
            throw new OcppProtocolException(OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION,
                    "sampledValue.value must not be negative");
        }
        return value;
    }
}
