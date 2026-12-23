package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.utility.MountableFile;

/** Starts the service on a database that version 1.0.0 created and filled. */
class ReleasedDatabaseUpgradeTest extends IntegrationTest {

    private static final String DATABASE = "released";
    private static final String DUMP = "/tmp/database-1.0.0.sql";

    // Limited to the released rows, because the tests add others.
    private static final String LINKS = """
            SELECT id, code, api_key_id, url, normalized_url_hash, custom_alias, created_at, expires_at, deleted_at
            FROM links WHERE id <= 9 ORDER BY id""";
    private static final String CLICKS = "SELECT * FROM click_events WHERE id <= 5 ORDER BY id";

    private static List<Map<String, Object>> linksBefore;
    private static List<Map<String, Object>> clicksBefore;

    @DynamicPropertySource
    static void releasedDatabase(DynamicPropertyRegistry registry) throws Exception {
        POSTGRES.copyFileToContainer(MountableFile.forClasspathResource("released/database-1.0.0.sql"), DUMP);
        run("createdb", "-U", POSTGRES.getUsername(), DATABASE);
        run("psql", "-q", "-v", "ON_ERROR_STOP=1", "-U", POSTGRES.getUsername(), "-d", DATABASE, "-f", DUMP);

        String url = "jdbc:postgresql://%s:%d/%s".formatted(
                POSTGRES.getHost(), POSTGRES.getMappedPort(5432), DATABASE);
        JdbcClient released = JdbcClient.create(
                new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
        linksBefore = released.sql(LINKS).query().listOfRows();
        clicksBefore = released.sql(CLICKS).query().listOfRows();
        registry.add("test.proxied-database-url", () -> url);
    }

    private static void run(String... command) throws Exception {
        ExecResult result = POSTGRES.execInContainer(command);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }

    @Test
    @DisplayName("CR-5, CR-10, CR-37, CR-45: the upgrade changes no link or click, and links work as before")
    void keepsExistingData() {
        assertThat(linksBefore).hasSize(9);
        assertThat(clicksBefore).hasSize(5);
        assertThat(jdbc.sql(LINKS).query().listOfRows()).usingRecursiveComparison().isEqualTo(linksBefore);
        assertThat(jdbc.sql(CLICKS).query().listOfRows()).usingRecursiveComparison().isEqualTo(clicksBefore);
        assertThat(jdbc.sql("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank")
                .query(String.class).list()).startsWith("1", "2", "3", "4", "5", "6");
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM links
                        WHERE id <= 9 AND idle_expiry_days IS NULL AND last_visited_at IS NULL""")
                .query(Long.class).single()).as("links without idle expiry").isEqualTo(9);

        assertThat(get("/1000").headers().firstValue("Location")).contains("https://docs.example/guide#install");
        assertThat(get("/released-alias").headers().firstValue("Location")).contains("https://docs.example/aliased#a");
        assertThat(get("/1004").statusCode()).as("expired").isEqualTo(410);
        assertThat(get("/1005").statusCode()).as("deleted").isEqualTo(410);
    }

    @ParameterizedTest
    @CsvSource(delimiter = ' ', value = {
        "https://docs.example/guide#install 1000",
        "https://docs.example/plain 1001",
        "https://docs.example/Mixed?Q=a%2Fb#Part%2F1 1002",
        "https://docs.example/empty# 1003",
        "https://docs.example/later#a 1006"})
    @DisplayName("CR-2, CR-4, CR-45: the same URL, fragment included, returns the link that 1.0 created")
    void findsReleasedLink(String url, String code) {
        HttpResponse<String> response = create(ALICE, body(url));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json(response).get("code").stringValue()).isEqualTo(code);
    }

    @ParameterizedTest
    @CsvSource({
        "https://docs.example/guide#troubleshooting",
        "https://docs.example/guide",
        "https://docs.example/plain#a",
        "https://docs.example/Mixed?Q=a%2Fb#Part%2f1",
        "https://docs.example/Mixed?Q=a%2Fb#part%2F1",
        "https://docs.example/empty",
        // These match a link of 1.0 that is expired, deleted or has an alias.
        "https://docs.example/expired#a",
        "https://docs.example/deleted#a",
        "https://docs.example/aliased#a"})
    @DisplayName("CR-1, CR-3, CR-4, CR-45: another fragment, or no active link, creates a link beside 1.0's")
    void createsBesideReleasedLink(String url) {
        String code = newLink(ALICE, url);
        assertThat(get("/" + code).headers().firstValue("Location")).contains(url);
        assertThat(json(create(ALICE, body(url))).get("code").stringValue()).isEqualTo(code);
    }

    @Test
    @DisplayName("CR-40, CR-45: links that 1.0 creates after the upgrade follow the same rules")
    void handlesLinksThatReleasedInstancesStillCreate() {
        // The statement and the fragment-free hash of version 1.0.0.
        jdbc.sql("""
                        INSERT INTO links
                            (code, api_key_id, url, normalized_url_hash, custom_alias, created_at, expires_at)
                        SELECT 'rolling', id, 'https://docs.example/rolling#a',
                               sha256('https://docs.example/rolling'), false, now(), CAST(NULL AS timestamptz)
                          FROM api_keys WHERE name = 'alice'
                        ON CONFLICT (code) DO NOTHING
                        """).update();

        HttpResponse<String> same = create(ALICE, body("https://docs.example/rolling#a"));
        assertThat(same.statusCode()).isEqualTo(200);
        assertThat(json(same).get("code").stringValue()).isEqualTo("rolling");
        assertThat(newLink(ALICE, "https://docs.example/rolling#b")).isNotEqualTo("rolling");
        assertThat(newLink(ALICE, "https://docs.example/rolling")).isNotEqualTo("rolling");
    }

    @Test
    @DisplayName("CR-12, CR-45, R-10: a retry of a create that 1.0 completed still replays its response")
    void replaysReleasedResponse() {
        HttpResponse<String> replay = create(ALICE, "{\"url\":\"https://docs.example/guide#troubleshooting\"}",
                "Idempotency-Key", "mixed-up");
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.body()).isEqualTo(jdbc.sql(
                "SELECT response_body FROM idempotency_keys WHERE idempotency_key = 'mixed-up'")
                .query(String.class).single());
        assertThat(json(replay).get("code").stringValue()).isEqualTo("1000");

        // 1.0 ignored idleExpiryDays and did not record it, so it cannot count as a different body.
        HttpResponse<String> ignoredField = create(ALICE,
                "{\"url\":\"https://docs.example/guide#troubleshooting\",\"idleExpiryDays\":\"x\"}",
                "Idempotency-Key", "mixed-up");
        assertThat(ignoredField.statusCode()).isEqualTo(200);
        assertThat(ignoredField.body()).isEqualTo(replay.body());
    }

    @Test
    @DisplayName("CR-12, CR-45, R-10: the upgrade keeps 1.0's idempotency record, and another URL with its key is still a 422")
    void rejectsDifferentBodyForReleasedKey() {
        long links = linkCount();
        HttpResponse<String> reused = create(ALICE, "{\"url\":\"https://docs.example/guide#install\"}",
                "Idempotency-Key", "mixed-up");
        assertThat(reused.statusCode()).isEqualTo(422);
        assertThat(problem(reused)).isEqualTo("idempotency-key-reused");
        assertThat(linkCount()).isEqualTo(links);
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM idempotency_keys
                        WHERE idempotency_key = 'mixed-up' AND response_status = 200
                          AND idle_expiry_days IS NULL AND idle_expiry_days_valid_for IS NULL""")
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    @DisplayName("CR-5, CR-45: statistics still count the clicks that 1.0 recorded")
    void countsReleasedClicks() {
        // No test follows this link, so its one released click is all there is.
        HttpResponse<String> stats = stats(ALICE, "1001", "?from=2026-12-23&to=2026-12-23");
        assertThat(stats.statusCode()).isEqualTo(200);
        assertThat(json(stats).get("totalClicks").intValue()).isEqualTo(1);
        assertThat(json(stats).get("topReferrers").toString()).contains("news.example");
    }

    @Test
    @DisplayName("CR-12, CR-39, R-10: a create completed by a 1.0 instance replays, also if its key had expired on 1.1")
    void replaysAfterReleasedInstanceReusedExpiredKey() {
        String key = "reused-after-expiry";
        assertThat(create(ALICE, "{\"url\":\"https://docs.example/first\",\"idleExpiryDays\":30}",
                "Idempotency-Key", key).statusCode()).isEqualTo(201);
        // As if it had been stored a retention period ago.
        assertThat(jdbc.sql("""
                        UPDATE idempotency_keys
                        SET expires_at = now() - interval '1 second',
                            idle_expiry_days_valid_for = now() - interval '1 second'
                        WHERE idempotency_key = :key AND idle_expiry_days = 30 AND idle_expiry_days_valid_for = expires_at
                        """).param("key", key).update()).isEqualTo(1);
        // The statement of version 1.0.0, for a create of https://docs.example/guide#troubleshooting without idle expiry.
        jdbc.sql("""
                        INSERT INTO idempotency_keys
                            (api_key_id, idempotency_key, request_hash, response_status, response_body, expires_at)
                        SELECT api_key_id, :key, request_hash, response_status, response_body, expires_at
                          FROM idempotency_keys WHERE idempotency_key = 'mixed-up'
                        ON CONFLICT (api_key_id, idempotency_key) DO UPDATE SET
                            request_hash = EXCLUDED.request_hash,
                            response_status = EXCLUDED.response_status,
                            response_body = EXCLUDED.response_body,
                            expires_at = EXCLUDED.expires_at
                        """).param("key", key).update();

        HttpResponse<String> retry = create(ALICE, "{\"url\":\"https://docs.example/guide#troubleshooting\"}",
                "Idempotency-Key", key);
        assertThat(retry.statusCode()).isEqualTo(200);
        assertThat(json(retry).get("code").stringValue()).isEqualTo("1000");
    }
}
