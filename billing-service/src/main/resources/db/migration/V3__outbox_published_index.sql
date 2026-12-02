-- Retention deletes published rows by published_at; without this every hourly run would scan the whole outbox.
CREATE INDEX IF NOT EXISTS idx_outbox_published_at ON outbox (published_at) WHERE published_at IS NOT NULL;
