package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** Redirects over many keys, also while a very large key is unblocked. Run with: mvn test -Pload */
@Tag("load")
@TestPropertySource(properties = {
    "shortener.operator.keys=alex:" + OperatorTest.ALEX,
    // The time depends on the machine and can come close to the default of 60 seconds, so it is only reported.
    "shortener.operator.unblock-timeout=300s"})
class BlockLoadTest extends IntegrationTest {

    private static final int KEYS = 5_000;
    private static final int LINKS = 200_000;
    private static final int IDLE_LINKS = 1_000_000;

    @Test
    @DisplayName("SR-13, M-99, RK-9, RK-14: NFR-20's targets hold over 5,000 keys, and while a key with 1,000,000 idle links is unblocked")
    void redirectsAndLargeUnblock() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    INSERT INTO api_keys (name, key_hash, created_at)
                    SELECT 'many-' || n, sha256(('many-' || n)::bytea), now() FROM generate_series(0, %d) n"""
                    .formatted(KEYS));
            statement.execute("""
                    INSERT INTO links (code, api_key_id, url, normalized_url_hash, custom_alias, created_at)
                    SELECT 'many-' || n, k.id, 'https://example.com/' || n, sha256(n::text::bytea), false, now()
                      FROM generate_series(1, %d) n JOIN api_keys k ON k.name = 'many-' || (n %% %d + 1)"""
                    .formatted(LINKS, KEYS));
            statement.execute("""
                    INSERT INTO links (code, api_key_id, url, normalized_url_hash, custom_alias, created_at,
                                       idle_expiry_days)
                    SELECT 'idle-' || n, k.id, 'https://example.com/' || n, sha256(n::text::bytea), false, now(), 30
                      FROM generate_series(1, %d) n JOIN api_keys k ON k.name = 'many-0'""".formatted(IDLE_LINKS));
            statement.execute("VACUUM ANALYZE links, api_keys");
        }
        report("over many keys, first 2 s", redirects(2));
        assertTargets("over many keys", redirects(10));

        String body = "{\"name\": \"many-0\", \"reason\": \"load test\"}";
        long start = System.nanoTime();
        assertThat(operate("block", body).statusCode()).isEqualTo(200);
        System.out.printf("Block of a key with %d links: %d ms%n", IDLE_LINKS, millisSince(start));
        assertThat(get("/idle-1").statusCode()).isEqualTo(410);

        long unblockStart = System.nanoTime();
        CompletableFuture<Long> unblock = CompletableFuture.supplyAsync(() -> {
            assertThat(operate("unblock", body).statusCode()).isEqualTo(200);
            return millisSince(unblockStart);
        });
        // Until it ends, because its later part could disturb redirects more than its beginning.
        int part = 1;
        do {
            assertTargets("during the unblock, part " + part++, redirects(10));
        } while (!unblock.isDone());
        long millis = unblock.get(320, TimeUnit.SECONDS);
        System.out.printf("Unblock of a key with %d idle links: %d ms%n", IDLE_LINKS, millis);
        // Its own connection, because the service's query timeout can be too short for this.
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                ResultSet restarted = connection.createStatement().executeQuery(
                        "SELECT count(*) FROM links WHERE code LIKE 'idle-%' AND last_visited_at IS NOT NULL")) {
            restarted.next();
            assertThat(restarted.getInt(1)).isEqualTo(IDLE_LINKS);
        }
        assertThat(get("/idle-1").statusCode()).isEqualTo(302);
    }

    private HttpResponse<String> operate(String verb, String body) {
        // Waits longer than the service's own limit, so that the service decides how this ends.
        return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/operator/keys/" + verb))
                .timeout(Duration.ofSeconds(310))
                .header("X-Operator-Key", OperatorTest.ALEX).header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(body)).build());
    }

    private static long millisSince(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    /** Sends 500 redirects per second, whether or not earlier ones have finished. Returns sorted milliseconds. */
    private List<Double> redirects(int seconds) throws Exception {
        List<Future<Double>> results = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            long start = System.nanoTime();
            for (int i = 0; i < 500 * seconds; i++) {
                long due = start + i * TimeUnit.SECONDS.toNanos(1) / 500;
                while (System.nanoTime() < due) {
                    LockSupport.parkNanos(due - System.nanoTime());
                }
                String code = "many-" + (1 + i * 7919L % LINKS);
                results.add(executor.submit(() -> {
                    assertThat(get("/" + code).statusCode()).isEqualTo(302);
                    return (System.nanoTime() - due) / 1e6;
                }));
            }
        }
        List<Double> millis = new ArrayList<>();
        for (Future<Double> result : results) {
            millis.add(result.get());
        }
        millis.sort(null);
        return millis;
    }

    private static double percentile(List<Double> millis, int percent) {
        return millis.get(millis.size() * percent / 100);
    }

    private static void report(String when, List<Double> millis) {
        System.out.printf("Redirects %s: p95 %.1f ms, p99 %.1f ms%n", when, percentile(millis, 95), percentile(millis, 99));
    }

    private static void assertTargets(String when, List<Double> millis) {
        report(when, millis);
        assertThat(percentile(millis, 95)).isLessThanOrEqualTo(50);
        assertThat(percentile(millis, 99)).isLessThanOrEqualTo(100);
    }
}
