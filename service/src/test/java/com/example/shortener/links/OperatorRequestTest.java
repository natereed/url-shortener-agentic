package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.OperatorTest;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Operator requests that are invalid, name nothing, or fail in the database. */
class OperatorRequestTest extends OperatorTest {

    @Autowired
    private HikariDataSource pool;

    private Key key;
    private String code;

    @BeforeEach
    void addTargets() {
        key = newKey();
        code = newLink(key.secret(), uniqueUrl());
    }

    /** Sends the same body to all four actions, once for a target that exists and once for one that does not. */
    private void assertInvalid(String field, String reasonJson) {
        long before = recordCount();
        for (String[] target : new String[][] {{LINKS, "code", code}, {LINKS, "code", "no-such-code"},
            {KEYS, "name", key.name()}, {KEYS, "name", "no-such-key"}}) {
            for (String verb : List.of("/block", "/unblock")) {
                HttpResponse<String> response = operate(ALEX, "POST", target[0] + verb,
                        "{\"%s\": \"%s\"%s}".formatted(target[1], target[2], reasonJson));
                assertThat(response.statusCode()).as(reasonJson).isEqualTo(400);
                assertThat(problem(response)).isEqualTo("validation-error");
                assertThat(json(response).get("errors").findValuesAsString("field")).containsExactly(field);
            }
        }
        assertThat(recordCount()).isEqualTo(before);
        assertThat(follow(code)).isEqualTo(302);
    }

    static Stream<String> invalidReasons() {
        return Stream.of("", ", \"reason\": null", ", \"reason\": \"\"", ", \"reason\": \" \\t\\n\"",
                ", \"reason\": \"\\u00a0\\u2003\\ufeff\"", ", \"reason\": \"a\\u0000b\"", ", \"reason\": 7",
                ", \"reason\": [\"x\"]", ", \"reason\": \"" + "x".repeat(501) + "\"",
                ", \"reason\": \"" + "\uD83D\uDE00".repeat(501) + "\"");
    }

    @ParameterizedTest
    @MethodSource("invalidReasons")
    @DisplayName("SR-15, M-85, RK-13: a missing, blank, too long or unstorable reason is a 400 that names it")
    void rejectsReason(String reasonJson) {
        assertInvalid("reason", reasonJson);
    }

    @Test
    @DisplayName("SR-15, RK-13: 500 characters are accepted and returned unchanged, also emoji, and a broken one is no 500")
    void acceptsLongestReason() {
        for (String reason : List.of("x".repeat(500), "\uD83D\uDE00".repeat(500))) {
            HttpResponse<String> response = operate(ALEX, "POST", LINKS + "/block", action("code", code, reason));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(lookUpLink(code).get("records").get(0).get("reason").stringValue()).isEqualTo(reason);
        }
        assertThat(operate(ALEX, "POST", LINKS + "/block",
                "{\"code\": \"" + code + "\", \"reason\": \"half \\ud83d emoji\"}").statusCode()).isIn(200, 400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"reason\": \"x\"}", "{\"%s\": null, \"reason\": \"x\"}", "{\"%s\": \"\", \"reason\": \"x\"}",
        "{\"%s\": 1000, \"reason\": \"x\"}"})
    @DisplayName("SR-16: a missing or empty target is a 400 that names it")
    void rejectsMissingTarget(String body) {
        for (String[] target : new String[][] {{LINKS, "code"}, {KEYS, "name"}}) {
            HttpResponse<String> response = operate(ALEX, "POST", target[0] + "/block", body.replace("%s", target[1]));
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(json(response).get("errors").findValuesAsString("field")).containsExactly(target[1]);
        }
    }

    @Test
    @DisplayName("SR-15, M-47, M-61: a body that is no JSON object, too large or of another type is refused as elsewhere")
    void rejectsUnreadableBody() {
        for (String path : List.of(LINKS + "/block", KEYS + "/unblock")) {
            for (String body : List.of("", "not json", "[]", "\"x\"", "null")) {
                HttpResponse<String> response = operate(ALEX, "POST", path, body);
                assertThat(response.statusCode()).as(body).isEqualTo(400);
                assertThat(problem(response)).isEqualTo("malformed-request");
            }
            HttpResponse<String> large = operate(ALEX, "POST", path, action("code", code, "x".repeat(16_384)));
            assertThat(large.statusCode()).isEqualTo(413);
            assertThat(problem(large)).isEqualTo("content-too-large");
            assertThat(call("POST", path, null, null, "X-Operator-Key", ALEX, "Content-Type", "text/plain")
                    .statusCode()).isEqualTo(415);
        }
        assertThat(call("GET", LINKS + "?code=" + code, null, null, "X-Operator-Key", ALEX, "Accept", "text/html")
                .statusCode()).isEqualTo(406);
    }

