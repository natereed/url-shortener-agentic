package com.example.shortener.links;

import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class IdempotencyRepository {

    /**
     * @param idleExpiryDays the submitted value, or 0 for none; null if version 1.0, which ignored it,
     *     stored the response
     */
    record StoredResponse(byte[] requestHash, Integer idleExpiryDays, int status, String body) {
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
                        SELECT request_hash,
                               CASE WHEN idle_expiry_days_valid_for = expires_at THEN idle_expiry_days END,
                               response_status, response_body
                        FROM idempotency_keys
                        WHERE api_key_id = :owner AND idempotency_key = :key AND expires_at > :now
                        """)
                .param("owner", ownerId)
                .param("key", key)
                .param("now", LinkRepository.utc(now))
                .query((rs, row) -> new StoredResponse(
                        rs.getBytes(1), rs.getObject(2, Integer.class), rs.getInt(3), rs.getString(4)))
                .optional();
    }

    /**
     * Stores a response, replacing an expired record for the same key. Version 1.0 does the same without
     * touching the idle expiry columns, so {@link #find} ignores a value that belongs to an earlier record.
     */
    void save(long ownerId, String key, StoredResponse response, Instant expiresAt) {
        jdbc.sql("""
                        INSERT INTO idempotency_keys
                            (api_key_id, idempotency_key, request_hash, idle_expiry_days, idle_expiry_days_valid_for,
                             response_status, response_body, expires_at)
                        VALUES (:owner, :key, :hash, :idleDays, :expires, :status, :body, :expires)
                        ON CONFLICT (api_key_id, idempotency_key) DO UPDATE SET
                            request_hash = EXCLUDED.request_hash,
                            idle_expiry_days = EXCLUDED.idle_expiry_days,
                            idle_expiry_days_valid_for = EXCLUDED.idle_expiry_days_valid_for,
                            response_status = EXCLUDED.response_status,
                            response_body = EXCLUDED.response_body,
                            expires_at = EXCLUDED.expires_at
                        """)
                .param("owner", ownerId)
                .param("key", key)
                .param("hash", response.requestHash())
                .param("idleDays", response.idleExpiryDays())
                .param("status", response.status())
                .param("body", response.body())
                .param("expires", LinkRepository.utc(expiresAt))
                .update();
    }

    /**
     * Deletes at most {@code limit} records that expired by {@code now}, and returns how many.
     * Skips records that a create is replacing, because waiting for it could use up the query timeout.
     */
    int deleteExpired(Instant now, int limit) {
        return jdbc.sql("""
                        WITH batch AS (
                            SELECT ctid FROM idempotency_keys
                            WHERE expires_at <= :now
                            ORDER BY expires_at
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED
                        )
                        DELETE FROM idempotency_keys USING batch WHERE idempotency_keys.ctid = batch.ctid
                        """)
                .param("now", LinkRepository.utc(now))
                .param("limit", limit)
                .update();
    }
}
