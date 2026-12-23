package com.example.shortener.links;

import com.example.shortener.config.ShortenerProperties;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class LinkRepository {

    private static final String COLUMNS =
            "id, code, url, created_at, expires_at, idle_expiry_days, "
                    + LinkState.IDLE_EXPIRES_AT_SQL + " AS idle_expires_at, " + LinkState.SQL + " AS state";

    /**
     * Also finds a link that is only inactive because it is blocked, so that repeating a create does not
     * get round the block.
     *
     * <p>The hash leaves out the fragment, in version 1.0's rows too, so the fragment is read from the URL.
     * Its expression must stay the same as in links_dedupe_fragment_idx, or the index is not used.
     * For the same reason the index's own condition is repeated; LinkState alone decides what is active.
     */
    static final String FIND_ACTIVE_DUPLICATE = "SELECT " + COLUMNS + """
             FROM links
            WHERE api_key_id = :owner AND normalized_url_hash = :hash
              AND (CASE WHEN strpos(url, '#') > 0 THEN substr(url, strpos(url, '#')) ELSE '' END)
                  COLLATE "C" = :fragment
              AND NOT custom_alias AND deleted_at IS NULL
              AND\s""" + LinkState.UNBLOCKED_IS_ACTIVE_SQL + """

            ORDER BY id LIMIT 1
            """;

    private final JdbcClient jdbc;
    private final Duration gracePeriod;

    LinkRepository(JdbcClient jdbc, ShortenerProperties properties) {
        this.jdbc = jdbc;
        this.gracePeriod = properties.idleExpiry().gracePeriod();
    }

    Optional<Link> findByCode(String code, Instant now) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM links WHERE code = :code")
                .param("code", code)
                .params(LinkState.at(now, gracePeriod))
                .query(LinkRepository::map)
                .optional();
    }

    Optional<Link> findOwned(long ownerId, String code, Instant now) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM links WHERE code = :code AND api_key_id = :owner")
                .param("code", code)
                .param("owner", ownerId)
                .params(LinkState.at(now, gracePeriod))
                .query(LinkRepository::map)
                .optional();
    }

    Optional<Link> findActiveDuplicate(long ownerId, byte[] normalizedUrlHash, String fragment, Instant now) {
        return jdbc.sql(FIND_ACTIVE_DUPLICATE)
                .param("owner", ownerId)
                .param("hash", normalizedUrlHash)
                .param("fragment", fragment)
                .params(LinkState.at(now, gracePeriod))
                .query(LinkRepository::map)
                .optional();
    }

    /** Inserts a link, or returns empty if its code is already taken. */
    Optional<Link> insert(long ownerId, String code, boolean customAlias, String url,
            byte[] normalizedUrlHash, Instant now, Instant expiresAt, Integer idleExpiryDays) {
        return jdbc.sql("""
                        INSERT INTO links
                            (code, api_key_id, url, normalized_url_hash, custom_alias, created_at, expires_at,
                             idle_expiry_days)
                        VALUES (:code, :owner, :url, :hash, :alias, :now, CAST(:expires AS timestamptz),
                                CAST(:idleDays AS smallint))
                        ON CONFLICT (code) DO NOTHING
                        RETURNING\s""" + COLUMNS)
                .param("code", code)
                .param("owner", ownerId)
                .param("url", url)
                .param("hash", normalizedUrlHash)
                .param("alias", customAlias)
                .params(LinkState.at(now, gracePeriod))
                .param("expires", utc(expiresAt))
                .param("idleDays", idleExpiryDays)
                .query(LinkRepository::map)
                .optional();
    }

    /** Marks a link as deleted, keeping an earlier deletion time. Returns false if the owner has no such link. */
    boolean softDelete(long ownerId, String code, Instant now) {
        return jdbc.sql("""
                        UPDATE links SET deleted_at = COALESCE(deleted_at, :now)
                        WHERE code = :code AND api_key_id = :owner
                        """)
                .param("now", utc(now))
                .param("code", code)
                .param("owner", ownerId)
                .update() == 1;
    }

    /**
     * Serializes duplicate checks for one owner and URL until the transaction ends. The fragment
     * is left out, so that version 1.0 instances take the same lock.
     */
    void lockDuplicates(long ownerId, byte[] normalizedUrlHash) {
        long id = Hashes.lockId("duplicate", Long.toString(ownerId),
                HexFormat.of().formatHex(normalizedUrlHash));
        jdbc.sql("SELECT pg_advisory_xact_lock(:id)").param("id", id).query(rs -> { });
    }

    static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Link map(ResultSet rs, int row) throws SQLException {
        return new Link(rs.getLong("id"), rs.getString("code"), rs.getString("url"),
                instant(rs, "created_at"), instant(rs, "expires_at"),
                rs.getObject("idle_expiry_days", Integer.class), instant(rs, "idle_expires_at"),
                LinkState.valueOf(rs.getString("state")));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
