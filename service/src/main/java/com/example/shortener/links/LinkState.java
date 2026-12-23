package com.example.shortener.links;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/**
 * Whether a link is active, expired or deleted. This is the only place that decides it: every query
 * that reads links selects or compares {@link #SQL}, and all other code uses the result.
 *
 * <p>The rule is in SQL because the duplicate check filters links in the database. A second version
 * in Java could drift apart from it.
 */
public enum LinkState {
    ACTIVE, EXPIRED, DELETED;

    /** Counts hours rather than days, whose length would depend on the session's time zone. */
    private static final String IDLE_DEADLINE =
            "COALESCE(last_visited_at, created_at) + idle_expiry_days * interval '24 hours'";

    /**
     * The name of a row's state at the time that {@link #at} binds. Deleted takes precedence over
     * expired, and a link is already expired at the exact moment of its expiry. Only idle expiry has a
     * grace period. Without idle expiry its condition is null, and so never true.
     */
    static final String SQL = "(CASE WHEN deleted_at IS NOT NULL THEN 'DELETED'"
            + " WHEN expires_at <= :now THEN 'EXPIRED'"
            + " WHEN " + IDLE_DEADLINE + " <= :nowLessGrace THEN 'EXPIRED'"
            + " ELSE 'ACTIVE' END)";

    /**
     * When the link expires if it is not visited again, without the grace period. Null without idle
     * expiry. LEAST ignores a missing expires_at.
     */
    static final String IDLE_EXPIRES_AT_SQL =
            "(CASE WHEN idle_expiry_days IS NOT NULL THEN LEAST(expires_at, " + IDLE_DEADLINE + ") END)";

    /**
     * The parameters of {@link #SQL}. The database keeps microseconds and the driver rounds to them,
     * which could expire a link too early, so the rest is cut off here.
     */
    static Map<String, Object> at(Instant now, Duration gracePeriod) {
        return Map.of(
                "now", LinkRepository.utc(now.truncatedTo(ChronoUnit.MICROS)),
                "nowLessGrace", LinkRepository.utc(now.minus(gracePeriod).truncatedTo(ChronoUnit.MICROS)));
    }
}
