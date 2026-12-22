package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class IdempotencyTest extends IntegrationTest {

    @Autowired
    private IdempotencyCleaner cleaner;

    @Autowired
    private IdempotencyRepository repository;

    private final String idempotencyKey = UUID.randomUUID().toString();

    private HttpResponse<String> createWithKey(String apiKey, String body) {
        return create(apiKey, body, "Idempotency-Key", idempotencyKey);
    }

    @Test
    @DisplayName("FR-17: a retry returns the original status and body, even after deletion")
    void replays() {
        String body = body(uniqueUrl(), uniqueAlias());
        HttpResponse<String> first = createWithKey(ALICE, body);
        call("DELETE", "/api/v1/links/" + json(first).get("code").stringValue(), ALICE, null);
        long before = linkCount();
        HttpResponse<String> second = createWithKey(ALICE, body);
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(second.statusCode()).isEqualTo(201);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(linkCount()).isEqualTo(before);
    }

    @Test
    @DisplayName("FR-17: a retry is replayed after its expiresAt has passed")
    void replaysAfterExpiry() throws Exception {
        String body = """
                {"url": "%s", "expiresAt": "%s"}""".formatted(uniqueUrl(), Instant.now().plusSeconds(1));
        HttpResponse<String> first = createWithKey(ALICE, body);
        assertThat(first.statusCode()).isEqualTo(201);
        Thread.sleep(1_100);
        assertThat(createWithKey(ALICE, body).body()).isEqualTo(first.body());
        assertThat(create(ALICE, body).statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("FR-17: a replay of a 200 is a 200")
    void replaysExisting() {
        String body = body(uniqueUrl());
        create(ALICE, body);
        assertThat(createWithKey(ALICE, body).statusCode()).isEqualTo(200);
        assertThat(createWithKey(ALICE, body).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("FR-17: after the retention period the key is new again")
    void forgetsAfterRetention() {
        createWithKey(ALICE, body(uniqueUrl()));
        expireRecord();
        assertThat(createWithKey(ALICE, body(uniqueUrl())).statusCode()).isEqualTo(201);
        expireRecord();
        cleaner.clean();
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = :key")
                .param("key", idempotencyKey).query(Long.class).single()).isZero();
    }

    @Test
    @DisplayName("T-9: the cleanup job clears a backlog larger than one batch, and keeps unexpired records")
    void cleansBacklogInBatches() {
        int batch = IdempotencyCleaner.BATCH_SIZE;
        createWithKey(ALICE, body(uniqueUrl()));
        insertExpired(3 * batch + 1);

        assertThat(repository.deleteExpired(Instant.now(), batch)).isEqualTo(batch);
        assertThat(expiredCount()).isGreaterThan(2L * batch);

        cleaner.clean();
        assertThat(expiredCount()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = :key")
                .param("key", idempotencyKey).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    @DisplayName("T-9: the cleanup job does not wait for a record that is locked by a create")
    void cleanupSkipsLockedRecords() throws Exception {
        createWithKey(ALICE, body(uniqueUrl()));
        expireRecord();
        insertExpired(10);
        try (Connection other = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                PreparedStatement lock = other.prepareStatement(
                        "SELECT 1 FROM idempotency_keys WHERE idempotency_key = ? FOR UPDATE")) {
            other.setAutoCommit(false);
            lock.setString(1, idempotencyKey);
            lock.execute();
            cleaner.clean();
            assertThat(expiredCount()).isEqualTo(1);
        }
        cleaner.clean();
        assertThat(expiredCount()).isZero();
    }

    private void insertExpired(int count) {
        jdbc.sql("""
                        INSERT INTO idempotency_keys
                            (api_key_id, idempotency_key, request_hash, response_status, response_body, expires_at)
                        SELECT api_keys.id, :prefix || n, decode(repeat('00', 32), 'hex'), 201, '{}',
                            now() - interval '1 minute'
                        FROM api_keys, generate_series(1, :count) n WHERE api_keys.name = 'alice'
                        """)
                .param("prefix", idempotencyKey + "-")
                .param("count", count)
                .update();
    }

    private long expiredCount() {
        return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE expires_at <= now()")
                .query(Long.class).single();
    }

    private void expireRecord() {
        jdbc.sql("UPDATE idempotency_keys SET expires_at = now() - interval '1 second' WHERE idempotency_key = :key")
                .param("key", idempotencyKey).update();
    }

    @Test
    @DisplayName("FR-18: the same key with a different body is a 422, but a failed create does not use up the key")
    void rejectsDifferentBody() {
        assertThat(createWithKey(ALICE, body("nonsense")).statusCode()).isEqualTo(400);
        assertThat(createWithKey(ALICE, body(uniqueUrl())).statusCode()).isEqualTo(201);
        HttpResponse<String> reused = createWithKey(ALICE, body(uniqueUrl()));
        assertThat(reused.statusCode()).isEqualTo(422);
        assertThat(problem(reused)).isEqualTo("idempotency-key-reused");
    }

    @Test
    @DisplayName("FR-19, NFR-19: concurrent retries create one link")
    void concurrentRetries() throws Exception {
        String body = body(uniqueUrl(), uniqueAlias());
        long before = linkCount();
        List<HttpResponse<String>> responses = CreateLinkTest.concurrently(20, () -> createWithKey(ALICE, body));
        assertThat(linkCount()).isEqualTo(before + 1);
        assertThat(responses).filteredOn(r -> r.statusCode() == 201).isNotEmpty()
                .extracting(HttpResponse::body).containsOnly(createWithKey(ALICE, body).body());
        assertThat(responses).filteredOn(r -> r.statusCode() != 201)
                .allMatch(r -> r.statusCode() == 409 && problem(r).equals("idempotency-in-progress"));
    }

    @Test
    @DisplayName("FR-19: a retry while the first request is in progress is a 409")
    void reportsInProgress() throws Exception {
        long alice = jdbc.sql("SELECT id FROM api_keys WHERE name = 'alice'").query(Long.class).single();
        String body = body(uniqueUrl());
        try (Connection other = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                PreparedStatement lock = other.prepareStatement("SELECT pg_advisory_lock(?)")) {
            lock.setLong(1, Hashes.lockId("idempotency", Long.toString(alice), idempotencyKey));
            lock.execute();
            HttpResponse<String> response = createWithKey(ALICE, body);
            assertThat(response.statusCode()).isEqualTo(409);
            assertThat(problem(response)).isEqualTo("idempotency-in-progress");
        }
        assertThat(createWithKey(ALICE, body).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("FR-20, M-23: two API keys can use the same idempotency key")
    void scopesToApiKey() {
        String body = body(uniqueUrl());
        String alice = json(createWithKey(ALICE, body)).get("code").stringValue();
        HttpResponse<String> bob = createWithKey(BOB, body);
        assertThat(bob.statusCode()).isEqualTo(201);
        assertThat(json(bob).get("code").stringValue()).isNotEqualTo(alice);
    }

    @Test
    @DisplayName("FR-55: an invalid Idempotency-Key is a 400 that names the header")
    void rejectsInvalidKey() {
        HttpResponse<String> response = create(ALICE, body(uniqueUrl()), "Idempotency-Key", "x".repeat(256));
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(json(response).get("errors").get(0).get("field").stringValue()).isEqualTo("Idempotency-Key");
    }

    @Test
    @DisplayName("M-66: SQL metacharacters are stored and returned unchanged, and are harmless in a code")
    void sqlMetacharacters() {
        String key = "'; DROP TABLE links;-- " + idempotencyKey;
        String url = uniqueUrl() + "?q='%22;--$1:x";
        HttpResponse<String> first = create(ALICE, body(url), "Idempotency-Key", key);
        assertThat(json(first).get("url").stringValue()).isEqualTo(url);
        assertThat(create(ALICE, body(url), "Idempotency-Key", key).body()).isEqualTo(first.body());
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = :key")
                .param("key", key).query(Long.class).single()).isEqualTo(1);

        long before = linkCount();
        for (String code : List.of("1000'%20OR%20'1'='1", "x%27%3BDROP%20TABLE%20links%3B--", "1000';--")) {
            assertThat(problem(get("/" + code))).isEqualTo("link-not-found");
            assertThat(problem(call("GET", "/api/v1/links/" + code, ALICE, null))).isEqualTo("link-not-found");
            assertThat(problem(call("DELETE", "/api/v1/links/" + code, ALICE, null))).isEqualTo("link-not-found");
        }
        assertThat(linkCount()).isEqualTo(before);
    }
}
