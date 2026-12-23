package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.links.Hashes;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * A service with two operators and a clock that the tests move. Tests that block a key use a key of
 * their own, because all tests share the database.
 */
@Import(OperatorTest.Time.class)
@TestPropertySource(properties = {
    "shortener.operator.keys=alex:" + OperatorTest.ALEX + ",sam:" + OperatorTest.SAM,
    "shortener.operator.unblock-timeout=3s",
    "shortener.database.pool-size=5"})
public abstract class OperatorTest extends IntegrationTest {

    public static final String ALEX = "alex-operator-key-0123456789abcdef";
    public static final String SAM = "sam-operator-key-0123456789abcdef0";

    protected static final String LINKS = "/api/v1/operator/links";
    protected static final String KEYS = "/api/v1/operator/keys";
    protected static final String REASON = "Phishing page, report 4711";

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean
        @Primary
        TestClock testClock() {
            return new TestClock();
        }
    }

    /** An API key that only one test uses. */
    public record Key(String name, String secret) {
    }

    @Autowired
    protected TestClock clock;

    protected Instant start;

    @BeforeEach
    void setClock() {
        start = Instant.now().truncatedTo(ChronoUnit.MICROS);
        clock.set(start);
    }

    protected Key newKey() {
        String name = "key-" + UUID.randomUUID();
        String secret = "secret-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO api_keys (name, key_hash, created_at) VALUES (:name, :hash, now())")
                .param("name", name).param("hash", Hashes.sha256(secret)).update();
        return new Key(name, secret);
    }

    protected HttpResponse<String> operate(String operatorKey, String method, String path, String body) {
        return operatorKey == null ? call(method, path, null, body)
                : call(method, path, null, body, "X-Operator-Key", operatorKey);
    }

    protected static String action(String field, String target, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(field, target);
        body.put("reason", reason);
        return JSON.writeValueAsString(body);
    }

    private JsonNode confirmed(String path, String body) {
        HttpResponse<String> response = operate(ALEX, "POST", path, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    protected JsonNode blockLink(String code) {
        return confirmed(LINKS + "/block", action("code", code, REASON));
    }

    protected JsonNode unblockLink(String code) {
        return confirmed(LINKS + "/unblock", action("code", code, REASON));
    }

    protected JsonNode blockKey(Key key) {
        return confirmed(KEYS + "/block", action("name", key.name(), REASON));
    }

    protected JsonNode unblockKey(Key key) {
        return confirmed(KEYS + "/unblock", action("name", key.name(), REASON));
    }

    protected JsonNode lookUpLink(String code) {
        HttpResponse<String> response = operate(ALEX, "GET", LINKS + "?code=" + code, null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    protected JsonNode lookUpKey(Key key) {
        HttpResponse<String> response = operate(ALEX, "GET", KEYS + "?name=" + key.name(), null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    protected String newIdleLink(String key, String url) {
        HttpResponse<String> response = create(key,
                "{\"url\": \"%s\", \"idleExpiryDays\": 30}".formatted(url));
        assertThat(response.statusCode()).isEqualTo(201);
        return json(response).get("code").stringValue();
    }

    protected JsonNode details(String key, String code) {
        return json(call("GET", "/api/v1/links/" + code, key, null));
    }

    protected String status(String key, String code) {
        return details(key, code).get("status").stringValue();
    }

    protected int follow(String code) {
        return get("/" + code).statusCode();
    }

    protected long recordCount() {
        return jdbc.sql("SELECT count(*) FROM block_records").query(Long.class).single();
    }

    protected static Connection connect() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
