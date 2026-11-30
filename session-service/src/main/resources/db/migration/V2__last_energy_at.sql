-- When the energy reading last increased; the gap to stopped_at is idle time (billing).
ALTER TABLE charging_session ADD COLUMN last_energy_at TIMESTAMPTZ;
