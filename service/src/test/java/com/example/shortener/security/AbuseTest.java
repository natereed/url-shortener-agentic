package com.example.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Floods a service that has small limits: 4 redirects a minute for each client, 5 remembered
 * clients and 5 queued clicks. The tests send from a trusted proxy, to act as many clients.
 */
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
    "shortener.trusted-proxies=127.0.0.0/8,::1",
    "shortener.rate-limit.redirect-per-minute=4",
    "shortener.rate-limit.max-client-buckets=5",
    "shortener.clicks.queue-capacity=5",
    "shortener.clicks.batch-size=5",
    "shortener.clicks.flush-interval=100ms",
    "shortener.clicks.retry-delay=10ms",
    "shortener.database.pool-size=5"})
class AbuseTest extends IntegrationTest {

    private HttpResponse<String> follow(String code, String ip, String... headers) {
        String[] all = new String[headers.length + 2];
        all[0] = "X-Forwarded-For";
        all[1] = ip;
        System.arraycopy(headers, 0, all, 2, headers.length);
        return get("/" + code, all);
    }

    private double metric(String name) {
        return get("/actuator/prometheus").body().lines().filter(line -> line.startsWith(name + " "))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ')))).sum();
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @Test
    @DisplayName("FR-53, M-31, M-35: addresses in one IPv6 /64 share a limit, and IPv4-mapped addresses do not")
    void ipv6BlockSharesOneLimit() {
        String code = newLink(ALICE, uniqueUrl());
        for (int i = 1; i <= 4; i++) {
            assertThat(follow(code, "2001:db8:0:1:" + i + "::" + i).statusCode()).isEqualTo(302);
        }
        HttpResponse<String> limited = follow(code, "2001:db8:0:1:ffff::1");
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(limited.headers().firstValue("Retry-After")).isPresent();
        assertThat(follow(code, "2001:db8:0:2::1").statusCode()).isEqualTo(302);

        for (int i = 0; i < 4; i++) {
            assertThat(follow(code, "::ffff:198.51.100.1").statusCode()).isEqualTo(302);
        }
        assertThat(follow(code, "198.51.100.1").statusCode()).isEqualTo(429);
        assertThat(follow(code, "::ffff:198.51.100.2").statusCode()).isEqualTo(302);
    }

    @Test
    @DisplayName("M-36: far more clients than the limiter remembers are all served, and limits still work")
    void servesMoreClientsThanBuckets() {
        String code = newLink(ALICE, uniqueUrl());
        for (int i = 1; i <= 50; i++) {
            assertThat(follow(code, "203.0.113." + i).statusCode()).isEqualTo(302);
        }
        for (int i = 0; i < 4; i++) {
            assertThat(follow(code, "203.0.113.200").statusCode()).isEqualTo(302);
        }
        assertThat(follow(code, "203.0.113.200").statusCode()).isEqualTo(429);
    }

    @Test
    @DisplayName("FR-37, M-37: rate-limited requests add no clicks to the statistics")
    void limitedRequestsAreNotCounted() {
        String code = newLink(ALICE, uniqueUrl());
        for (int i = 1; i <= 8; i++) {
            assertThat(follow(code, "198.51.100.77").statusCode()).isEqualTo(i <= 4 ? 302 : 429);
        }
        // Clicks are written in order, so once this one is stored, any earlier one is too.
        String later = newLink(ALICE, uniqueUrl());
        follow(later, "198.51.100.78");
        awaitClicks(later, 1);
        assertThat(json(stats(ALICE, code, "")).get("totalClicks").intValue()).isEqualTo(4);
    }

    @Test
    @DisplayName("FR-39, NFR-12, M-38: with a full queue visitors still get 302, and each click is stored or counted as dropped")
    void fullQueueDropsClicks() throws Exception {
        String dropped = "shortener_clicks_dropped_total{reason=\"queue_full\"}";
        String code = newLink(ALICE, uniqueUrl());
        double before = metric(dropped);
        double lost;
        try (Connection lock = connect()) {
            lock.setAutoCommit(false);
            lock.createStatement().execute("LOCK TABLE click_events IN ACCESS EXCLUSIVE MODE");
            for (int i = 1; i <= 30; i++) {
                Instant start = Instant.now();
                assertThat(follow(code, "192.0.2." + i).statusCode()).isEqualTo(302);
                assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(1));
            }
            assertThat(metric("shortener_click_queue_depth")).isEqualTo(5);
            lost = metric(dropped) - before;
            // At most one batch of 5 is being written, and 5 clicks are queued.
            assertThat(lost).isBetween(20.0, 25.0);
            lock.rollback();
        }
        awaitClicks(code, 30 - (long) lost);
    }

    @Test
    @DisplayName("FR-40, NFR-9, NFR-10, NFR-14, M-55, M-57: personal data reaches no table, log line or metric, even when "
            + "requests are limited and inserts fail")
    void failedInsertsLeakNothing(CapturedOutput output) throws Exception {
        String failed = "shortener_clicks_dropped_total{reason=\"insert_failed\"}";
        String code = newLink(ALICE, uniqueUrl());
        String ip = "198.51.100.231";
        String[] headers = {"User-Agent", "agent-hush", "Referer", "https://leak-test.example/hush?q=hush"};
        double before = metric(failed);
        try (Connection admin = connect()) {
            // PostgreSQL's message for this error quotes the whole row.
            admin.createStatement().execute("ALTER TABLE click_events ADD CONSTRAINT reject_test "
                    + "CHECK (referrer_host <> 'leak-test.example') NOT VALID");
            try {
                assertThat(follow(code, ip, headers).statusCode()).isEqualTo(302);
                Instant deadline = Instant.now().plusSeconds(10);
                while (metric(failed) == before && Instant.now().isBefore(deadline)) {
                    Thread.sleep(50);
                }
                assertThat(metric(failed)).isEqualTo(before + 1);
            } finally {
                admin.createStatement().execute("ALTER TABLE click_events DROP CONSTRAINT reject_test");
            }
        }
        for (int i = 2; i <= 6; i++) {
            assertThat(follow(code, ip, headers).statusCode()).isEqualTo(i <= 4 ? 302 : 429);
        }
        awaitClicks(code, 3);

        assertThat(output.getAll()).contains("Dropped 1 clicks").doesNotContain(ip, "hush", "leak-test.example");
        assertThat(get("/actuator/prometheus").body()).doesNotContain(ip, "hush", "leak-test", code + "\"", ALICE);
        for (String table : jdbc.sql("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")
                .query(String.class).list()) {
            for (String secret : List.of(ip, "agent-hush", "/hush", "q=hush")) {
                assertThat(jdbc.sql("SELECT count(*) FROM \"" + table + "\" t WHERE strpos(t::text, :secret) > 0")
                        .param("secret", secret).query(Long.class).single()).as(table + " " + secret).isZero();
            }
        }
    }
}