    @Test
    @DisplayName("SR-16, M-86, M-107: an unknown code or key name is a 404 that says which, and nothing is recorded")
    void unknownTargets() {
        long before = recordCount();
        String sql = "x' OR '1'='1";
        for (String unknown : List.of("no-such-target", "..", " ", sql, "a\u0000b", "x".repeat(101))) {
            for (String verb : List.of("/block", "/unblock")) {
                HttpResponse<String> link = operate(ALEX, "POST", LINKS + verb, action("code", unknown, "x"));
                assertThat(link.statusCode()).isEqualTo(404);
                assertThat(problem(link)).isEqualTo("link-not-found");
                HttpResponse<String> keyName = operate(ALEX, "POST", KEYS + verb, action("name", unknown, "x"));
                assertThat(keyName.statusCode()).isEqualTo(404);
                assertThat(problem(keyName)).isEqualTo("key-not-found");
            }
        }
        assertThat(problem(operate(ALEX, "GET", LINKS + "?code=no-such-code", null))).isEqualTo("link-not-found");
        assertThat(problem(operate(ALEX, "GET", KEYS + "?name=x%27%20OR%20%271%27=%271", null))).isEqualTo("key-not-found");
        assertThat(recordCount()).isEqualTo(before);
        assertThat(follow(code)).isEqualTo(302);
    }

    @Test
    @DisplayName("SR-17: a lookup without a target is a 400, and one of an untouched target shows no records")
    void lookups() {
        for (String[] lookup : new String[][] {{LINKS, "code"}, {KEYS, "name"}}) {
            for (String query : List.of("", "?" + lookup[1], "?" + lookup[1] + "=")) {
                HttpResponse<String> response = operate(ALEX, "GET", lookup[0] + query, null);
                assertThat(response.statusCode()).isEqualTo(400);
                assertThat(json(response).get("errors").findValuesAsString("field")).containsExactly(lookup[1]);
            }
        }
        assertThat(lookUpLink(code)).isEqualTo(JSON.readTree("""
                {"code": "%s", "keyName": "%s", "status": "active", "linkBlocked": false, "keyBlocked": false,
                 "records": []}""".formatted(code, key.name())));
        assertThat(lookUpKey(key)).isEqualTo(JSON.readTree("""
                {"name": "%s", "blocked": false, "records": []}""".formatted(key.name())));
    }

    @Test
    @DisplayName("SR-14, M-107: SQL in a reason is stored and returned unchanged")
    void sqlInReason() {
        String reason = "'); DROP TABLE block_records; -- \" \\ % ${x} :reason ?";
        HttpResponse<String> response = operate(ALEX, "POST", LINKS + "/block", action("code", code, reason));
        assertThat(json(response).get("records").get(0).get("reason").stringValue()).isEqualTo(reason);
        assertThat(lookUpLink(code).get("records")).hasSize(1);
    }

    @Test
    @DisplayName("SR-14, M-98, RK-12: if the record cannot be written, the block state does not change")
    void recordAndStateBelongTogether() throws Exception {
        String blocked = newLink(key.secret(), uniqueUrl());
        blockLink(blocked);
        try (Connection admin = connect(); Statement statement = admin.createStatement()) {
            statement.execute("ALTER TABLE block_records ADD CONSTRAINT reject_test CHECK (reason <> 'reject') NOT VALID");
            try {
                assertThat(operate(ALEX, "POST", LINKS + "/block", action("code", code, "reject")).statusCode())
                        .isEqualTo(500);
                assertThat(operate(ALEX, "POST", LINKS + "/unblock", action("code", blocked, "reject")).statusCode())
                        .isEqualTo(500);
                assertThat(operate(ALEX, "POST", KEYS + "/block", action("name", key.name(), "reject")).statusCode())
                        .isEqualTo(500);
            } finally {
                statement.execute("ALTER TABLE block_records DROP CONSTRAINT reject_test");
            }
        }
        assertThat(follow(code)).isEqualTo(302);
        assertThat(follow(blocked)).isEqualTo(410);
        assertThat(lookUpKey(key).get("records")).isEmpty();
    }

