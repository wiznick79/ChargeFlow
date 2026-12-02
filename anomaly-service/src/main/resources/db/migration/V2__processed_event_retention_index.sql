-- Retention deletes by processed_at; without this every hourly run would scan the whole ledger.
CREATE INDEX IF NOT EXISTS idx_processed_event_processed_at ON processed_event (processed_at);
