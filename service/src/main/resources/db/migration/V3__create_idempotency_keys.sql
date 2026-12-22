CREATE TABLE idempotency_keys (
    api_key_id      bigint       NOT NULL REFERENCES api_keys (id),
    idempotency_key varchar(255) NOT NULL,
    request_hash    bytea        NOT NULL CHECK (octet_length(request_hash) = 32),
    response_status smallint     NOT NULL CHECK (response_status IN (200, 201)),
    response_body   text         NOT NULL,
    expires_at      timestamptz  NOT NULL,
    PRIMARY KEY (api_key_id, idempotency_key)
);

CREATE INDEX idempotency_keys_expires_at_idx ON idempotency_keys (expires_at);
