package com.example.shortener.analytics;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Queries over one link's clicks. click_events_stats_idx holds every column they read. */
@Repository
class StatsRepository {

    private static final String IN_PERIOD = " link_id = :link AND clicked_at >= :start AND clicked_at < :end ";

    private final JdbcClient jdbc;

    StatsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @param host null for clicks without a referrer */
    record HostClicks(String host, long clicks) {
    }

    /** Prepares the current transaction for reading many clicks: more memory, and no compilation of short queries. */
    void tuneTransaction() {
        jdbc.sql("SET LOCAL work_mem = '64MB'").update();
        jdbc.sql("SET LOCAL jit = off").update();
    }

    /**
     * One count for each day of the period, in order. Counting a range of the index per day
     * is much faster than grouping, which would have to convert the time of every click.
     */
    List<Long> clicksPerDay(long linkId, StatsPeriod period) {
        return jdbc.sql("""
                        SELECT (SELECT count(*) FROM click_events
                                WHERE link_id = :link
                                  AND clicked_at >= :start + day * interval '24 hours'
                                  AND clicked_at < :start + (day + 1) * interval '24 hours')
                        FROM generate_series(0, :lastDay) AS day
                        ORDER BY day
                        """)
                .param("link", linkId)
                .param("start", startOf(period.from()))
                .param("lastDay", (int) ChronoUnit.DAYS.between(period.from(), period.to()))
                .query(Long.class)
                .list();
    }

    /** The hosts with the most clicks, highest first, and the direct clicks if there are any. */
    List<HostClicks> clicksPerHost(long linkId, StatsPeriod period, int maxHosts) {
        return query("WITH hosts AS (SELECT referrer_host, count(*) AS clicks FROM click_events WHERE"
                + IN_PERIOD + """
                GROUP BY referrer_host)
                (SELECT referrer_host, clicks FROM hosts WHERE referrer_host IS NOT NULL
                 ORDER BY clicks DESC, referrer_host COLLATE "C" LIMIT :maxHosts)
                UNION ALL
                SELECT referrer_host, clicks FROM hosts WHERE referrer_host IS NULL
                """, linkId, period)
                .param("maxHosts", maxHosts)
                .query((row, number) -> new HostClicks(row.getString("referrer_host"), row.getLong("clicks")))
                .list();
    }

    long uniqueVisitors(long linkId, StatsPeriod period) {
        return query("SELECT count(DISTINCT visitor_hash) FROM click_events WHERE" + IN_PERIOD, linkId, period)
                .query(Long.class)
                .single();
    }

    private JdbcClient.StatementSpec query(String sql, long linkId, StatsPeriod period) {
        return jdbc.sql(sql)
                .param("link", linkId)
                .param("start", startOf(period.from()))
                .param("end", startOf(period.to().plusDays(1)));
    }

    private static OffsetDateTime startOf(LocalDate day) {
        return day.atStartOfDay().atOffset(ZoneOffset.UTC);
    }
}
