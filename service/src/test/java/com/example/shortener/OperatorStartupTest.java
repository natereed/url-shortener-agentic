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
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Starts and restarts the service with different operator keys, as a deployment would. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class OperatorStartupTest {

    private static final String WEB = "web-key-0123456789abcdef0123456789";
    private static final String NEW_WEB = "new-web-key-0123456789abcdef012345";
    private static final String OTHER = "other-key-0123456789abcdef01234567";
    private static final String ALEX = "alex-operator-0123456789abcdef0123";
    private static final String NEW_ALEX = "new-alex-operator-0123456789abcdef";
    private static final String SAM = "sam-operator-0123456789abcdef01234";

    private static final String BLOCK_WEB = "{\"name\": \"web\", \"reason\": \"report 1\"}";

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private static String url(String database) {
        return "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432), database);
    }

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(url(database), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Map<String, String> newDatabase(String name) throws SQLException {
        try (Connection connection = connect(POSTGRES.getDatabaseName())) {
            connection.createStatement().execute("CREATE DATABASE " + name);
        }
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("server.port", "0");
        settings.put("SHORTENER_PUBLIC_BASE_URL", "http://localhost:8080");
        settings.put("SHORTENER_VISITOR_HASH_SALT", "salt-0123456789abcdef0123456789abcdef");
        settings.put("SHORTENER_DB_URL", url(name));
        settings.put("SHORTENER_DB_USERNAME", POSTGRES.getUsername());
        settings.put("SHORTENER_DB_PASSWORD", POSTGRES.getPassword());
        settings.put("SHORTENER_DB_POOL_SIZE", "4");
        return settings;
    }

    private static ConfigurableApplicationContext start(Map<String, String> settings) {
        List<String> arguments = new ArrayList<>();
        settings.forEach((name, value) -> arguments.add("--" + name + "=" + value));
        return SpringApplication.run(ShortenerApplication.class, arguments.toArray(String[]::new));
    }

    private static String port(ConfigurableApplicationContext app) {
        return app.getEnvironment().getProperty("local.server.port");
    }

    private static HttpResponse<String> call(ConfigurableApplicationContext app, String header, String key, String path,
            String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port(app) + path))
                .header(header, key);
        if (body != null) {
            request.header("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
        }
        return HttpClient.newHttpClient().send(request.build(), BodyHandlers.ofString());
    }

    private static HttpResponse<String> operate(ConfigurableApplicationContext app, String key, String path, String body)
            throws Exception {
        return call(app, "X-Operator-Key", key, "/api/v1/operator/" + path, body);
    }

    private static HttpResponse<String> create(ConfigurableApplicationContext app, String key, String url)
            throws Exception {
        return call(app, "X-API-Key", key, "/api/v1/links", IntegrationTest.body(url));
    }

    private static int follow(ConfigurableApplicationContext app, String code) throws Exception {
        return call(app, "X-No-Key", "x", "/" + code, null).statusCode();
    }

    @Test
    @DisplayName("SR-19, M-78: without operator keys the service serves its clients and refuses every operator operation")
    void withoutOperators(CapturedOutput output) throws Exception {
        Map<String, String> settings = newDatabase("no_operators");
        settings.put("SHORTENER_API_KEYS", "web:" + WEB);
        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(create(app, WEB, "https://example.com/").statusCode()).isEqualTo(201);
            assertThat(follow(app, "1000")).isEqualTo(302);
            for (String key : List.of("", WEB, "local-development-only-operator-key-0123456789")) {
                for (String path : List.of("links?code=1000", "keys?name=web")) {
                    assertThat(operate(app, key, path, null).statusCode()).isEqualTo(401);
                }
                for (String path : List.of("links/block", "links/unblock", "keys/block", "keys/unblock")) {
                    assertThat(operate(app, key, path, "{\"code\": \"1000\", \"name\": \"web\", \"reason\": \"x\"}")
                            .statusCode()).isEqualTo(401);
                }
            }
            assertThat(follow(app, "1000")).isEqualTo(302);
        }
        assertThat(output.getAll()).contains("SHORTENER_OPERATOR_KEYS is empty");
    }

    @Test
    @DisplayName("SR-4, SR-9, M-83, M-93, M-106, RK-3: blocks and records outlive restarts, new secrets, revocation and the operator")
    void restarts() throws Exception {
        Map<String, String> settings = newDatabase("restarts");
        settings.put("SHORTENER_API_KEYS", "web:" + WEB + ",other:" + OTHER);
        settings.put("SHORTENER_OPERATOR_KEYS", "alex:" + ALEX + ",sam:" + SAM);
        try (ConfigurableApplicationContext app = start(settings)) {
            create(app, WEB, "https://example.com/web");
            create(app, OTHER, "https://example.com/other");
            assertThat(operate(app, ALEX, "keys/block", BLOCK_WEB).statusCode()).isEqualTo(200);
        }

        // The key gets a new secret, one operator a new key, and the other operator is withdrawn.
        settings.put("SHORTENER_API_KEYS", "web:" + NEW_WEB + ",other:" + OTHER);
        settings.put("SHORTENER_OPERATOR_KEYS", "alex:" + NEW_ALEX);
        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(follow(app, "1000")).isEqualTo(410);
            assertThat(create(app, NEW_WEB, "https://example.com/later").body()).contains("\"1002\"");
            assertThat(follow(app, "1002")).isEqualTo(410);
            for (String withdrawn : List.of(ALEX, SAM)) {
                assertThat(operate(app, withdrawn, "keys?name=web", null).statusCode()).isEqualTo(401);
                assertThat(operate(app, withdrawn, "keys/unblock", BLOCK_WEB).statusCode()).isEqualTo(401);
            }
        }

        // The key is revoked, and another key is only blocked after it was revoked.
        settings.put("SHORTENER_API_KEYS", "third:" + WEB);
        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(follow(app, "1000")).isEqualTo(410);
            assertThat(follow(app, "1001")).as("revocation alone").isEqualTo(302);
            assertThat(operate(app, NEW_ALEX, "keys/block", BLOCK_WEB.replace("web", "other")).statusCode()).isEqualTo(200);
            assertThat(follow(app, "1001")).isEqualTo(410);
            assertThat(operate(app, NEW_ALEX, "keys/unblock", BLOCK_WEB).statusCode()).isEqualTo(200);
            assertThat(follow(app, "1000")).isEqualTo(302);
        }
        settings.put("SHORTENER_OPERATOR_KEYS", "sam:" + SAM);
        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(operate(app, SAM, "keys?name=web", null).body())
                    .contains("\"blocked\":false", "\"action\":\"block\"", "\"action\":\"unblock\"", "\"operator\":\"alex\"");
        }
    }

    @Test
    @DisplayName("M-77, M-82, RK-5: startup fails if an operator key is an API key, configured or only stored, and prints no key")
    void rejectsSharedKey(CapturedOutput output) throws Exception {
        Map<String, String> settings = newDatabase("shared_key");
        settings.put("SHORTENER_API_KEYS", "web:" + WEB + ",other:" + OTHER);
        start(settings).close();

        settings.put("SHORTENER_OPERATOR_KEYS", "alex:" + ALEX + ",sam:" + WEB);
        assertSharedKeyRejected(settings, "sam");
        settings.put("SHORTENER_API_KEYS", "");
        assertSharedKeyRejected(settings, "sam");
        // Revoked keys stay in the database, so they count too.
        settings.put("SHORTENER_API_KEYS", "other:" + OTHER);
        assertSharedKeyRejected(settings, "sam");
        settings.put("SHORTENER_API_KEYS", "other:" + ALEX);
        settings.put("SHORTENER_OPERATOR_KEYS", "alex:" + ALEX);
        assertSharedKeyRejected(settings, "alex");
        assertThat(output.getAll()).doesNotContain(WEB, OTHER, ALEX);

        // None of the refused starts changed the API keys.
        settings.put("SHORTENER_API_KEYS", "");
        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(create(app, WEB, "https://example.com/").statusCode()).isEqualTo(201);
            assertThat(create(app, OTHER, "https://example.com/").statusCode()).isEqualTo(201);
        }
    }

    private static void assertSharedKeyRejected(Map<String, String> settings, String name) {
        assertThatThrownBy(() -> start(settings))
                .hasMessageContaining("SHORTENER_OPERATOR_KEYS").hasMessageContaining("named " + name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"alex:weak-operator-value", "alex:" + ALEX + ",alex:" + SAM, "alex:" + ALEX + ",sam:" + ALEX})
    @DisplayName("M-82: startup fails on a weak or repeated operator key without printing it")
    void rejectsWeakKeys(String value, CapturedOutput output) throws Exception {
        Map<String, String> settings = newDatabase("weak_" + Math.abs(value.hashCode()));
        settings.put("SHORTENER_OPERATOR_KEYS", value);
        assertThatThrownBy(() -> start(settings)).rootCause().hasMessageContaining("SHORTENER_OPERATOR_KEYS");
        assertThat(output.getAll()).contains("SHORTENER_OPERATOR_KEYS").doesNotContain("weak-operator-value", ALEX, SAM);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0s", "500ms", "-1s"})
    @DisplayName("SR-5: startup fails on an invalid unblock timeout and names the setting")
    void rejectsUnblockTimeout(String value) throws Exception {
        Map<String, String> settings = newDatabase("timeout_" + Math.abs(value.hashCode()));
        settings.put("SHORTENER_OPERATOR_UNBLOCK_TIMEOUT", value);
        assertThatThrownBy(() -> start(settings)).rootCause()
                .hasMessageContaining("SHORTENER_OPERATOR_UNBLOCK_TIMEOUT");
    }

    @Test
    @DisplayName("SR-18, RK-15: V7 gives up on a busy table without changing anything, and succeeds at the next start")
    void migrationDoesNotQueue() throws Exception {
        for (String table : List.of("links", "api_keys")) {
            Map<String, String> settings = newDatabase("busy_" + table);
            Flyway.configure()
                    .dataSource(settings.get("SHORTENER_DB_URL"), POSTGRES.getUsername(), POSTGRES.getPassword())
                    .target("6").load().migrate();
            try (Connection query = connect("busy_" + table)) {
                query.setAutoCommit(false);
                query.createStatement().execute("SELECT count(*) FROM " + table);
                assertThatThrownBy(() -> start(settings)).rootCause().hasMessageContaining("lock timeout");
                assertThat(blockColumns(query)).isZero();
            }
            try (ConfigurableApplicationContext app = start(settings);
                    Connection connection = app.getBean(HikariDataSource.class).getConnection()) {
                assertThat(blockColumns(connection)).isEqualTo(2);
            }
        }
    }

    private static int blockColumns(Connection connection) throws SQLException {
        try (ResultSet columns = connection.getMetaData().getColumns(null, "public", "%", "blocked_at")) {
            int count = 0;
            while (columns.next()) {
                count++;
            }
            return count;
        }
    }

    @Test
    @DisplayName("RK-10: an instance that cannot provision keys during a long unblock starts once it has ended")
    void startsAfterLongUnblock() throws Exception {
        Map<String, String> settings = newDatabase("long_unblock");
        settings.put("SHORTENER_API_KEYS", "web:" + WEB);
        settings.put("SHORTENER_OPERATOR_KEYS", "alex:" + ALEX);
        try (ConfigurableApplicationContext app = start(settings)) {
            create(app, WEB, "https://example.com/");
            operate(app, ALEX, "keys/block", BLOCK_WEB);
        }
        try (Connection unblock = connect("long_unblock")) {
            unblock.setAutoCommit(false);
            unblock.createStatement().execute("SELECT 1 FROM api_keys WHERE name = 'web' FOR NO KEY UPDATE");
            assertThatThrownBy(() -> start(settings)).hasStackTraceContaining("canceling statement");
        }
        try (ConfigurableApplicationContext app = start(settings)) {
            assertThat(follow(app, "1000")).isEqualTo(410);
        }
    }

    @Test
    @DisplayName("M-84: the development operator key appears only in compose.yaml and the README")
    void packagesNoDevelopmentKey() throws IOException {
        assertThat(Files.readString(Path.of("compose.yaml"))).contains("local-development-only-operator-key");
        try (Stream<Path> files = Files.walk(Path.of("src/main"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file)).as(file.toString()).doesNotContain("local-development-only");
            }
        }
    }

    @Test
    @DisplayName("SR-20, SR-21, SR-22, SR-23: the README's operator examples stop and restore a link with only an operator key")
    void readmeExamplesWork() throws Exception {
        String readme = Files.readString(Path.of("README.md"));
        assertThat(readme).contains("`blocked`", "SHORTENER_OPERATOR_KEYS", "not a site", "1.1 ignores blocks");
        String examples = Pattern.compile("```sh\\n(OPERATOR_KEY=.*?)```", Pattern.DOTALL).matcher(readme).results()
                .findFirst().orElseThrow().group(1);
        Map<String, String> settings = newDatabase("readme");
        Compose development = new Compose(Files.readString(Path.of("compose.yaml")));
        settings.put("SHORTENER_API_KEYS", development.setting("SHORTENER_API_KEYS"));
        settings.put("SHORTENER_OPERATOR_KEYS", development.setting("SHORTENER_OPERATOR_KEYS"));
        try (ConfigurableApplicationContext app = start(settings)) {
            create(app, development.setting("SHORTENER_API_KEYS").split(":")[1], "https://example.com/");
            Process shell = new ProcessBuilder("bash", "-c",
                    examples.replace("localhost:8080", "localhost:" + port(app))).start();
            String output = new String(shell.getInputStream().readAllBytes());
            assertThat(shell.waitFor()).isZero();
            assertThat(Pattern.compile("HTTP/1.1 (\\d+)").matcher(output).results().map(match -> match.group(1)))
                    .containsExactly("200", "200", "410", "200", "302", "200", "410", "200");
            assertThat(follow(app, "1000")).isEqualTo(302);
        }
    }

    /** Reads settings from compose.yaml, so that the README's keys are checked against it. */
    private record Compose(String text) {
        String setting(String name) {
            return Pattern.compile(name + ": (\\S+)").matcher(text).results().findFirst().orElseThrow().group(1);
        }
    }
}
