package com.example.shortener;

import com.example.shortener.redirects.Click;
import com.example.shortener.redirects.ClickRecorder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Starts the application on a real port, against a PostgreSQL container shared by all tests. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(IntegrationTest.Recorder.class)
@TestPropertySource(properties = {
    // Subclasses can override these. The limits are too high to reach by accident.
    "shortener.rate-limit.api-key-per-minute=1000000",
    "shortener.rate-limit.redirect-per-minute=1000000",
    "shortener.database.url=${test.proxied-database-url:${test.direct-database-url}}"})
public abstract class IntegrationTest {

    public static final String BASE_URL = "https://sho.rt";
    public static final String ALICE = "alice-test-key-0123456789abcdef0123";
    public static final String BOB = "bob-test-key-0123456789abcdef012345";
    public static final String SALT = "test-salt-0123456789abcdef0123456789";

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");
    protected static final JsonMapper JSON = new JsonMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    static {
        POSTGRES.start();
    }

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected Recorder recorder;

    @LocalServerPort
    protected int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("shortener.public-base-url", () -> BASE_URL);
        registry.add("shortener.visitor-hash-salt", () -> SALT);
        registry.add("shortener.api-keys", () -> "alice:" + ALICE + ",bob:" + BOB);
        registry.add("test.direct-database-url", POSTGRES::getJdbcUrl);
        registry.add("shortener.database.username", POSTGRES::getUsername);
        registry.add("shortener.database.password", POSTGRES::getPassword);
    }

    /** Keeps the clicks that redirects report, then passes them on to the real recorder. */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Recorder {
        public final List<Click> clicks = new CopyOnWriteArrayList<>();
        public volatile boolean failing;

        @Bean
        @Primary
        ClickRecorder testClickRecorder(@Qualifier("queueingClickRecorder") ClickRecorder real) {
            return click -> {
                if (failing) {
                    throw new IllegalStateException("recorder failure for " + click.userAgent());
                }
                clicks.add(click);
                real.record(click);
            };
        }
    }

    protected HttpResponse<String> call(String method, String path, String key, String body, String... headers) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body));
        if (key != null) {
            request.header("X-API-Key", key);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (headers.length > 0) {
            request.headers(headers);
        }
        return send(request.build());
    }

    protected static HttpResponse<String> send(HttpRequest request) {
        try {
            return HTTP.send(request, BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    protected HttpResponse<String> get(String path, String... headers) {
        return call("GET", path, null, null, headers);
    }

    protected HttpResponse<String> create(String key, String body, String... headers) {
        return call("POST", "/api/v1/links", key, body, headers);
    }

    /** Creates a link that must be new, and returns its code. */
    protected String newLink(String key, String url) {
        HttpResponse<String> response = create(key, body(url));
        if (response.statusCode() != 201) {
            throw new AssertionError(response.statusCode() + " " + response.body());
        }
        return json(response).get("code").stringValue();
    }

    /** Sends raw bytes, for requests that an HTTP client refuses to make. */
    protected String raw(String request) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(15_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    protected void expire(String code) {
        jdbc.sql("UPDATE links SET expires_at = now() - interval '1 second' WHERE code = :code")
                .param("code", code).update();
    }

    protected HttpResponse<String> stats(String key, String code, String query) {
        return call("GET", "/api/v1/links/" + code + "/stats" + query, key, null);
    }

    /** Waits until the writer has stored this many clicks of a link. */
    protected void awaitClicks(String code, long expected) {
        Instant deadline = Instant.now().plusSeconds(15);
        while (storedClicks(code) < expected && Instant.now().isBefore(deadline)) {
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        }
        if (storedClicks(code) != expected) {
            throw new AssertionError("Expected " + expected + " clicks but found " + storedClicks(code));
        }
    }

    protected long storedClicks(String code) {
        return jdbc.sql("SELECT count(*) FROM click_events c JOIN links l ON l.id = c.link_id WHERE l.code = :code")
                .param("code", code).query(Long.class).single();
    }

    protected long linkCount() {
        return jdbc.sql("SELECT count(*) FROM links").query(Long.class).single();
    }

    public static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }

    public static String problem(HttpResponse<String> response) {
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        if (!contentType.startsWith("application/problem+json")) {
            throw new AssertionError(response.statusCode() + " has content type " + contentType);
        }
        JsonNode body = json(response);
        if (body.get("status").intValue() != response.statusCode() || !body.has("title")
                || !body.has("detail") || !body.has("instance")) {
            throw new AssertionError("Incomplete problem: " + body);
        }
        return body.get("type").stringValue().replace("urn:shortener:problem:", "");
    }

    public static String body(String url) {
        return JSON.writeValueAsString(Map.of("url", url));
    }

    public static String body(String url, String alias) {
        return JSON.writeValueAsString(Map.of("url", url, "alias", alias));
    }

    public static String uniqueUrl() {
        return "https://example.com/" + UUID.randomUUID();
    }

    public static String uniqueAlias() {
        return "a-" + UUID.randomUUID().toString().substring(0, 13);
    }
}
