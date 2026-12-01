package dev.chargeflow.ocpi.mapping;

import dev.chargeflow.ocpi.config.OcpiProperties;
import dev.chargeflow.ocpi.model.Connector;
import dev.chargeflow.ocpi.model.Evse;
import dev.chargeflow.ocpi.model.Location;
import dev.chargeflow.ocpi.query.LiveStations.LiveStation;
import dev.chargeflow.ocpi.query.LocationRow;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * A location row plus the station's live state to an OCPI Location: one EVSE per connector known in
 * Redis, each with one connector described by the configured defaults.
 */
public class LocationMapper {

    private final OcpiProperties properties;

    public LocationMapper(OcpiProperties properties) {
        this.properties = properties;
    }

    public Location toLocation(LocationRow row, LiveStation live) {
        Instant lastUpdated = row.lastUpdated().truncatedTo(ChronoUnit.SECONDS);
        var defaults = properties.connector();
        List<Evse> evses = new ArrayList<>();
        live.connectorStatus().forEach((connectorId, status) -> evses.add(new Evse(
                OcpiIds.evseUid(row.stationId(), connectorId),
                OcpiIds.evseId(properties, row.stationId(), connectorId),
                EvseStatusMapper.fromLiveState(status, live.online()),
                List.of(new Connector(OcpiIds.CONNECTOR_ID, defaults.standard(), defaults.format(),
                        defaults.powerType(), defaults.maxVoltage(), defaults.maxAmperage(), lastUpdated)),
                lastUpdated)));
        return new Location(properties.countryCode(), properties.partyId(), row.stationId(), true, row.name(),
                row.address(), row.city(), row.postalCode(), row.country(),
                OcpiIds.coordinates(row.latitude(), row.longitude()), row.timeZone(), evses, lastUpdated);
    }
}
