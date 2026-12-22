package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Measures latency at the required rates. Run with: mvn test -Pload */
@Tag("load")
class LoadTest extends IntegrationTest {

    private static final int LINKS = 1_000_000;
    private static final int CLICKS = 1_000_000;
    private static boolean linksAdded;

    /** Uses its own connection, because the service's query timeout is too short for this. */
    @BeforeEach
    void addData() throws SQLException {
        if (linksAdded) {
            return;
        }
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    INSERT INTO links (code, api_key_id, url, normalized_url_hash, custom_alias, created_at)
                    SELECT 'load-' || n, (SELECT id FROM api_keys WHERE name = 'alice'), 'https://example.com/' || n,
                           sha256(('load' || n)::bytea), false, now()
                    FROM generate_series(1, %d) n
                    ON CONFLICT DO NOTHING
                    """.formatted(LINKS));
            statement.execute("ANALYZE links");
            // One link with a million clicks in the last 29 days, by 300,000 visitors from 1,000 hosts and none.
            statement.execute("""
                    INSERT INTO click_events (link_id, clicked_at, referrer_host, visitor_hash)
                    SELECT (SELECT id FROM links WHERE code = 'load-1'), now() - random() * interval '29 days',
                           CASE WHEN n %% 4 > 0 THEN 'host-' || n %% 1000 || '.example' END,
                           hashint8extended(n %% 300000, 0)
                    FROM generate_series(1, %d) n
                    """.formatted(CLICKS));
            statement.execute("VACUUM ANALYZE click_events");
        }
        linksAdded = true;
    }

    @Test
    @DisplayName("NFR-20, NFR-23: 500 redirects per second with p95 of 50 ms and p99 of 100 ms, and clicks stored in 5 s")
    void redirects() throws Exception {
        IntConsumer redirect = i -> assertThat(get("/load-" + (1 + i * 7919L % LINKS)).statusCode()).isEqualTo(302);
        run(500, 2, redirect);
        List<Double> millis = run(500, 15, redirect);
        Instant end = Instant.now();
        while (clickCount() < CLICKS + 17 * 500 && Instant.now().isBefore(end.plusSeconds(5))) {
            Thread.sleep(50);
        }
        assertThat(clickCount()).isEqualTo(CLICKS + 17 * 500);
        assertThat(percentile(millis, 95)).isLessThanOrEqualTo(50);
        assertThat(percentile(millis, 99)).isLessThanOrEqualTo(100);
    }

    @Test
    @DisplayName("NFR-21: 50 creates or detail reads per second with p95 of 200 ms")
    void management() throws Exception {
        IntConsumer request = i -> {
            if (i % 2 == 0) {
                assertThat(create(ALICE, body(uniqueUrl())).statusCode()).isEqualTo(201);
            } else {
                assertThat(call("GET", "/api/v1/links/load-" + i, ALICE, null).statusCode()).isEqualTo(200);
            }
        };
        run(50, 2, request);
        assertThat(percentile(run(50, 10, request), 95)).isLessThanOrEqualTo(200);
    }

    private long clickCount() {
        return jdbc.sql("SELECT count(*) FROM click_events").query(Long.class).single();
    }

    @Test
    @DisplayName("NFR-22: statistics over one million clicks with p95 of 1 second")
    void statistics() throws Exception {
        IntConsumer request = i -> {
            HttpResponse<String> response = stats(ALICE, "load-1", "");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(json(response).get("totalClicks").intValue()).isGreaterThanOrEqualTo(CLICKS);
        };
        run(1, 2, request);
        assertThat(percentile(run(1, 20, request), 95)).isLessThanOrEqualTo(1_000);
    }

    /** Sends at a fixed rate, whether or not earlier requests have finished, and returns latencies in milliseconds. */
    private static List<Double> run(int perSecond, int seconds, IntConsumer request) throws Exception {
        List<Future<Double>> results = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            long start = System.nanoTime();
            for (int i = 0; i < perSecond * seconds; i++) {
                long due = start + i * TimeUnit.SECONDS.toNanos(1) / perSecond;
                while (System.nanoTime() < due) {
                    LockSupport.parkNanos(due - System.nanoTime());
                }
                int number = i;
                results.add(executor.submit(() -> {
                    request.accept(number);
                    return (System.nanoTime() - due) / 1e6;
                }));
            }
        }
        List<Double> millis = new ArrayList<>();
        for (Future<Double> result : results) {
            millis.add(result.get());
        }
        Collections.sort(millis);
        System.out.printf("%d requests at %d/s: p50 %.1f ms, p95 %.1f ms, p99 %.1f ms%n",
                millis.size(), perSecond, percentile(millis, 50), percentile(millis, 95), percentile(millis, 99));
        return millis;
    }

    private static double percentile(List<Double> sorted, int percent) {
        return sorted.get(Math.min(sorted.size() - 1, sorted.size() * percent / 100));
    }
}
