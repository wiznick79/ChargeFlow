-- Sample data, loaded only with the `dev` profile. Repeatable: re-applied whenever this file changes.
INSERT INTO auth_card (id_tag, status) VALUES
    ('CARD-001', 'ACCEPTED'),
    ('CARD-002', 'ACCEPTED'),
    ('CARD-003', 'ACCEPTED'),
    ('CARD-004', 'ACCEPTED'),
    ('CARD-BAD', 'BLOCKED')
ON CONFLICT (id_tag) DO UPDATE SET status = EXCLUDED.status;
