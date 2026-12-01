package dev.chargeflow.ocpi.query;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;

/** A row of {@code ocpi.station_location}; the station id is the OCPI location id. */
public record LocationRow(String stationId, String name, String address, String city, String postalCode,
                          String country, BigDecimal latitude, BigDecimal longitude, String timeZone,
                          Instant lastUpdated) {

    static final String COLUMNS = "station_id, name, address, city, postal_code, country, latitude, longitude, "
            + "time_zone, last_updated";

    /** Reads the columns of {@link #COLUMNS}, each with {@code prefix} in front of its label. */
    static LocationRow map(ResultSet rs, String prefix) throws SQLException {
        return new LocationRow(rs.getString(prefix + "station_id"), rs.getString(prefix + "name"),
                rs.getString(prefix + "address"), rs.getString(prefix + "city"), rs.getString(prefix + "postal_code"),
                trim(rs.getString(prefix + "country")), rs.getBigDecimal(prefix + "latitude"),
                rs.getBigDecimal(prefix + "longitude"), rs.getString(prefix + "time_zone"),
                instant(rs, prefix + "last_updated"));
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    static String trim(String value) {
        return value == null ? null : value.trim();
    }
}
