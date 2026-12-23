package com.example.shortener.links;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/**
 * Whether a link is active, blocked, expired or deleted. This is the only place that decides it: every query
 * that reads links selects or compares {@link #SQL} or {@link #UNBLOCKED_IS_ACTIVE_SQL}, and all other
 * code uses the result. Both only work in a statement that calls the table {@code links}.
 *
 * <p>The rule is in SQL because the duplicate check filters links in the database. A second version
 * in Java could drift apart from it.
 */
public enum LinkState {
    ACTIVE, BLOCKED, EXPIRED, DELETED;

    /** Counts hours rather than days, whose length would depend on the session's time zone. */
    private static final String IDLE_DEADLINE =
            "COALESCE(last_visited_at, created_at) + idle_expiry_days * interval '24 hours'";

    /** When the owning key was blocked. A subquery and not a join, so that it also works in RETURNING. */
    private static final String KEY_BLOCKED_AT =
            "(SELECT k.blocked_at FROM api_keys k WHERE k.id = links.api_key_id)";

    /**
     * The name of a row's state at the time that {@link #at} binds. Deleted takes precedence over
     * blocked, and blocked over expired. A block is not compared with the time, so that a clock that is
     * behind cannot delay it. A link is already expired at the exact moment of its expiry. Only idle expiry has a
     * grace period. Without idle expiry its condition is null, and so never true.
     */
    static final String SQL = "(CASE WHEN deleted_at IS NOT NULL THEN 'DELETED'"
            + " WHEN blocked_at IS NOT NULL OR " + KEY_BLOCKED_AT + " IS NOT NULL THEN 'BLOCKED'"
            + " WHEN expires_at <= :now THEN 'EXPIRED'"
            + " WHEN " + IDLE_DEADLINE + " <= :nowLessGrace THEN 'EXPIRED'"
            + " ELSE 'ACTIVE' END)";

    /**
     * Whether a link had not yet expired through lack of use when the first of its current blocks
     * began, or now if it has none. True without idle expiry. LEAST ignores a missing block.
     */
    static final String NOT_IDLED_OUT_SQL = "(idle_expiry_days IS NULL OR " + IDLE_DEADLINE
            + " > LEAST(:nowLessGrace, LEAST(blocked_at, " + KEY_BLOCKED_AT + ")"
            + " - :graceMicros * interval '1 microsecond'))";

    /** Whether a link is active, or would be without its blocks. Time spent blocked does not idle it out. */
    static final String UNBLOCKED_IS_ACTIVE_SQL = "(deleted_at IS NULL"
            + " AND (expires_at IS NULL OR expires_at > :now) AND " + NOT_IDLED_OUT_SQL + ")";

    /**
     * When the link expires if it is not visited again, without the grace period. Null without idle
     * expiry. LEAST ignores a missing expires_at.
     */
    static final String IDLE_EXPIRES_AT_SQL =
            "(CASE WHEN idle_expiry_days IS NOT NULL THEN LEAST(expires_at, " + IDLE_DEADLINE + ") END)";

    /**
     * The parameters of the expressions. The database keeps microseconds and the driver rounds to them,
     * which could expire a link too early, so the rest is cut off here.
     */
    static Map<String, Object> at(Instant now, Duration gracePeriod) {
        return Map.of(
                "now", LinkRepository.utc(now.truncatedTo(ChronoUnit.MICROS)),
                "nowLessGrace", LinkRepository.utc(now.minus(gracePeriod).truncatedTo(ChronoUnit.MICROS)),
                "graceMicros", ChronoUnit.MICROS.between(Instant.EPOCH, Instant.EPOCH.plus(gracePeriod)));
    }
}
