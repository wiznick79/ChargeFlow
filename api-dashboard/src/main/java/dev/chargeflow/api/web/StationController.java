package dev.chargeflow.api.web;

import dev.chargeflow.api.model.StationDetails;
import dev.chargeflow.api.model.StationView;
import dev.chargeflow.api.query.SessionQueries;
import dev.chargeflow.api.query.StationReader;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/stations")
@Tag(name = "Stations")
public class StationController {

    private final StationReader stations;
    private final SessionQueries sessions;

    public StationController(StationReader stations, SessionQueries sessions) {
        this.stations = stations;
        this.sessions = sessions;
    }

    @GetMapping
    @Operation(summary = "List stations with their live status (from Redis)")
    public List<StationView> list() {
        return stations.findAll();
    }

    @GetMapping("/{id}")
    @Operation(summary = "A station's live state and its running sessions",
            description = "404 if the station has never been seen.")
    public StationDetails get(@PathVariable String id) {
        StationView station = stations.find(id)
                .orElseThrow(() -> new NotFoundException("Unknown station: " + id));
        return new StationDetails(station, sessions.findActive(id));
    }
}
