package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.Socket;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** The tests send from a trusted proxy, so that they can act as several clients. */
@TestPropertySource(properties = {
    "shortener.trusted-proxies=127.0.0.0/8,::1",
    "shortener.rate-limit.api-key-per-minute=6",
    "shortener.rate-limit.redirect-per-minute=6",
    "server.tomcat.connection-timeout=1s"})
class RateLimitTest extends IntegrationTest {

    private HttpResponse<String> follow(String path, String clientIp) {
        return get(path, "X-Forwarded-For", clientIp);
    }

    private static void assertLimited(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(problem(response)).isEqualTo("rate-limited");
        assertThat(Integer.parseInt(response.headers().firstValue("Retry-After").orElseThrow())).isBetween(1, 60);
    }

    @Test
    @DisplayName("FR-52, M-34: all of a key's operations share one limit, and other keys are unaffected")
    void limitsApiKeys() {
        for (int i = 0; i < 2; i++) {
            assertThat(create(ALICE, "{}").statusCode()).isEqualTo(400);
            assertThat(call("GET", "/api/v1/links/no-such-code", ALICE, null).statusCode()).isEqualTo(404);
            assertThat(call("DELETE", "/api/v1/links/no-such-code", ALICE, null).statusCode()).isEqualTo(404);
        }
        assertLimited(create(ALICE, "{}"));
        assertLimited(call("GET", "/api/v1/links/no-such-code", ALICE, null));
        assertLimited(call("DELETE", "/api/v1/links/no-such-code", ALICE, null));
        assertLimited(stats(ALICE, "no-such-code", ""));
        assertThat(create(BOB, "{}").statusCode()).isEqualTo(400);
        assertThat(get("/actuator/prometheus").body())
                .contains("shortener_rate_limited_total{limiter=\"api_key\"} 4.0");
    }

    @Test
    @DisplayName("FR-53, M-16, M-31, M-33: 404s and 410s use up a client's limit, and other clients are unaffected")
    void limitsClients() {
        String code = newLink(BOB, uniqueUrl());
        String gone = newLink(BOB, uniqueUrl());
        expire(gone);
        String client = "192.0.2.10";
        assertThat(follow("/" + code, client).statusCode()).isEqualTo(302);
        assertThat(follow("/" + gone, client).statusCode()).isEqualTo(410);
        assertThat(follow("/no-such-code", client).statusCode()).isEqualTo(404);
        assertThat(follow("/x", client).statusCode()).isEqualTo(404);
        assertThat(follow("/a%0d%0ab", "1.1.1.1, " + client).statusCode()).isEqualTo(404);
        assertThat(follow("/a.b", "2.2.2.2, " + client).statusCode()).isEqualTo(404);
        recorder.clicks.clear();
        assertLimited(follow("/" + code, client));
        assertThat(recorder.clicks).isEmpty();
        assertThat(follow("/" + code, "192.0.2.11").statusCode()).isEqualTo(302);
        assertThat(follow("/actuator/health", client).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("M-48: an incomplete request is closed after the connection timeout")
    void closesSlowConnections() throws Exception {
        Instant start = Instant.now();
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write("GET /1000 HTTP/1.1\r\nHost: local".getBytes());
            socket.getInputStream().readAllBytes();
        }
        assertThat(Duration.between(start, Instant.now())).isBetween(Duration.ofMillis(500), Duration.ofSeconds(8));
    }
}
