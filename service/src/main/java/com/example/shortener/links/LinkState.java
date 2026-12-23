package com.example.shortener.links;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;

/**
 * Whether a link is active, expired or deleted. This is the only place that decides it: every query
 * that reads links selects or compares {@link #SQL}, and all other code uses the result.
 *
 * <p>The rule is in SQL because the duplicate check filters links in the database. A second version
 * in Java could drift apart from it.
 */
public enum LinkState {
    ACTIVE, EXPIRED, DELETED;

    /**
     * The name of a row's state at the time {@code :now}, which must be bound to {@link #at}. Deleted
     * takes precedence over expired, and a link is already expired at the exact moment of its expiry.
     */
    static final String SQL = """
            (CASE WHEN deleted_at IS NOT NULL THEN 'DELETED'
                  WHEN expires_at <= :now THEN 'EXPIRED'
                  ELSE 'ACTIVE' END)""";

    /**
     * The value of {@code :now}. The database keeps microseconds and the driver rounds to them, which
     * could expire a link too early, so the rest is cut off here.
     */
    static OffsetDateTime at(Instant now) {
        return LinkRepository.utc(now.truncatedTo(ChronoUnit.MICROS));
    }
}
