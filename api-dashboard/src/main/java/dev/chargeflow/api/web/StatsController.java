package dev.chargeflow.api.web;

import dev.chargeflow.api.model.StatsSummary;
import dev.chargeflow.api.query.StatsQueries;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/stats")
@Tag(name = "Statistics")
public class StatsController {

    private final StatsQueries stats;

    public StatsController(StatsQueries stats) {
        this.stats = stats;
    }

    @GetMapping("/summary")
    @Operation(summary = "Totals: energy, sessions, revenue per currency, stations online")
    public StatsSummary summary() {
        return stats.summary();
    }
}
