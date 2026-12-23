package com.example.shortener.links;

import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.BlockRecord.Action;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads and changes blocks and their records. {@link LinkState} decides what a block does to a link. */
@Repository
class BlockRepository {

    /**
     * What can be blocked.
     *
     * @param table the table whose blocked_at holds the block
     * @param identifier the column that operators name the target by
     * @param recordColumn the column of block_records that refers to the target
     */
    enum Target {
        LINK("links", "code", "link_id"),
        KEY("api_keys", "name", "api_key_id");

        private final String table;
        private final String identifier;
        private final String recordColumn;

        Target(String table, String identifier, String recordColumn) {
            this.table = table;
            this.identifier = identifier;
            this.recordColumn = recordColumn;
        }
    }

    record LockedTarget(long id, boolean blocked) {
    }

    private record LinkRow(long id, String code, String keyName, LinkState state, boolean linkBlocked,
            boolean keyBlocked) {
    }

    private record KeyRow(long id, String name, boolean blocked) {
    }

    /**
     * Restarts the idle period, except for links that had already idled out when they were blocked. It
     * uses the block times, so it must run before the block is removed. A later visit, which 1.1 can
     * store during a block, is kept.
     */
    private static final String RESTART_IDLE_PERIOD = """
            UPDATE links SET last_visited_at = GREATEST(last_visited_at, :now)
             WHERE idle_expiry_days IS NOT NULL AND deleted_at IS NULL
               AND\s""" + LinkState.NOT_IDLED_OUT_SQL;

    private final JdbcClient jdbc;
    private final Duration gracePeriod;

    BlockRepository(JdbcClient jdbc, ShortenerProperties properties) {
        this.jdbc = jdbc;
        this.gracePeriod = properties.idleExpiry().gracePeriod();
    }

    /** Makes the rest of the transaction give up on a lock instead of waiting until the connection times out. */
    void limitLockWaits(Duration limit) {
        jdbc.sql("SELECT set_config('lock_timeout', :limit, true)")
                .param("limit", limit.toMillis() + "ms")
                .query(rs -> { });
    }

    /**
     * Makes actions on one target take turns until the transaction ends. This lock does not conflict with
     * redirects, clicks, or new links of a key.
     */
    Optional<LockedTarget> lock(Target target, String identifier) {
        return jdbc.sql("SELECT id, blocked_at IS NOT NULL AS blocked FROM " + target.table
                        + " WHERE " + target.identifier + " = :identifier FOR NO KEY UPDATE")
                .param("identifier", identifier)
                .query((rs, row) -> new LockedTarget(rs.getLong("id"), rs.getBoolean("blocked")))
                .optional();
    }

    /** @param blockedAt null to remove the block */
    void setBlockedAt(Target target, long id, Instant blockedAt) {
        jdbc.sql("UPDATE " + target.table + " SET blocked_at = CAST(:blockedAt AS timestamptz) WHERE id = :id")
                .param("blockedAt", LinkRepository.utc(blockedAt))
                .param("id", id)
                .update();
    }

    void restartIdlePeriod(long linkId, Instant now) {
        jdbc.sql(RESTART_IDLE_PERIOD + " AND id = :id")
                .param("id", linkId)
                .params(LinkState.at(now, gracePeriod))
                .update();
    }

    /** Restarts the idle periods of one key's links whose ids are in a range, both ends included. */
    void restartIdlePeriods(long apiKeyId, long firstId, long lastId, Instant now) {
        jdbc.sql(RESTART_IDLE_PERIOD + " AND api_key_id = :key AND id BETWEEN :first AND :last")
                .param("key", apiKeyId)
                .param("first", firstId)
                .param("last", lastId)
                .params(LinkState.at(now, gracePeriod))
                .update();
    }

    long highestLinkId() {
        return jdbc.sql("SELECT COALESCE(max(id), 0) FROM links").query(Long.class).single();
    }

    void addRecord(Target target, long id, BlockRecord record) {
        jdbc.sql("INSERT INTO block_records (" + target.recordColumn + ", action, operator_name, reason, "
                        + "recorded_at, changed) VALUES (:id, :action, :operator, :reason, :recordedAt, :changed)")
                .param("id", id)
                .param("action", record.action().name())
                .param("operator", record.operatorName())
                .param("reason", record.reason())
                .param("recordedAt", LinkRepository.utc(record.recordedAt()))
                .param("changed", record.changed())
                .update();
    }

    Optional<LinkBlocks> findLink(String code, Instant now) {
        return jdbc.sql("SELECT id, code, blocked_at IS NOT NULL AS link_blocked, "
                        + "(SELECT k.name FROM api_keys k WHERE k.id = links.api_key_id) AS key_name, "
                        + "(SELECT k.blocked_at IS NOT NULL FROM api_keys k WHERE k.id = links.api_key_id) "
                        + "AS key_blocked, " + LinkState.SQL + " AS state FROM links WHERE code = :code")
                .param("code", code)
                .params(LinkState.at(now, gracePeriod))
                .query((rs, row) -> new LinkRow(rs.getLong("id"), rs.getString("code"), rs.getString("key_name"),
                        LinkState.valueOf(rs.getString("state")), rs.getBoolean("link_blocked"),
                        rs.getBoolean("key_blocked")))
                .optional()
                .map(link -> new LinkBlocks(link.code(), link.keyName(), link.state(), link.linkBlocked(),
                        link.keyBlocked(), records(Target.LINK, link.id())));
    }

    Optional<KeyBlocks> findKey(String name) {
        return jdbc.sql("SELECT id, name, blocked_at IS NOT NULL AS blocked FROM api_keys WHERE name = :name")
                .param("name", name)
                .query((rs, row) -> new KeyRow(rs.getLong("id"), rs.getString("name"), rs.getBoolean("blocked")))
                .optional()
                .map(key -> new KeyBlocks(key.name(), key.blocked(), records(Target.KEY, key.id())));
    }

    /** Newest first. Ordered by id, because the clocks of two instances can differ. */
    private List<BlockRecord> records(Target target, long id) {
        return jdbc.sql("SELECT action, operator_name, reason, recorded_at, changed FROM block_records WHERE "
                        + target.recordColumn + " = :id ORDER BY id DESC")
                .param("id", id)
                .query((rs, row) -> new BlockRecord(Action.valueOf(rs.getString("action")),
                        rs.getString("operator_name"), rs.getString("reason"),
                        rs.getObject("recorded_at", OffsetDateTime.class).toInstant(), rs.getBoolean("changed")))
                .list();
    }
}
