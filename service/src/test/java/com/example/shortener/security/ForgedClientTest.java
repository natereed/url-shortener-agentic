package com.example.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/** Low limits and no trusted proxy, so every request comes from the loopback address. */
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
    "shortener.rate-limit.api-key-per-minute=4",
    "shortener.rate-limit.redirect-per-minute=5",
    "shortener.database.pool-size=5"})
class ForgedClientTest extends IntegrationTest {

    private static void assertLimited(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(problem(response)).isEqualTo("rate-limited");
        assertThat(Integer.parseInt(response.headers().firstValue("Retry-After").orElseThrow())).isBetween(1, 60);
    }

    @Test
    @DisplayName("FR-53, NFR-6, M-32: a new X-Forwarded-For on every request does not avoid the redirect limit")
    void forgedAddressesShareOneLimit() {
        String code = newLink(ALICE, uniqueUrl());
        for (int i = 1; i <= 5; i++) {
            assertThat(get("/" + code, "X-Forwarded-For", "192.0.2." + i).statusCode()).isEqualTo(302);
        }
        for (int i = 6; i <= 10; i++) {
            assertLimited(get("/" + code, "X-Forwarded-For", "192.0.2." + i, "Forwarded", "for=192.0.2." + i,
                    "X-Real-IP", "192.0.2." + i));
        }
    }

    @Test
    @DisplayName("FR-52, NFR-1, M-26, M-34: a rate-limited key appears in no response, log line or metric")
    void limitedKeyIsNotLeaked(CapturedOutput output) {
        StringBuilder responses = new StringBuilder();
        responses.append(create(BOB, body(uniqueUrl())).body());
        responses.append(create(BOB, "{}").body());
        responses.append(call("GET", "/api/v1/links/no-such-code", BOB, null).body());
        responses.append(stats(BOB, "no-such-code", "").body());
        for (HttpResponse<String> limited : new HttpResponse[] {
            create(BOB, body(uniqueUrl())), call("GET", "/api/v1/links/no-such-code", BOB, null),
            call("DELETE", "/api/v1/links/no-such-code", BOB, null), stats(BOB, "no-such-code", "")}) {
            assertLimited(limited);
            responses.append(limited.body()).append(limited.headers().map());
        }
        assertThat(responses.toString()).doesNotContain(BOB);
        assertThat(output.getAll()).contains("Link created").doesNotContain(BOB);
        assertThat(get("/actuator/prometheus").body())
                .contains("shortener_rate_limited_total{limiter=\"api_key\"}").doesNotContain(BOB);
    }
}
