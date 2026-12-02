-- Sample data, loaded only with the `dev` profile. Repeatable: re-applied whenever this file changes.
-- Fictional addresses for the simulator's stations (CF-001..CF-003) and the smoke-test station CF-004; the coordinates are in central Berlin.
INSERT INTO station_location (station_id, name, address, city, postal_code, country, latitude, longitude, time_zone) VALUES
    ('CF-001', 'ChargeFlow Depot Nord', 'Beispielweg 1',   'Berlin', '10115', 'DEU', 52.531000, 13.384000, 'Europe/Berlin'),
    ('CF-002', 'ChargeFlow Depot Mitte', 'Musterallee 12', 'Berlin', '10117', 'DEU', 52.517000, 13.389000, 'Europe/Berlin'),
    ('CF-003', 'ChargeFlow Depot Ost',  'Probestrasse 7',  'Berlin', '10243', 'DEU', 52.511000, 13.443000, 'Europe/Berlin'),
    ('CF-004', 'ChargeFlow Smoke Test', 'Testplatz 4',    'Berlin', '10178', 'DEU', 52.521000, 13.413000, 'Europe/Berlin')
ON CONFLICT (station_id) DO UPDATE SET
    name = EXCLUDED.name, address = EXCLUDED.address, city = EXCLUDED.city, postal_code = EXCLUDED.postal_code,
    country = EXCLUDED.country, latitude = EXCLUDED.latitude, longitude = EXCLUDED.longitude,
    time_zone = EXCLUDED.time_zone, last_updated = now();
