package com.example.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import com.example.shortener.links.Hashes;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.node.ObjectNode;

/** Attacks from the threat model, sent over HTTP to the running service. */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "shortener.trusted-proxies=127.0.0.0/8,::1")
class ThreatMitigationTest extends IntegrationTest {

    private static ObjectNode withoutPath(HttpResponse<String> response) {
        ObjectNode body = (ObjectNode) json(response);
        body.remove("instance");
        return body;
    }

    private void assertRejected(HttpResponse<String> response, String field) {
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(problem(response)).isEqualTo("validation-error");
        assertThat(json(response).get("errors").findValuesAsString("field")).containsExactly(field);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // M-1
        "javascript:alert(document.domain)", "JavaScript://example.com/%0aalert(1)", "data:text/html,<script>x</script>",
        "file:///etc/passwd", "ftp://example.com/x", "gopher://example.com/", "//example.com/", "example.com",
        // M-2
        "https:///x", "https://", "https:\\\\evil.example", "https://bank.example\\@evil.example/",
        "https://ex\u0430mple.com/", "https://example.com/\u00e9",
        // M-3
        "https://user@example.com/", "https://user:pass@example.com/", "https://bank.example@evil.example",
        // M-5
        "https://sho.rt/1000", "http://sho.rt/", "https://SHO.RT/x", "https://sho.rt:8443/x", "https://sho.rt./x",
        // M-6
        "https://example.com/\r\nSet-Cookie: a=b", "https://example.com/\nx", "https://example.com/\u0000",
        "https://example.com/\tx", "https://example.com%0d%0aX-Evil:1/", "https://sho%2ert/"})
    @DisplayName("FR-12, FR-14, FR-15, M-1, M-2, M-3, M-5, M-6: a dangerous URL is rejected and nothing is stored")
    void rejectsDangerousUrls(String url) {
        long before = linkCount();
        assertRejected(create(ALICE, body(url)), "url");
        assertRejected(create(ALICE, body(url, uniqueAlias())), "url");
        assertThat(linkCount()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"api", "actuator", "health", "metrics", "docs", "swagger-ui", "v3", "static", "admin",
        "login", "error", "webjars"})
    @DisplayName("FR-5, M-11: no key can register a reserved word in lower, upper or mixed case")
    void rejectsReservedAliases(String word) {
        String mixed = word.substring(0, 1) + word.substring(1, 2).toUpperCase() + word.substring(2);
        for (String alias : List.of(word, word.toUpperCase(), mixed)) {
            assertRejected(create(ALICE, body(uniqueUrl(), alias)), "alias");
            assertThat(jdbc.sql("SELECT count(*) FROM links WHERE code = :code").param("code", alias)
                    .query(Long.class).single()).isZero();
        }
    }

    @Test
    @DisplayName("FR-36, M-19, M-20, M-22: another key's active, expired and deleted links all look missing and stay intact")
    void hidesOtherKeysLinksInEveryState() {
        String active = newLink(ALICE, uniqueUrl());
        String expired = newLink(ALICE, uniqueUrl());
        expire(expired);
        String deleted = newLink(ALICE, uniqueUrl());
        call("DELETE", "/api/v1/links/" + deleted, ALICE, null);
        for (String[] operation : new String[][] {{"GET", ""}, {"DELETE", ""}, {"GET", "/stats"}}) {
            HttpResponse<String> missing =
                    call(operation[0], "/api/v1/links/no-such-code" + operation[1], BOB, null);
            assertThat(missing.statusCode()).isEqualTo(404);
            for (String code : List.of(active, expired, deleted)) {
                HttpResponse<String> foreign = call(operation[0], "/api/v1/links/" + code + operation[1], BOB, null);
                assertThat(foreign.statusCode()).isEqualTo(404);
                assertThat(withoutPath(foreign)).isEqualTo(withoutPath(missing));
            }
        }
        assertThat(get("/" + active).statusCode()).isEqualTo(302);
        for (String[] state : new String[][] {{active, "active"}, {expired, "expired"}, {deleted, "deleted"}}) {
            assertThat(json(call("GET", "/api/v1/links/" + state[0], ALICE, null)).get("status").stringValue())
                    .isEqualTo(state[1]);
        }
    }

    @Test
    @DisplayName("FR-50, M-29: a revoked key gets 401 from every operation, for its own links and for missing ones")
    void rejectsRevokedKey() {
        String key = "revoked-key-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO api_keys (name, key_hash, created_at) VALUES (:name, :hash, now())")
                .param("name", key.substring(0, 30)).param("hash", Hashes.sha256(key)).update();
        String code = newLink(key, uniqueUrl());
        jdbc.sql("UPDATE api_keys SET revoked_at = now() WHERE key_hash = :hash")
                .param("hash", Hashes.sha256(key)).update();
        for (String rejected : new String[] {key, null, "unknown-key-0123456789abcdef0123456789"}) {
            for (String target : List.of(code, "no-such-code")) {
                for (HttpResponse<String> response : List.of(
                        create(rejected, body(uniqueUrl())),
                        call("GET", "/api/v1/links/" + target, rejected, null),
                        call("DELETE", "/api/v1/links/" + target, rejected, null),
                        stats(rejected, target, ""),
                        stats(rejected, target, "?from=nonsense"))) {
                    assertThat(response.statusCode()).isEqualTo(401);
                    assertThat(problem(response)).isEqualTo("unauthorized");
                }
            }
        }
        assertThat(get("/" + code).statusCode()).isEqualTo(302);
    }

    @Test
    @DisplayName("NFR-1, M-24: after use, no column of any table contains a plaintext key")
    void noTableContainsAKey() {
        String code = json(create(ALICE, body(uniqueUrl()), "Idempotency-Key", UUID.randomUUID().toString()))
                .get("code").stringValue();
        get("/" + code, "X-API-Key", ALICE);
        awaitClicks(code, 1);
        List<String> tables = jdbc.sql("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")
                .query(String.class).list();
        assertThat(tables).contains("api_keys", "links", "idempotency_keys", "click_events");
        for (String table : tables) {
            for (String key : List.of(ALICE, BOB)) {
                // A bytea column is shown in hex, so look for the key in that form too.
                assertThat(jdbc.sql("SELECT count(*) FROM \"" + table + "\" t WHERE strpos(t::text, :key) > 0 "
                                + "OR strpos(t::text, encode(convert_to(:key, 'UTF8'), 'hex')) > 0")
                        .param("key", key).query(Long.class).single()).as(table).isZero();
            }
        }
    }

    @Test
    @DisplayName("FR-45, M-51: a period that is too long is rejected while the click table cannot be read")
    void rejectsLongPeriodWithoutQuery() throws Exception {
        String code = newLink(ALICE, uniqueUrl());
        try (Connection lock = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            lock.setAutoCommit(false);
            lock.createStatement().execute("LOCK TABLE click_events IN ACCESS EXCLUSIVE MODE");
            Instant start = Instant.now();
            assertThat(stats(ALICE, code, "?from=2029-01-01&to=2030-01-02").statusCode()).isEqualTo(400);
            assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(1));

            // Shows that the lock works: a valid period has to wait for it.
            CompletableFuture<HttpResponse<String>> valid =
                    CompletableFuture.supplyAsync(() -> stats(ALICE, code, "?from=2029-01-01&to=2030-01-01"));
            Thread.sleep(500);
            assertThat(valid).isNotDone();
            lock.rollback();
            assertThat(valid.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("FR-54, NFR-4, M-56, M-61: a real 500 reveals no SQL or classes, and logs no URL query")
    void hidesInternalsOfServerErrors(CapturedOutput output) {
        String code = newLink(ALICE, uniqueUrl() + "?token=hush");
        jdbc.sql("ALTER TABLE links RENAME COLUMN url TO url_moved").update();
        try {
            for (HttpResponse<String> response : List.of(
                    get("/" + code),
                    call("GET", "/api/v1/links/" + code, ALICE, null),
                    create(ALICE, body(uniqueUrl() + "?token=hush")))) {
                assertThat(response.statusCode()).isEqualTo(500);
                assertThat(problem(response)).isEqualTo("internal-error");
                assertThat(response.headers().map()).doesNotContainKey("Server");
                assertThat(response.body()).doesNotContainIgnoringCase("exception", "select", "insert", "url_moved",
                        "column", "java", "postgres", "springframework", "at com.");
            }
        } finally {
            jdbc.sql("ALTER TABLE links RENAME COLUMN url_moved TO url").update();
        }
        assertThat(get("/" + code).statusCode()).isEqualTo(302);
        assertThat(output.getAll()).contains("Unexpected error").doesNotContain("hush", ALICE);
    }
}