    private static void assertUnconfirmed(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(problem(response)).isEqualTo("service-unavailable");
        assertThat(response.headers().firstValue("Retry-After")).isPresent();
    }

    @Test
    @DisplayName("SR-13, M-97, RK-10: while another action holds the target, a block gets 503, and the key can still create")
    void lockedTargets() throws Exception {
        try (Connection other = connect(); Statement statement = other.createStatement()) {
            other.setAutoCommit(false);
            // What an unblock that is still running holds.
            statement.execute("SELECT 1 FROM api_keys WHERE name = '" + key.name() + "' FOR NO KEY UPDATE");
            statement.execute("SELECT 1 FROM links WHERE code = '" + code + "' FOR NO KEY UPDATE");
            assertUnconfirmed(operate(ALEX, "POST", KEYS + "/block", action("name", key.name(), "x")));
            assertUnconfirmed(operate(ALEX, "POST", LINKS + "/block", action("code", code, "x")));
            assertThat(create(key.secret(), body(uniqueUrl())).statusCode()).isEqualTo(201);
            assertThat(follow(code)).isEqualTo(302);
            other.rollback();
        }
        assertThat(lookUpLink(code).get("records")).isEmpty();
        assertThat(blockLink(code).get("status").stringValue()).isEqualTo("blocked");
        assertThat(blockKey(key).get("blocked").booleanValue()).isTrue();
    }

    @Test
    @DisplayName("SR-13, M-79, M-97, RK-11: with no free connection a block gets 503, a refusal needs none, and a retry works")
    void exhaustedPool() throws Exception {
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
                held.add(pool.getConnection());
            }
            assertUnconfirmed(operate(ALEX, "POST", LINKS + "/block", action("code", code, "x")));
            for (String refused : new String[] {null, "unknown-operator-0123456789abcdef0", ALICE}) {
                assertThat(operate(refused, "POST", LINKS + "/block", action("code", code, "x")).statusCode())
                        .isEqualTo(401);
            }
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
        assertThat(blockLink(code).get("records")).hasSize(1);
        assertThat(follow(code)).isEqualTo(410);
    }

    @Test
    @DisplayName("SR-5, M-99, RK-9: unblocking a key past its limit leaves all links blocked and writes no record")
    void unblockTimesOut() throws Exception {
        String first = newIdleLink(key.secret(), uniqueUrl());
        String second = newIdleLink(key.secret(), uniqueUrl());
        String deadline = details(key.secret(), first).get("idleExpiresAt").stringValue();
        blockKey(key);
        try (Connection other = connect(); Statement statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.execute("SELECT 1 FROM links WHERE code = '" + second + "' FOR NO KEY UPDATE");
            assertUnconfirmed(operate(ALEX, "POST", KEYS + "/unblock", action("name", key.name(), "x")));
            other.rollback();
        }
        JsonNode after = lookUpKey(key);
        assertThat(after.get("blocked").booleanValue()).isTrue();
        assertThat(after.get("records")).hasSize(1);
        for (String blocked : List.of(code, first, second)) {
            assertThat(follow(blocked)).isEqualTo(410);
        }
        assertThat(details(key.secret(), first).get("idleExpiresAt").stringValue()).isEqualTo(deadline);
        unblockKey(key);
        assertThat(follow(second)).isEqualTo(302);
    }

    @Test
    @DisplayName("SR-17, M-108, RK-17: a link with 10,000 records can be looked up")
    void manyRecords() {
        jdbc.sql("""
                        INSERT INTO block_records (link_id, action, operator_name, reason, recorded_at, changed)
                        SELECT (SELECT id FROM links WHERE code = :code), 'BLOCK', 'alex', repeat('x', 500), now(), false
                          FROM generate_series(1, 10000)""")
                .param("code", code).update();
        assertThat(lookUpLink(code).get("records")).hasSize(10_000);
    }
}
