CREATE TABLE api_keys (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name       varchar(100) NOT NULL UNIQUE,
    key_hash   bytea        NOT NULL UNIQUE CHECK (octet_length(key_hash) = 32),
    created_at timestamptz  NOT NULL,
    revoked_at timestamptz
);

COMMENT ON COLUMN api_keys.key_hash IS 'SHA-256 of the key. The key itself is never stored.';
