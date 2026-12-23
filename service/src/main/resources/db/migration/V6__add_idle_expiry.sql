-- All new columns are nullable and have no default, so no row is rewritten, and links that already
-- exist have no idle expiry. Version 1.0 names its columns, so it keeps working.

-- Changing a table waits for running queries, and later queries, redirects among them, then wait
-- behind it. Give up instead: the migration is rolled back and runs again at the next start.
SET LOCAL lock_timeout = '2s';

-- Before links, in the order in which a create uses the two tables, so that they cannot deadlock.
ALTER TABLE idempotency_keys
    ADD COLUMN idle_expiry_days smallint,
    ADD COLUMN idle_expiry_days_valid_for timestamptz;

COMMENT ON COLUMN idempotency_keys.idle_expiry_days IS
    'The submitted idleExpiryDays, or 0 for none. Only counts if idle_expiry_days_valid_for equals expires_at.';
COMMENT ON COLUMN idempotency_keys.idle_expiry_days_valid_for IS
    'The expires_at of the record that idle_expiry_days belongs to. Version 1.0 sets neither column, but '
    'changes expires_at when it replaces an expired record, so a value left over from that record does not count.';

-- NOT VALID skips checking the existing rows, which are all null. New values are checked.
ALTER TABLE links
    ADD COLUMN idle_expiry_days smallint,
    ADD COLUMN last_visited_at timestamptz,
    ADD CONSTRAINT links_idle_expiry_days_range CHECK (idle_expiry_days BETWEEN 1 AND 365) NOT VALID;

COMMENT ON COLUMN links.idle_expiry_days IS
    'Periods of 24 hours without a visit after which the link expires. Null for no idle expiry.';
COMMENT ON COLUMN links.last_visited_at IS
    'The latest stored visit. Kept only for links with idle expiry; null before the first visit.';
