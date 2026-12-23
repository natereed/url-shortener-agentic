package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs whole instances, with the real clock, against databases of their own. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class UpgradeAndOperationsTest {

    /** The key in the README. */
    private static final String KEY = "local-development-only-key-0123456789";
    private static final Duration STORED_WITHIN = Duration.ofSeconds(5);

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(url(database), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static String url(String database) {
        return "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432), database);
    }

    private static Connection newDatabase(String name) throws SQLException {
        try (Connection connection = connect(POSTGRES.getDatabaseName())) {
            connection.createStatement().execute("CREATE DATABASE " + name);
        }
        return connect(name);
    }

    private static String query(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    private static ConfigurableApplicationContext start(String database, String... settings) {
        List<String> arguments = new ArrayList<>(List.of("--server.port=0",
                "--SHORTENER_PUBLIC_BASE_URL=http://localhost:8080",
                "--SHORTENER_VISITOR_HASH_SALT=salt-0123456789abcdef0123456789abcdef",
                "--SHORTENER_DB_URL=" + url(database), "--SHORTENER_DB_USERNAME=" + POSTGRES.getUsername(),
                "--SHORTENER_DB_PASSWORD=" + POSTGRES.getPassword(), "--SHORTENER_API_KEYS=dev:" + KEY));
        for (String setting : settings) {
            arguments.add("--" + setting);
        }
        return SpringApplication.run(ShortenerApplication.class, arguments.toArray(String[]::new));
    }

    private static HttpResponse<String> call(ConfigurableApplicationContext app, String path, String body,
            String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port(app) + path))
                .header("X-API-Key", KEY);
        if (headers.length > 0) {
            request.headers(headers);
        }
        if (body != null) {
            request.header("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
        }
        return HttpClient.newHttpClient().send(request.build(), BodyHandlers.ofString());
    }

    private static String port(ConfigurableApplicationContext app) {
        return app.getEnvironment().getProperty("local.server.port");
    }

    private static String idleLink(ConfigurableApplicationContext app, String url) throws Exception {
        HttpResponse<String> created = call(app, "/api/v1/links",
                "{\"url\": \"%s\", \"idleExpiryDays\": 1}".formatted(url));
        assertThat(created.statusCode()).isEqualTo(201);
        return new JsonMapper().readTree(created.body()).get("code").stringValue();
    }

    private static Instant deadline(ConfigurableApplicationContext app, String code) throws Exception {
        JsonNode details = new JsonMapper().readTree(call(app, "/api/v1/links/" + code, null).body());
        return Instant.parse(details.get("idleExpiresAt").stringValue());
    }

    private static void visit(ConfigurableApplicationContext app, String code, String... headers) throws Exception {
        assertThat(call(app, "/" + code, null, headers).statusCode()).isEqualTo(302);
    }

    private static void awaitDeadlineAfter(ConfigurableApplicationContext app, String code, Instant time)
            throws Exception {
        Instant limit = Instant.now().plus(STORED_WITHIN);
        while (!deadline(app, code).isAfter(time)) {
            assertThat(Instant.now()).as("visit shown in the details within 5 s").isBefore(limit);
            Thread.sleep(50);
        }
    }

    @Test
    @DisplayName("CR-16, CR-32, CR-33, CR-34, R-8: either instance's visits count on both within 5 s, and survive its end")
    void instancesShareVisits() throws Exception {
        try (Connection database = newDatabase("two_instances");
                ConfigurableApplicationContext first = start("two_instances", "SHORTENER_API_KEY_LIMIT=100000")) {
            String code = idleLink(first, "https://example.com/shared");
            try (ConfigurableApplicationContext second = start("two_instances", "SHORTENER_API_KEY_LIMIT=100000")) {
                for (int i = 0; i < 2; i++) {
                    ConfigurableApplicationContext visited = i == 0 ? second : first;
                    ConfigurableApplicationContext other = i == 0 ? first : second;
                    // In its grace period, so that only a visit can keep the link alive.
                    database.createStatement().execute("""
                            UPDATE links SET created_at = now() - interval '24 hours 1 minute', last_visited_at = NULL""");
                    Instant before = Instant.now();
                    visit(visited, code);
                    awaitDeadlineAfter(other, code, before.plus(Duration.ofDays(1)).minusSeconds(1));
                }
            }
            assertThat(deadline(first, code)).isAfter(Instant.now().plus(Duration.ofHours(23)));
        }
    }

    @Test
    @DisplayName("CR-32: a killed instance loses only the visits it had not stored, and a later visit restarts the period")
    void crashLosesOnlyUnstoredVisits(@TempDir Path logs) throws Exception {
        String links = "SELECT string_agg(concat_ws(' ', code, url, created_at, idle_expiry_days), ',' ORDER BY id) FROM links";
        try (Connection database = newDatabase("crash")) {
            String stored;
            String unstored;
            try (ConfigurableApplicationContext app = start("crash")) {
                stored = idleLink(app, "https://example.com/stored");
                unstored = idleLink(app, "https://example.com/unstored");
            }
            // In their grace period, so that only a visit can keep them alive for long.
            database.createStatement().execute("UPDATE links SET created_at = now() - interval '24 hours 1 minute'");
            String before = query(database, links);

            int port;
            try (ServerSocket free = new ServerSocket(0)) {
                port = free.getLocalPort();
            }
            // A process of its own, because only that can be killed.
            ProcessBuilder command = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), ShortenerApplication.class.getName());
            command.environment().putAll(Map.of("SERVER_PORT", Integer.toString(port),
                    "SHORTENER_PUBLIC_BASE_URL", "http://localhost:8080",
                    "SHORTENER_VISITOR_HASH_SALT", "salt-0123456789abcdef0123456789abcdef",
                    "SHORTENER_DB_URL", url("crash"), "SHORTENER_DB_USERNAME", POSTGRES.getUsername(),
                    "SHORTENER_DB_PASSWORD", POSTGRES.getPassword(), "SHORTENER_API_KEYS", "dev:" + KEY));
            Path log = logs.resolve("instance.log");
            Process instance = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                Instant limit = Instant.now().plusSeconds(60);
                while (!Files.readString(log).contains("Started ShortenerApplication")) {
                    assertThat(instance.isAlive() && Instant.now().isBefore(limit)).as(Files.readString(log)).isTrue();
                    Thread.sleep(100);
                }
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://localhost:" + port + "/";
                assertThat(client.send(HttpRequest.newBuilder(URI.create(base + stored)).build(),
                        BodyHandlers.discarding()).statusCode()).isEqualTo(302);
                limit = Instant.now().plus(STORED_WITHIN);
                while (query(database, "SELECT last_visited_at FROM links WHERE last_visited_at IS NOT NULL") == null) {
                    assertThat(Instant.now()).as("visit stored within 5 s").isBefore(limit);
                    Thread.sleep(50);
                }
                database.setAutoCommit(false);
                // Reading stays possible, storing does not.
                database.createStatement().execute("LOCK TABLE links IN EXCLUSIVE MODE");
                assertThat(client.send(HttpRequest.newBuilder(URI.create(base + unstored)).build(),
                        BodyHandlers.discarding()).statusCode()).isEqualTo(302);
            } finally {
                instance.destroyForcibly().waitFor();
            }
            // An abandoned statement could still finish once the lock is gone, so end its session first.
            query(database, "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity"
                    + " WHERE datname = 'crash' AND pid <> pg_backend_pid()");
            database.rollback();
            database.setAutoCommit(true);

            assertThat(query(database, links)).isEqualTo(before);
            assertThat(query(database, "SELECT string_agg(code, ',') FROM links WHERE last_visited_at IS NOT NULL"))
                    .as("only the visit that was not stored is lost").isEqualTo(stored);
            try (ConfigurableApplicationContext app = start("crash")) {
                assertThat(deadline(app, stored)).isAfter(Instant.now().plus(Duration.ofHours(23)));
                Instant visited = Instant.now();
                visit(app, unstored);
                awaitDeadlineAfter(app, unstored, visited.plus(Duration.ofDays(1)).minusSeconds(1));
            }
        }
    }

    @Test
    @DisplayName("CR-17, CR-18, CR-19: a configured grace period applies to existing links, and the default expiry limits idle links")
    void configuresGracePeriod() throws Exception {
        try (Connection database = newDatabase("grace")) {
            String code;
            try (ConfigurableApplicationContext app = start("grace")) {
                code = idleLink(app, "https://example.com/grace");
                // Two minutes past its deadline, well within the default of ten.
                database.createStatement().execute("UPDATE links SET created_at = now() - interval '24 hours 2 minutes'");
                assertThat(call(app, "/api/v1/links/" + code, null).body()).contains("\"status\":\"active\"");
            }
            try (ConfigurableApplicationContext app = start("grace", "SHORTENER_IDLE_EXPIRY_GRACE_PERIOD=1m")) {
                assertThat(call(app, "/api/v1/links/" + code, null).body()).contains("\"status\":\"expired\"");
                assertThat(call(app, "/" + code, null).statusCode()).isEqualTo(410);
            }
            try (ConfigurableApplicationContext app = start("grace", "SHORTENER_IDLE_EXPIRY_GRACE_PERIOD=30d",
                    "SHORTENER_DEFAULT_LINK_EXPIRY=12h")) {
                assertThat(call(app, "/api/v1/links/" + code, null).body()).contains("\"status\":\"active\"");
                JsonNode limited = new JsonMapper().readTree(call(app, "/api/v1/links",
                        "{\"url\": \"https://example.com/default\", \"idleExpiryDays\": 1}").body());
                assertThat(limited.get("idleExpiresAt")).isEqualTo(limited.get("expiresAt"));
                assertThat(Instant.parse(limited.get("expiresAt").stringValue()))
                        .isBefore(Instant.now().plus(Duration.ofHours(13)));
            }
        }
    }

    @Test
    @DisplayName("CR-28, CR-29: a visit counts although its click is dropped, by a full queue or a failed insert")
    void visitsOutliveClicks() throws Exception {
        try (Connection database = newDatabase("dropped_clicks");
                ConfigurableApplicationContext app = start("dropped_clicks", "SHORTENER_CLICK_QUEUE_CAPACITY=1",
                        "SHORTENER_API_KEY_LIMIT=100000",
                        "SHORTENER_CLICK_BATCH_SIZE=1", "SHORTENER_CLICK_INSERT_ATTEMPTS=1")) {
            database.setAutoCommit(false);
            database.createStatement().execute("LOCK TABLE click_events IN EXCLUSIVE MODE");
            for (int i = 0; i < 6; i++) {
                String code = idleLink(app, "https://example.com/" + i);
                Instant first = deadline(app, code);
                visit(app, code);
                awaitDeadlineAfter(app, code, first);
            }
            Thread.sleep(2_500);
            assertThat(call(app, "/actuator/prometheus", null).body())
                    .contains("shortener_clicks_written_total 0.0")
                    .containsPattern("shortener_clicks_dropped_total\\{reason=\"insert_failed\"} [1-9]")
                    .containsPattern("shortener_clicks_dropped_total\\{reason=\"queue_full\"} [1-9]");
            database.rollback();
        }
    }

    @Test
    @DisplayName("CR-31, R-9: with both stores hanging, shutdown takes one drain limit, not two")
    void drainsTogether() throws Exception {
        try (Connection database = newDatabase("hanging")) {
            ConfigurableApplicationContext app = start("hanging", "SHORTENER_CLICK_DRAIN_LIMIT=6s",
                    "SHORTENER_CLICK_INSERT_ATTEMPTS=100");
            String code = idleLink(app, "https://example.com/hanging");
            database.setAutoCommit(false);
            // Reading stays possible, storing does not.
            database.createStatement().execute("LOCK TABLE links, click_events IN EXCLUSIVE MODE");
            visit(app, code);
            long start = System.nanoTime();
            app.close();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(5_500L, 10_000L);
            database.rollback();
            assertThat(query(database, "SELECT last_visited_at FROM links")).as("both really hung").isNull();
            assertThat(query(database, "SELECT count(*) FROM click_events")).isEqualTo("0");
        }
    }

    @Test
    @DisplayName("CR-36: a visit stores only its time, and nothing about the visitor is logged")
    void storesNothingAboutVisitors(CapturedOutput output) throws Exception {
        try (Connection database = newDatabase("privacy");
                ConfigurableApplicationContext app = start("privacy")) {
            String code = idleLink(app, "https://example.com/private");
            Instant first = deadline(app, code);
            visit(app, code, "User-Agent", "agent-hush", "Referer", "https://referrer.example/path-hush");
            awaitDeadlineAfter(app, code, first);
            assertThat(query(database, """
                    SELECT string_agg(table_name || '.' || column_name, ',' ORDER BY table_name, column_name)
                    FROM information_schema.columns WHERE table_schema = 'public'
                     AND (column_name LIKE '%idle%' OR column_name LIKE '%visit%')"""))
                    .isEqualTo("click_events.visitor_hash,idempotency_keys.idle_expiry_days,"
                            + "idempotency_keys.idle_expiry_days_valid_for,links.idle_expiry_days,links.last_visited_at");
            assertThat(query(database, "SELECT string_agg(to_jsonb(l)::text, '') FROM links l"))
                    .doesNotContain("hush", "127.0.0.1", "referrer");
            assertThat(output.getAll()).doesNotContain("hush", "referrer.example");
        }
    }

    @Test
    @DisplayName("CR-20, CR-22: a link that idled out answers 410, and records neither a click nor a visit")
    void idledOutLinkRecordsNothing() throws Exception {
        try (Connection database = newDatabase("idled_out")) {
            try (ConfigurableApplicationContext app = start("idled_out")) {
                String code = idleLink(app, "https://example.com/idle");
                database.createStatement().execute("UPDATE links SET created_at = now() - interval '24 hours 10 minutes'");
                assertThat(call(app, "/" + code, null).statusCode()).isEqualTo(410);
            }
            assertThat(query(database, "SELECT last_visited_at FROM links")).isNull();
            assertThat(query(database, "SELECT count(*) FROM click_events")).isEqualTo("0");
        }
    }

    @Test
    @DisplayName("CR-39, R-13: Flyway with only the migrations of 1.0 accepts the upgraded database")
    void releasedMigrationsAcceptUpgrade(@TempDir Path released) throws Exception {
        newDatabase("rollback").close();
        start("rollback").close();
        for (String file : List.of("V1__create_api_keys.sql", "V2__create_links.sql",
                "V3__create_idempotency_keys.sql", "V4__create_click_events.sql")) {
            Files.copy(Path.of("src/main/resources/db/migration", file), released.resolve(file));
        }
        assertThat(Flyway.configure().dataSource(url("rollback"), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("filesystem:" + released).load().migrate().migrationsExecuted).isZero();
    }

    @Test
    @DisplayName("CR-49: the README's example requests give the results it states, and it explains the new features")
    void readmeExamplesWork() throws Exception {
        String readme = Files.readString(Path.of("README.md"));
        assertThat(readme).contains("The fragment counts", "idleExpiryDays", "SHORTENER_IDLE_EXPIRY_GRACE_PERIOD",
                "grace period", "malformed-request");
        String examples = Pattern.compile("```sh\\n(KEY=.*?)```", Pattern.DOTALL).matcher(readme).results()
                .findFirst().orElseThrow().group(1);
        newDatabase("readme").close();
        try (ConfigurableApplicationContext app = start("readme")) {
            Process shell = new ProcessBuilder("bash", "-c",
                    examples.replace("localhost:8080", "localhost:" + port(app))).start();
            String output = new String(shell.getInputStream().readAllBytes());
            assertThat(shell.waitFor()).isZero();
            assertThat(Pattern.compile("HTTP/1.1 (\\d+)").matcher(output).results()
                    .map(match -> match.group(1)))
                    .containsExactly("201", "201", "201", "302", "200", "200", "200", "204", "410");
            assertThat(output).contains("\"code\":\"1000\"", "\"idleExpiryDays\":30");
        }
    }

    @Test
    @Tag("load")
    @DisplayName("CR-37, CR-38, R-1: one million links and clicks of 1.0 are upgraded with default settings")
    void upgradesLargeDatabase() throws Exception {
        try (Connection database = newDatabase("large"); Statement statement = database.createStatement()) {
            Flyway.configure().dataSource(url("large"), POSTGRES.getUsername(), POSTGRES.getPassword())
                    .target("4").load().migrate();
            statement.execute("INSERT INTO api_keys (name, key_hash, created_at) VALUES ('dev', sha256('%s'), now())".formatted(KEY));
            statement.execute("""
                    INSERT INTO links (code, api_key_id, url, normalized_url_hash, custom_alias, created_at)
                    SELECT 'load-' || n, 1, 'https://example.com/articles/' || n || '#section-' || md5(n::text),
                           sha256(('https://example.com/articles/' || n)::bytea), false, now()
                    FROM generate_series(1, 1000000) n""");
            statement.execute("""
                    INSERT INTO click_events (link_id, clicked_at, referrer_host, visitor_hash)
                    SELECT n, now(), 'news.example', n FROM generate_series(1, 1000000) n""");
            statement.execute("""
                    INSERT INTO idempotency_keys
                        (api_key_id, idempotency_key, request_hash, response_status, response_body, expires_at)
                    SELECT 1, 'key-' || n, sha256(n::text::bytea), 201, '{}', now() + interval '1 day'
                    FROM generate_series(1, 100000) n""");
            long start = System.nanoTime();
            try (ConfigurableApplicationContext app = start("large")) {
                System.out.printf("Upgrade and startup: %.1f s; V5 took %s ms, V6 %s ms%n",
                        (System.nanoTime() - start) / 1e9,
                        query(database, "SELECT execution_time FROM flyway_schema_history WHERE version = '5'"),
                        query(database, "SELECT execution_time FROM flyway_schema_history WHERE version = '6'"));
                String page = query(database, "SELECT url FROM links WHERE id = 500000");
                assertThat(call(app, "/api/v1/links", IntegrationTest.body(page)).body()).contains("\"load-500000\"");
                assertThat(call(app, "/api/v1/links", IntegrationTest.body(page + "x")).statusCode()).isEqualTo(201);
                assertThat(call(app, "/load-1", null).statusCode()).isEqualTo(302);
            }
            assertThat(query(database, "SELECT count(*) FROM links WHERE id <= 1000000 AND idle_expiry_days IS NULL"))
                    .isEqualTo("1000000");
        }
    }
}
