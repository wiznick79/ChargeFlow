package dev.chargeflow.ocpi.web;

import dev.chargeflow.ocpi.mapping.LocationMapper;
import dev.chargeflow.ocpi.model.Location;
import dev.chargeflow.ocpi.model.OcpiResponse;
import dev.chargeflow.ocpi.query.LiveStations;
import dev.chargeflow.ocpi.query.LocationQueries;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** OCPI 2.2.1 Locations module, CPO side, sender interface (pull). */
@RestController
@RequestMapping("/ocpi/cpo/2.2.1/locations")
public class LocationsController {

    private final LocationQueries locations;
    private final LiveStations live;
    private final LocationMapper mapper;
    private final OcpiUrls urls;

    public LocationsController(LocationQueries locations, LiveStations live, LocationMapper mapper, OcpiUrls urls) {
        this.locations = locations;
        this.live = live;
        this.mapper = mapper;
        this.urls = urls;
    }

    @GetMapping
    public ResponseEntity<OcpiResponse<List<Location>>> list(
            @RequestParam(name = "offset", required = false) String offset,
            @RequestParam(name = "limit", required = false) String limit,
            @RequestParam(name = "date_from", required = false) String dateFrom,
            @RequestParam(name = "date_to", required = false) String dateTo,
            HttpServletRequest request) {
        Paging paging = Paging.of(offset, limit, dateFrom, dateTo);
        var page = locations.find(paging.window(), paging.offset(), paging.limit());
        List<Location> data = page.items().stream()
                .map(row -> mapper.toLocation(row, live.read(row.stationId()))).toList();
        return PagedResponses.of(data, page.total(), paging, urls, request);
    }

    @GetMapping("/{location_id}")
    public OcpiResponse<Location> one(@PathVariable("location_id") String locationId) {
        var row = locations.findById(locationId).orElseThrow(() -> new UnknownLocationException(locationId));
        return OcpiResponse.success(mapper.toLocation(row, live.read(row.stationId())));
    }
}
