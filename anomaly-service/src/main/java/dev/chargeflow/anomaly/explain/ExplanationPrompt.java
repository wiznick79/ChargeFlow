package dev.chargeflow.anomaly.explain;

import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.SessionFact;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * The fixed prompt template. It is built from the rule name, the severity and numbers only (energy,
 * durations, average power, thresholds, counts). No card, session or station identifier is ever put in:
 * the text says "a card" and "another station" (ADR 0014).
 */
final class ExplanationPrompt {

    private ExplanationPrompt() {
    }

    static String build(Finding finding, SessionFact fact) {
        StringBuilder facts = new StringBuilder();
        line(facts, "Energy delivered", kwh(fact.energyWh()));
        line(facts, "Session duration", minutes(Duration.between(fact.startedAt(), fact.stoppedAt()).toSeconds()));
        Map<String, Object> detail = finding.detail() == null ? Map.of() : finding.detail();
        if (detail.get("windowSeconds") instanceof Number n) {
            line(facts, "Charging window", minutes(n.longValue()));
        }
        if (detail.get("averagePowerKw") instanceof Number n) {
            line(facts, "Average power over that window", number(n.doubleValue()) + " kW");
        }
        if (detail.get("limitKw") instanceof Number n) {
            line(facts, "Configured plausibility limit", number(n.doubleValue()) + " kW");
        }
        if (detail.get("thresholdSeconds") instanceof Number n) {
            line(facts, "Configured idle threshold", minutes(n.longValue()));
        }
        if (detail.get("otherSessionCount") instanceof Number n) {
            line(facts, "Overlapping sessions of the same card at another station", n.longValue() + " other session(s)");
        }
        return """
                You help the operator of an electric-vehicle charging network read an automatic alert. A rule \
                engine flagged one completed charging session.

                Rule: %s
                Severity: %s
                Facts (all identifiers have been removed; "a card" is the card that was used, "another station" \
                is a different charge point):
                %s

                Answer in exactly 2 sentences of plain language for a non-expert: say what the rule noticed and \
                one harmless thing worth checking. Say that this is only a hint for a human to look at. Do not \
                speculate about fraud or blame anyone, and do not state guesses as facts."""
                .formatted(finding.rule(), finding.severity(), facts.toString().stripTrailing());
    }

    private static void line(StringBuilder sb, String label, String value) {
        sb.append("- ").append(label).append(": ").append(value).append('\n');
    }

    private static String kwh(long wh) {
        return String.format(Locale.ROOT, "%.2f kWh", wh / 1000.0);
    }

    private static String minutes(long seconds) {
        return number(seconds / 60.0) + " minutes";
    }

    private static String number(double value) {
        return value == Math.rint(value) ? Long.toString((long) value) : String.format(Locale.ROOT, "%.2f", value);
    }
}
