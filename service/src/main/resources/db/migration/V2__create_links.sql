-- 238328 = 62^3, so the first code is "1000" and every code has at least four characters.
CREATE SEQUENCE link_code_seq AS bigint
    START WITH 238328 MINVALUE 238328 INCREMENT BY 1 CACHE 1 NO CYCLE;

CREATE TABLE links (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code                varchar(32) COLLATE "C" NOT NULL,
    api_key_id          bigint        NOT NULL REFERENCES api_keys (id),
    url                 varchar(2048) NOT NULL,
    normalized_url_hash bytea         NOT NULL CHECK (octet_length(normalized_url_hash) = 32),
    custom_alias        boolean       NOT NULL,
    created_at          timestamptz   NOT NULL,
    expires_at          timestamptz,
    deleted_at          timestamptz,
    CONSTRAINT links_code_key UNIQUE (code),
    CONSTRAINT links_code_format CHECK (code ~ '^[A-Za-z0-9_-]{3,32}$')
);

-- Serves the duplicate check. It cannot be unique, because an expired link must
-- not block a new one; LinkService takes an advisory lock instead.
CREATE INDEX links_dedupe_idx ON links (api_key_id, normalized_url_hash)
    WHERE NOT custom_alias AND deleted_at IS NULL;
