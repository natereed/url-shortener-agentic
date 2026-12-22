package com.example.shortener.links;

import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class IdempotencyRepository {

    record StoredResponse(byte[] requestHash, int status, String body) {
    }

    private final JdbcClient jdbc;

    IdempotencyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Claims the key until the transaction ends. Returns false, without waiting, if another request holds it. */
    boolean tryLock(long ownerId, String key) {
        return jdbc.sql("SELECT pg_try_advisory_xact_lock(:id)")
                .param("id", Hashes.lockId("idempotency", Long.toString(ownerId), key))
                .query(Boolean.class)
                .single();
    }

    Optional<StoredResponse> find(long ownerId, String key, Instant now) {
        return jdbc.sql("""
                        SELECT request_hash, response_status, response_body FROM idempotency_keys
                        WHERE api_key_id = :owner AND idempotency_key = :key AND expires_at > :now
                        """)
                .param("owner", ownerId)
                .param("key", key)
                .param("now", LinkRepository.utc(now))
                .query((rs, row) -> new StoredResponse(rs.getBytes(1), rs.getInt(2), rs.getString(3)))
                .optional();
    }

    /** Stores a response, replacing an expired record for the same key. */
    void save(long ownerId, String key, StoredResponse response, Instant expiresAt) {
        jdbc.sql("""
                        INSERT INTO idempotency_keys
                            (api_key_id, idempotency_key, request_hash, response_status, response_body, expires_at)
                        VALUES (:owner, :key, :hash, :status, :body, :expires)
                        ON CONFLICT (api_key_id, idempotency_key) DO UPDATE SET
                            request_hash = EXCLUDED.request_hash,
                            response_status = EXCLUDED.response_status,
                            response_body = EXCLUDED.response_body,
                            expires_at = EXCLUDED.expires_at
                        """)
                .param("owner", ownerId)
                .param("key", key)
                .param("hash", response.requestHash())
                .param("status", response.status())
                .param("body", response.body())
                .param("expires", LinkRepository.utc(expiresAt))
                .update();
    }

    int deleteExpired(Instant now) {
        return jdbc.sql("DELETE FROM idempotency_keys WHERE expires_at <= :now")
                .param("now", LinkRepository.utc(now))
                .update();
    }
}
