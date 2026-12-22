package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** The main journeys from end to end, using only the HTTP API, as a client and its visitors would. */
@TestPropertySource(properties = "shortener.trusted-proxies=127.0.0.0/8,::1")
class LinkJourneyTest extends IntegrationTest {

    private HttpResponse<String> visit(String code, String ip, String agent, String referrer) {
        return referrer == null
                ? get("/" + code, "X-Forwarded-For", ip, "User-Agent", agent)
                : get("/" + code, "X-Forwarded-For", ip, "User-Agent", agent, "Referer", referrer);
    }

    private JsonNode details(String code) {
        HttpResponse<String> response = call("GET", "/api/v1/links/" + code, ALICE, null);
        assertThat(response.statusCode()).isEqualTo(200);
        return json(response);
    }

    /** Reads statistics until they show the clicks, for at most the five seconds that NFR-23 allows. */
    private JsonNode statsWithClicks(String code, int clicks) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(5);
        while (true) {
            HttpResponse<String> response = stats(ALICE, code, "");
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode stats = json(response);
            if (stats.get("totalClicks").intValue() >= clicks || Instant.now().isAfter(deadline)) {
                assertThat(stats.get("totalClicks").intValue()).isEqualTo(clicks);
                return stats;
            }
            Thread.sleep(50);
        }
    }

    @Test
    @DisplayName("Journey create, redirect, stats, delete: FR-1, FR-2, FR-3, FR-17, FR-26, FR-29, FR-30, FR-31, FR-32, "
            + "FR-33, FR-42, FR-44, FR-46, FR-47, FR-48, FR-49")
    void createFollowMeasureDelete() throws Exception {
        String alias = uniqueAlias();
        String url = uniqueUrl() + "?campaign=spring#offers";
        String retryKey = UUID.randomUUID().toString();
        HttpResponse<String> created = create(ALICE, body(url, alias), "Idempotency-Key", retryKey);
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(json(created).get("shortUrl").stringValue()).isEqualTo(BASE_URL + "/" + alias);
        HttpResponse<String> retried = create(ALICE, body(url, alias), "Idempotency-Key", retryKey);
        assertThat(retried.statusCode()).isEqualTo(201);
        assertThat(retried.body()).isEqualTo(created.body());

        for (HttpResponse<String> redirect : List.of(
                visit(alias, "192.0.2.1", "phone", "https://News.example/today?id=7"),
                visit(alias, "192.0.2.1", "phone", "https://news.example/"),
                visit(alias, "192.0.2.1", "laptop", null),
                visit(alias, "192.0.2.2", "phone", "https://blog.example/"))) {
            assertThat(redirect.statusCode()).isEqualTo(302);
            assertThat(redirect.headers().allValues("Location")).containsExactly(url);
            assertThat(redirect.headers().allValues("Cache-Control")).containsExactly("no-store");
        }

        JsonNode stats = statsWithClicks(alias, 4);
        assertThat(stats.get("uniqueVisitors").intValue()).isEqualTo(3);
        assertThat(stats.get("directClicks").intValue()).isEqualTo(1);
        assertThat(stats.get("topReferrers")).isEqualTo(JSON.readTree("""
                [{"host": "news.example", "clicks": 2}, {"host": "blog.example", "clicks": 1}]"""));
        assertThat(stats.get("clicksPerDay")).hasSize(30);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        assertThat(LocalDate.parse(stats.get("to").stringValue())).isBetween(today.minusDays(1), today);

        assertThat(details(alias).get("status").stringValue()).isEqualTo("active");
        assertThat(call("DELETE", "/api/v1/links/" + alias, ALICE, null).statusCode()).isEqualTo(204);
        assertThat(problem(visit(alias, "192.0.2.3", "phone", null))).isEqualTo("link-gone");
        assertThat(details(alias).get("status").stringValue()).isEqualTo("deleted");
        assertThat(details(alias).get("url").stringValue()).isEqualTo(url);
        assertThat(statsWithClicks(alias, 4).get("uniqueVisitors").intValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("Journey expire: FR-7, FR-10, FR-11, FR-28, FR-32, FR-37, FR-49: a link stops working when its time comes")
    void expiresByItself() throws Exception {
        String url = uniqueUrl();
        Instant expiry = Instant.now().plusSeconds(3);
        String request = JSON.writeValueAsString(Map.of("url", url, "expiresAt", expiry.toString()));
        String code = json(create(ALICE, request)).get("code").stringValue();
        assertThat(get("/" + code).statusCode()).isEqualTo(302);
        assertThat(details(code).get("status").stringValue()).isEqualTo("active");
        HttpResponse<String> duplicate = create(ALICE, body(url));
        assertThat(duplicate.statusCode()).isEqualTo(200);
        assertThat(json(duplicate).get("code").stringValue()).isEqualTo(code);

        Thread.sleep(Duration.between(Instant.now(), expiry).plusMillis(50));
        HttpResponse<String> gone = get("/" + code);
        assertThat(gone.statusCode()).isEqualTo(410);
        assertThat(gone.headers().firstValue("Location")).isEmpty();
        assertThat(details(code).get("status").stringValue()).isEqualTo("expired");
        statsWithClicks(code, 1);

        String successor = newLink(ALICE, url);
        assertThat(successor).isNotEqualTo(code);
        assertThat(get("/" + successor).statusCode()).isEqualTo(302);
        assertThat(get("/" + code).statusCode()).isEqualTo(410);
    }
}
