-- All new columns are nullable and have no default, so no row is rewritten and nothing is blocked.
-- Version 1.1 names its columns, so it keeps working, but it ignores blocks.

-- Changing a table waits for running queries, and later queries, redirects among them, then wait
-- behind it. Give up instead: the migration is rolled back and runs again at the next start.
SET LOCAL lock_timeout = '2s';

-- links before api_keys, in the order in which a create uses the two tables, so that they cannot deadlock.
ALTER TABLE links ADD COLUMN blocked_at timestamptz;
ALTER TABLE api_keys ADD COLUMN blocked_at timestamptz;

COMMENT ON COLUMN links.blocked_at IS
    'When an operator blocked this link. Null if the link itself is not blocked; its key can still be.';
COMMENT ON COLUMN api_keys.blocked_at IS
    'When an operator blocked this key, and with it every link it owns. Null if the key is not blocked.';
COMMENT ON COLUMN links.last_visited_at IS
    'The start of the idle period: the latest stored visit, or a later removal of a block. '
    'Kept only for links with idle expiry; null before the first of either.';

-- One row for each successful block and unblock. Rows are never changed or deleted.
CREATE TABLE block_records (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    link_id       bigint REFERENCES links (id),
    api_key_id    bigint REFERENCES api_keys (id),
    action        varchar(10)  NOT NULL CHECK (action IN ('BLOCK', 'UNBLOCK')),
    operator_name varchar(100) NOT NULL,
    reason        varchar(500) NOT NULL,
    recorded_at   timestamptz  NOT NULL,
    changed       boolean      NOT NULL,
    CONSTRAINT block_records_one_target CHECK (num_nonnulls(link_id, api_key_id) = 1)
);

COMMENT ON COLUMN block_records.operator_name IS
    'Text and not a reference, because operator keys are not stored in the database.';
COMMENT ON COLUMN block_records.changed IS
    'False if the target was already blocked, or already had no block of this kind.';

CREATE INDEX block_records_link_idx ON block_records (link_id, id) WHERE link_id IS NOT NULL;
CREATE INDEX block_records_api_key_idx ON block_records (api_key_id, id) WHERE api_key_id IS NOT NULL;
