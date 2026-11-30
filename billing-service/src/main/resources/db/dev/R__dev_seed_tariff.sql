-- Sample data, loaded only with the `dev` profile. Repeatable: re-applied whenever this file changes.
-- Tariff v1: 0.39 EUR/kWh, 0.50 EUR start fee, 0.10 EUR per idle minute.
INSERT INTO tariff (version, price_per_kwh, start_fee, idle_fee_per_min, currency, valid_from)
VALUES (1, 0.3900, 0.50, 0.1000, 'EUR', '2026-01-01T00:00:00Z')
ON CONFLICT (version) DO NOTHING;
