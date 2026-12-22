-- Index-only scans of the statistics index depend on recent vacuuming, and this table
-- only ever grows by inserts, so vacuum after 2% new rows instead of the default 20%.
CREATE TABLE click_events (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    link_id       bigint      NOT NULL REFERENCES links (id),
    clicked_at    timestamptz NOT NULL,
    referrer_host varchar(255),
    visitor_hash  bigint      NOT NULL
) WITH (autovacuum_vacuum_insert_scale_factor = 0.02);

COMMENT ON COLUMN click_events.referrer_host IS 'Host only, never the path or query. Null for direct clicks.';
COMMENT ON COLUMN click_events.visitor_hash IS
    'First 64 bits of a salted HMAC-SHA-256 of IP and user agent. Neither is ever stored.';

CREATE INDEX click_events_stats_idx ON click_events (link_id, clicked_at) INCLUDE (referrer_host, visitor_hash);
