package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Starts and restarts the packaged configuration, each time as an operator would. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class StartupTest {

    private static final String OLD = "old-key-0123456789abcdef0123456789";
    private static final String NEW = "new-key-0123456789abcdef0123456789";
    private static final String OTHER = "other-key-0123456789abcdef01234567";

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private static Map<String, String> settings(String database) {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("server.port", "0");
        settings.put("SHORTENER_PUBLIC_BASE_URL", "https://sho.rt");
        settings.put("SHORTENER_VISITOR_HASH_SALT", "salt-0123456789abcdef0123456789abcdef");
        settings.put("SHORTENER_DB_URL", "jdbc:postgresql://%s:%d/%s".formatted(
                POSTGRES.getHost(), POSTGRES.getMappedPort(5432), database));
        settings.put("SHORTENER_DB_USERNAME", POSTGRES.getUsername());
        settings.put("SHORTENER_DB_PASSWORD", POSTGRES.getPassword());
        return settings;
    }

    private static ConfigurableApplicationContext start(Map<String, String> settings) {
        List<String> arguments = new ArrayList<>();
        settings.forEach((name, value) -> arguments.add("--" + name + "=" + value));
        return SpringApplication.run(ShortenerApplication.class, arguments.toArray(String[]::new));
    }

    private static void createDatabase(String name) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            connection.createStatement().execute("CREATE DATABASE " + name);
        }
    }

    private static HttpResponse<String> call(ConfigurableApplicationContext app, String key, String path, String body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(
                "http://localhost:" + app.getEnvironment().getProperty("local.server.port") + path));
        request.header("X-API-Key", key);
        if (body != null) {
            request.header("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
        }
        return HttpClient.newHttpClient().send(request.build(), BodyHandlers.ofString());
    }

    @ParameterizedTest
    @CsvSource({"SHORTENER_PUBLIC_BASE_URL", "SHORTENER_VISITOR_HASH_SALT", "SHORTENER_DB_URL",
        "SHORTENER_DB_USERNAME", "SHORTENER_DB_PASSWORD"})
    @DisplayName("NFR-3, M-43: startup fails without a required setting and names it")
    void requiresSettings(String name) {
        Map<String, String> settings = settings("unused");
        settings.remove(name);
        assertThatThrownBy(() -> start(settings)).rootCause().hasMessageContaining(name + " must be set");
    }

    @ParameterizedTest
    @CsvSource({"SHORTENER_VISITOR_HASH_SALT,weak-salt-value", "SHORTENER_API_KEYS,web:weak-key-value",
        "SHORTENER_API_KEYS,weak-key-without-a-name-0123456789"})
    @DisplayName("M-25, M-28, M-58: startup fails on a weak secret without printing it")
    void rejectsWeakSecrets(String name, String value, CapturedOutput output) throws Exception {
        String database = "weak_" + Math.abs(value.hashCode());
        createDatabase(database);
        Map<String, String> settings = settings(database);
        settings.put(name, value);
        assertThatThrownBy(() -> start(settings)).rootCause().hasMessageContaining(name);
        assertThat(output.getAll()).contains(name).doesNotContain(value.substring(value.indexOf(':') + 1));
    }

    @Test
    @DisplayName("FR-9, FR-22, FR-51, NFR-17, NFR-28, M-29, M-42, M-44, M-45: keys follow the configuration across restarts")
    void restarts() throws Exception {
        createDatabase("restarts");
        Map<String, String> settings = settings("restarts");

        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(call(app, "local-development-only-key-0123456789", "/api/v1/links/1000", null).statusCode())
                    .as("no key works when none is configured").isEqualTo(401);
        }

        settings.put("SHORTENER_API_KEYS", "web:" + OLD + ",other:" + OTHER);
        settings.put("SHORTENER_DEFAULT_LINK_EXPIRY", "90d");
        settings.put("SHORTENER_DB_POOL_SIZE", "7");
        try (ConfigurableApplicationContext app = start(settings)) {
            HikariDataSource pool = app.getBean(HikariDataSource.class);
            assertThat(pool.getMaximumPoolSize()).isEqualTo(7);
            assertThat(pool.getConnectionTimeout()).isEqualTo(1_000);
            assertThat(pool.getDataSourceProperties()).containsKeys("connectTimeout", "socketTimeout");
            HttpResponse<String> created = call(app, OLD, "/api/v1/links", "{\"url\": \"https://example.com/\"}");
            assertThat(created.statusCode()).isEqualTo(201);
            assertThat(created.body()).contains("\"code\":\"1000\"").doesNotContain("\"expiresAt\":null");
        }

        settings.put("SHORTENER_API_KEYS", "web:" + NEW);
        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(call(app, OLD, "/api/v1/links/1000", null).statusCode()).isEqualTo(401);
            assertThat(call(app, OTHER, "/api/v1/links/1000", null).statusCode()).isEqualTo(401);
            assertThat(call(app, NEW, "/api/v1/links/1000", null).statusCode()).isEqualTo(200);
        }

        // An empty list must not revoke keys, and keys can be swapped between names.
        settings.put("SHORTENER_API_KEYS", "");
        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(call(app, NEW, "/api/v1/links/1000", null).statusCode()).isEqualTo(200);
        }
        settings.put("SHORTENER_API_KEYS", "web:" + OTHER + ",other:" + NEW);
        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(call(app, OTHER, "/api/v1/links/1000", null).statusCode()).isEqualTo(200);
            assertThat(call(app, NEW, "/api/v1/links/1000", null).statusCode()).isEqualTo(404);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "600", "59s", "-10m", "31d", "soon"})
    @DisplayName("CR-18: startup fails on an invalid grace period and names the setting")
    void rejectsGracePeriod(String value) {
        Map<String, String> settings = settings("unused");
        settings.put("SHORTENER_IDLE_EXPIRY_GRACE_PERIOD", value);
        assertThatThrownBy(() -> start(settings)).satisfies(failure -> assertThat(
                Stream.iterate(failure, Objects::nonNull, Throwable::getCause).map(Throwable::getMessage))
                .anyMatch(message -> message.contains("idle-expiry.grace-period")));
    }

    @Test
    @DisplayName("CR-37, R-4: V6 gives up on a busy table without changing anything, and succeeds at the next start")
    void migrationDoesNotQueueBehindLongQueries() throws Exception {
        createDatabase("busy");
        Map<String, String> settings = settings("busy");
        Flyway.configure()
                .dataSource(settings.get("SHORTENER_DB_URL"), POSTGRES.getUsername(), POSTGRES.getPassword())
                .target("5").load().migrate();
        try (Connection query = DriverManager.getConnection(
                settings.get("SHORTENER_DB_URL"), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            query.setAutoCommit(false);
            query.createStatement().execute("SELECT count(*) FROM links");
            assertThatThrownBy(() -> start(settings)).rootCause().hasMessageContaining("lock timeout");
            assertThat(hasColumn(query, "idempotency_keys", "idle_expiry_days")).isFalse();
        }
        try (ConfigurableApplicationContext app = start(settings);
                Connection connection = app.getBean(HikariDataSource.class).getConnection()) {
            assertThat(hasColumn(connection, "links", "last_visited_at")).isTrue();
        }
    }

    private static boolean hasColumn(Connection connection, String table, String column) throws Exception {
        try (ResultSet columns = connection.getMetaData().getColumns(null, "public", table, column)) {
            return columns.next();
        }
    }

    @Test
    @DisplayName("CR-31: a normal shutdown stores a visit that was just made")
    void storesVisitsOnShutdown() throws Exception {
        createDatabase("visits");
        Map<String, String> settings = settings("visits");
        settings.put("SHORTENER_API_KEYS", "web:" + OLD);
        try (ConfigurableApplicationContext app = start(settings)) {
            call(app, OLD, "/api/v1/links", "{\"url\": \"https://example.com/\", \"idleExpiryDays\": 1}");
            assertThat(call(app, OLD, "/1000", null).statusCode()).isEqualTo(302);
        }
        try (Connection connection = DriverManager.getConnection(
                settings.get("SHORTENER_DB_URL"), POSTGRES.getUsername(), POSTGRES.getPassword());
                ResultSet links = connection.createStatement().executeQuery(
                        "SELECT last_visited_at > created_at FROM links")) {
            links.next();
            assertThat(links.getBoolean(1)).isTrue();
        }
    }

    @Test
    @DisplayName("NFR-13, NFR-28: a normal shutdown writes the clicks that are still queued")
    void drainsClicksOnShutdown() throws Exception {
        createDatabase("drain");
        Map<String, String> settings = settings("drain");
        settings.put("SHORTENER_API_KEYS", "web:" + OLD);
        settings.put("SHORTENER_CLICK_FLUSH_INTERVAL", "1h");
        try (ConfigurableApplicationContext app = start(settings)) {
            call(app, OLD, "/api/v1/links", "{\"url\": \"https://example.com/\"}");
            for (int i = 0; i < 7; i++) {
                assertThat(call(app, OLD, "/1000", null).statusCode()).isEqualTo(302);
            }
            assertThat(call(app, OLD, "/actuator/prometheus", null).body())
                    .contains("shortener_click_queue_depth 7.0", "shortener_clicks_written_total 0.0");
        }
        try (Connection connection = DriverManager.getConnection(
                settings.get("SHORTENER_DB_URL"), POSTGRES.getUsername(), POSTGRES.getPassword());
                ResultSet clicks = connection.createStatement().executeQuery("SELECT count(*) FROM click_events")) {
            clicks.next();
            assertThat(clicks.getInt(1)).isEqualTo(7);
        }
    }

    @Test
    @DisplayName("NFR-2, NFR-8, M-42: development values appear only in compose.yaml")
    void packagesNoDevelopmentValues() throws IOException {
        assertThat(Files.readString(Path.of("compose.yaml"))).contains("local-development-only");
        try (Stream<Path> files = Files.walk(Path.of("src/main"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file)).as(file.toString()).doesNotContain("local-development-only");
            }
        }
    }
}
