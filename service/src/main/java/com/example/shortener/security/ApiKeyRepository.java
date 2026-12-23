package com.example.shortener.security;

import com.example.shortener.links.Hashes;
import com.example.shortener.links.Owner;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ApiKeyRepository {

    private static final long PROVISIONING_LOCK = 0x5348_4f52_544b_4559L;

    private final JdbcClient jdbc;

    ApiKeyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Owner> findActive(byte[] keyHash) {
        return jdbc.sql("SELECT id, name FROM api_keys WHERE key_hash = :hash AND revoked_at IS NULL")
                .param("hash", keyHash)
                .query((rs, row) -> new Owner(rs.getLong("id"), rs.getString("name")))
                .optional();
    }

    /** Whether a key is stored under any name, revoked ones included. */
    boolean exists(byte[] keyHash) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM api_keys WHERE key_hash = :hash)")
                .param("hash", keyHash)
                .query(Boolean.class)
                .single();
    }

    /** Lets one instance at a time provision keys, until the transaction ends. */
    void lockProvisioning() {
        jdbc.sql("SELECT pg_advisory_xact_lock(:id)").param("id", PROVISIONING_LOCK).query(rs -> { });
    }

    int revokeAllExcept(Collection<String> names, Instant now) {
        return jdbc.sql("UPDATE api_keys SET revoked_at = :now WHERE revoked_at IS NULL AND name NOT IN (:names)")
                .param("now", now.atOffset(ZoneOffset.UTC))
                .param("names", names)
                .update();
    }

    /** Frees a key held under another name, so that keys can be moved or swapped between names. */
    void releaseFromOtherNames(String name, byte[] keyHash) {
        jdbc.sql("UPDATE api_keys SET key_hash = :unusable WHERE key_hash = :hash AND name <> :name")
                .param("unusable", Hashes.sha256(UUID.randomUUID().toString()))
                .param("hash", keyHash)
                .param("name", name)
                .update();
    }

    void save(String name, byte[] keyHash, Instant now) {
        jdbc.sql("""
                        INSERT INTO api_keys (name, key_hash, created_at) VALUES (:name, :hash, :now)
                        ON CONFLICT (name) DO UPDATE SET key_hash = EXCLUDED.key_hash, revoked_at = NULL
                        """)
                .param("name", name)
                .param("hash", keyHash)
                .param("now", now.atOffset(ZoneOffset.UTC))
                .update();
    }
}
