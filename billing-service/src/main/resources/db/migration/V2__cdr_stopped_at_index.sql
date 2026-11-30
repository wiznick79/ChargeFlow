-- GET /api/cdrs filters and sorts by the time the session ended.
CREATE INDEX idx_cdr_stopped ON charge_detail_record (stopped_at DESC);
