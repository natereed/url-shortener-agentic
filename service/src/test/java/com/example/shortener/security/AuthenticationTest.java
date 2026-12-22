package com.example.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AuthenticationTest extends IntegrationTest {

    private static final String UNKNOWN = "unknown-key-0123456789abcdef0123456789";

    @Test
    @DisplayName("FR-50, M-29: every operation needs a valid key, whether or not the code exists")
    void requiresKey() {
        String code = newLink(ALICE, uniqueUrl());
        for (String key : new String[] {null, "", "short", UNKNOWN}) {
            for (HttpResponse<String> response : List.of(
                    create(key, body(uniqueUrl())),
                    create(key, "not json"),
                    call("GET", "/api/v1/links/" + code, key, null),
                    call("GET", "/api/v1/links/no-such-code", key, null),
                    call("DELETE", "/api/v1/links/" + code, key, null),
                    call("GET", "/api/v1/unknown", key, null))) {
                assertThat(response.statusCode()).isEqualTo(401);
                assertThat(problem(response)).isEqualTo("unauthorized");
            }
        }
        assertThat(get("/" + code).statusCode()).isEqualTo(302);
    }

    @Test
    @DisplayName("M-29: path variants never return link data without a key")
    void pathVariants() throws Exception {
        String url = uniqueUrl();
        String code = newLink(ALICE, url);
        for (String path : List.of("/api/v1/links/" + code + "/", "//api/v1/links/" + code, "/api//v1/links/" + code,
                "/api/v1/links//" + code, "/%61pi/v1/links/" + code, "/api/v1/%6cinks/" + code,
                "/api%2Fv1/links/" + code, "/api;x/v1/links/" + code, "/api/v1/links;x/" + code,
                "/api/v1/links/" + code + ";x", "/x/../api/v1/links/" + code, "/api/./v1/links/" + code,
                "/API/v1/links/" + code, "/api/v1/links/" + code + "%00", "/api\\v1\\links\\" + code)) {
            String response = raw("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
            assertThat(response).as(path).matches("(?s)HTTP/1.1 (400|401|404) .*").doesNotContain(url)
                    .contains("application/problem+json", "X-Request-Id:");
        }
    }

    @Test
    @DisplayName("M-27: a key in the query string is not accepted")
    void ignoresQueryKey() {
        HttpResponse<String> response = get("/api/v1/links/no-such-code?X-API-Key=" + ALICE);
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).doesNotContain(ALICE);
    }

    @Test
    @DisplayName("NFR-1, M-24: the database holds only the key's SHA-256 hash")
    void storesOnlyHashes() throws Exception {
        create(ALICE, body(uniqueUrl()));
        byte[] hash = jdbc.sql("SELECT key_hash FROM api_keys WHERE name = 'alice'").query(byte[].class).single();
        assertThat(hash).isEqualTo(MessageDigest.getInstance("SHA-256").digest(ALICE.getBytes()));
        for (String table : List.of("api_keys", "links", "idempotency_keys")) {
            assertThat(jdbc.sql("SELECT count(*) FROM " + table + " t WHERE t::text LIKE :key")
                    .param("key", "%" + ALICE + "%").query(Long.class).single()).isZero();
        }
    }

    @Test
    @DisplayName("M-65: a 401 is counted in the HTTP request metric")
    void counts401() {
        double before = metric401();
        create(UNKNOWN, body(uniqueUrl()));
        assertThat(metric401()).isEqualTo(before + 1);
    }

    private double metric401() {
        return get("/actuator/prometheus").body().lines()
                .filter(line -> line.startsWith("http_server_requests_seconds_count")
                        && line.contains("status=\"401\"") && line.contains("method=\"POST\""))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ')))).sum();
    }
}
