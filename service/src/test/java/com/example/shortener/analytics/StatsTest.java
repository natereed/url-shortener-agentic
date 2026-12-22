package com.example.shortener.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "shortener.trusted-proxies=127.0.0.0/8,::1")
class StatsTest extends IntegrationTest {

    private void click(String code, String time, String host, long visitor) {
        jdbc.sql("""
                        INSERT INTO click_events (link_id, clicked_at, referrer_host, visitor_hash)
                        SELECT id, :time, :host, :visitor FROM links WHERE code = :code
                        """)
                .param("time", OffsetDateTime.parse(time)).param("host", host).param("visitor", visitor)
                .param("code", code).update();
    }

    private JsonNode ok(String code, String query) {
        HttpResponse<String> response = stats(ALICE, code, query);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        return json(response);
    }

    /** Holds a lock that blocks every use of the table, as a very slow database would. */
    private static Connection lockClicks() throws SQLException {
        Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        connection.createStatement().execute("LOCK TABLE click_events IN ACCESS EXCLUSIVE MODE");
        return connection;
    }

    @Test
    @DisplayName("FR-37, FR-42, NFR-23, NFR-30, M-39, M-41: clicks show up within 5 seconds")
    void fullFlow() {
        String code = newLink(ALICE, uniqueUrl());
        String referrer = "https://user:pw@News.Example.org/story?id=1";
        Instant start = Instant.now();
        get("/" + code, "User-Agent", "one", "X-Forwarded-For", "192.0.2.1", "Referer", referrer);
        get("/" + code, "User-Agent", "one", "X-Forwarded-For", "192.0.2.1");
        get("/" + code, "User-Agent", "two", "X-Forwarded-For", "192.0.2.1", "Referer", referrer);
        get("/" + code, "User-Agent", "one", "X-Forwarded-For", "192.0.2.2", "Referer", "https://other.example/");
        awaitClicks(code, 4);
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(5));

        JsonNode stats = ok(code, "");
        assertThat(stats.propertyNames()).containsExactlyInAnyOrder("code", "from", "to", "totalClicks",
                "uniqueVisitors", "clicksPerDay", "topReferrers", "directClicks");
        assertThat(stats.get("code").stringValue()).isEqualTo(code);
        assertThat(stats.get("totalClicks").intValue()).isEqualTo(4);
        assertThat(stats.get("uniqueVisitors").intValue()).isEqualTo(3);
        assertThat(stats.get("directClicks").intValue()).isEqualTo(1);
        assertThat(stats.get("topReferrers")).isEqualTo(JSON.readTree("""
                [{"host": "news.example.org", "clicks": 2}, {"host": "other.example", "clicks": 1}]"""));
        String metrics = get("/actuator/prometheus").body();
        assertThat(metrics).contains("shortener_click_queue_depth", "shortener_clicks_written_total",
                "shortener_clicks_dropped_total{reason=\"queue_full\"}",
                "shortener_clicks_dropped_total{reason=\"insert_failed\"}",
                "shortener_clicks_dropped_total{reason=\"shutdown\"}");
    }

    @Test
    @DisplayName("FR-43, FR-46, FR-48: UTC days, both inclusive, limit every figure, and empty days are listed")
    void limitsPeriod() {
        String code = newLink(ALICE, uniqueUrl());
        click(code, "2029-12-31T23:59:59.999999Z", "before.example", 1);
        click(code, "2030-01-01T00:00:00Z", "a.example", 2);
        click(code, "2030-01-01T12:00:00Z", null, 3);
        click(code, "2030-01-04T01:00:00+02:00", "a.example", 2);
        click(code, "2030-01-03T23:59:59.999999Z", null, -4);
        click(code, "2030-01-04T00:00:00Z", "after.example", 5);
        click(newLink(ALICE, uniqueUrl()), "2030-01-02T00:00:00Z", null, 6);
        assertThat(ok(code, "?from=2030-01-01&to=2030-01-03")).isEqualTo(JSON.readTree("""
                {"code": "%s", "from": "2030-01-01", "to": "2030-01-03", "totalClicks": 4, "uniqueVisitors": 3,
                 "clicksPerDay": [{"date": "2030-01-01", "clicks": 2}, {"date": "2030-01-02", "clicks": 0},
                                  {"date": "2030-01-03", "clicks": 2}],
                 "topReferrers": [{"host": "a.example", "clicks": 2}], "directClicks": 2}""".formatted(code)));
    }

    @Test
    @DisplayName("FR-47: the ten hosts with the most clicks are listed, highest first, apart from direct clicks")
    void topReferrers() {
        String code = newLink(ALICE, uniqueUrl());
        for (int host = 1; host <= 12; host++) {
            for (int i = 0; i < Math.max(host, 3); i++) {
                click(code, "2030-01-01T00:00:00Z", "h%02d.example".formatted(host), i);
            }
        }
        click(code, "2030-01-01T00:00:00Z", null, 0);
        JsonNode stats = ok(code, "?from=2030-01-01&to=2030-01-01");
        assertThat(StreamSupport.stream(stats.get("topReferrers").spliterator(), false)
                .map(entry -> entry.get("host").stringValue() + " " + entry.get("clicks").intValue()))
                .containsExactly("h12.example 12", "h11.example 11", "h10.example 10", "h09.example 9",
                        "h08.example 8", "h07.example 7", "h06.example 6", "h05.example 5", "h04.example 4",
                        "h01.example 3");
        assertThat(stats.get("directClicks").intValue()).isEqualTo(1);
        assertThat(stats.get("totalClicks").intValue()).isEqualTo(82);
    }

    @Test
    @DisplayName("FR-44, FR-46: the default period is the last 30 days, and a link without clicks has zeros")
    void defaults() {
        String code = newLink(ALICE, uniqueUrl());
        JsonNode stats = ok(code, "");
        LocalDate to = LocalDate.parse(stats.get("to").stringValue());
        assertThat(to).isBetween(LocalDate.now(ZoneOffset.UTC).minusDays(1), LocalDate.now(ZoneOffset.UTC));
        assertThat(stats.get("from").stringValue()).isEqualTo(to.minusDays(29).toString());
        assertThat(stats.get("clicksPerDay")).hasSize(30);
        assertThat(stats.get("topReferrers")).isEmpty();
        for (String figure : List.of("totalClicks", "uniqueVisitors", "directClicks")) {
            assertThat(stats.get(figure).intValue()).as(figure).isZero();
        }
        assertThat(ok(code, "?from=2028-01-01&to=2028-12-31").get("clicksPerDay")).hasSize(366);
        assertThat(ok(code, "?from=9999-12-31&to=9999-12-31").get("totalClicks").intValue()).isZero();
        assertThat(ok(code, "?to=0001-01-01").get("clicksPerDay")).hasSize(30);
    }

    @Test
    @DisplayName("FR-45, M-21, M-51: an invalid period is the same 400 for an own, a foreign and a missing link")
    void rejectsInvalidPeriods() {
        String own = newLink(BOB, uniqueUrl());
        String foreign = newLink(ALICE, uniqueUrl());
        for (String query : List.of("?from=yesterday", "?from=", "?to=2030-02-30", "?from=2030-01-02&to=2030-01-01",
                "?from=2029-01-01&to=2030-01-02", "?from=2030-01-01&from=2030-01-02",
                "?from=2030-01-01'%20OR%201=1")) {
            HttpResponse<String> response = stats(BOB, own, query);
            assertThat(response.statusCode()).as(query).isEqualTo(400);
            assertThat(problem(response)).isEqualTo("validation-error");
            assertThat(json(response).get("errors")).hasSize(1);
            assertThat(withoutPath(stats(BOB, foreign, query))).isEqualTo(withoutPath(response));
            assertThat(withoutPath(stats(BOB, "no-such-code", query))).isEqualTo(withoutPath(response));
        }
    }

    @Test
    @DisplayName("FR-35, FR-36, FR-50, M-20: only the owner sees statistics, and another key's link looks missing")
    void hidesOtherOwners() {
        String code = newLink(ALICE, uniqueUrl());
        assertThat(stats(null, code, "").statusCode()).isEqualTo(401);
        HttpResponse<String> foreign = stats(BOB, code, "");
        HttpResponse<String> missing = stats(BOB, "no-such-code", "");
        assertThat(foreign.statusCode()).isEqualTo(404);
        assertThat(problem(foreign)).isEqualTo("link-not-found");
        assertThat(withoutPath(foreign)).isEqualTo(withoutPath(missing));
        assertThat(foreign.headers().map().keySet()).isEqualTo(missing.headers().map().keySet());
        assertThat(stats(BOB, "x", "").statusCode()).isEqualTo(404);
    }

    private static JsonNode withoutPath(HttpResponse<String> response) {
        ObjectNode body = (ObjectNode) json(response);
        body.remove("instance");
        return body;
    }

    @Test
    @DisplayName("FR-49, NFR-18, M-37: statistics outlive the link, and HEAD, 404 and 410 add no clicks")
    void outlivesLink() {
        String code = newLink(ALICE, uniqueUrl());
        get("/" + code);
        call("HEAD", "/" + code, null, null);
        expire(code);
        get("/" + code);
        assertThat(ok(code, "").get("code").stringValue()).isEqualTo(code);
        call("DELETE", "/api/v1/links/" + code, ALICE, null);
        get("/" + code);
        get("/no-such-code");
        // Clicks are written in order, so once this one is stored, any earlier one is too.
        String later = newLink(ALICE, uniqueUrl());
        get("/" + later);
        awaitClicks(later, 1);
        assertThat(ok(code, "").get("totalClicks").intValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("M-40: an invalid referrer counts as a direct click and does not affect other clicks")
    void storesPoisonedReferrers() {
        String code = newLink(ALICE, uniqueUrl());
        List<String> invalid = List.of("https://" + "a.".repeat(200) + "com/", "https://<script>/", "not a url");
        for (String referrer : invalid) {
            get("/" + code, "Referer", referrer);
        }
        get("/" + code, "Referer", "https://good.example/");
        awaitClicks(code, 4);
        JsonNode stats = ok(code, "");
        assertThat(stats.get("directClicks").intValue()).isEqualTo(3);
        assertThat(stats.at("/topReferrers/0/host").stringValue()).isEqualTo("good.example");
    }

    @Test
    @DisplayName("FR-40, NFR-9, NFR-10, M-55, M-60: only a host and a hash are kept, and the hash is private")
    void keepsNoPersonalData(CapturedOutput output) {
        String code = newLink(ALICE, uniqueUrl());
        get("/" + code, "User-Agent", "agent-hush", "X-Forwarded-For", "192.0.2.99",
                "Referer", "https://ref.example/hush?hush=1");
        awaitClicks(code, 1);
        String row = jdbc.sql("""
                        SELECT CAST(row_to_json(c) AS text) FROM click_events c
                        WHERE link_id = (SELECT id FROM links WHERE code = :code)
                        """).param("code", code).query(String.class).single();
        JsonNode click = JSON.readTree(row);
        assertThat(click.propertyNames()).containsExactlyInAnyOrder(
                "id", "link_id", "clicked_at", "referrer_host", "visitor_hash");
        String hash = click.get("visitor_hash").asString();
        String body = stats(ALICE, code, "").body();
        assertThat(body).doesNotContain(hash);
        for (String text : List.of(row, body, output.getAll(), get("/actuator/prometheus").body())) {
            assertThat(text).doesNotContain("hush", "192.0.2.99");
        }
    }

    @Test
    @DisplayName("NFR-12, M-52: a blocked click table stops no redirects, and a key gets two permits")
    void slowDatabase() throws Exception {
        String code = newLink(ALICE, uniqueUrl());
        String bobs = newLink(BOB, uniqueUrl());
        List<HttpResponse<String>> alices = new ArrayList<>();
        HttpResponse<String> bobResponse;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> requests = new ArrayList<>();
            Future<HttpResponse<String>> bob;
            try (Connection lock = lockClicks()) {
                for (int i = 0; i < 3; i++) {
                    requests.add(executor.submit(() -> stats(ALICE, code, "")));
                }
                for (int i = 0; i < 20; i++) {
                    Instant start = Instant.now();
                    assertThat(get("/" + code).statusCode()).isEqualTo(302);
                    assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(1));
                }
                // One of the three gives up waiting for a permit after a second. The other two hold theirs.
                Instant deadline = Instant.now().plusSeconds(4);
                while (requests.stream().noneMatch(Future::isDone) && Instant.now().isBefore(deadline)) {
                    Thread.sleep(20);
                }
                assertThat(requests).filteredOn(Future::isDone).hasSize(1);
                bob = executor.submit(() -> stats(BOB, bobs, ""));
                Thread.sleep(100);
                lock.rollback();
            }
            for (Future<HttpResponse<String>> request : requests) {
                alices.add(request.get());
            }
            bobResponse = bob.get();
        }
        assertThat(alices).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 200, 503);
        assertThat(alices).filteredOn(response -> response.statusCode() == 503).singleElement()
                .satisfies(response -> {
                    assertThat(problem(response)).isEqualTo("service-unavailable");
                    assertThat(response.headers().firstValue("Retry-After")).isPresent();
                });
        assertThat(bobResponse.statusCode()).isEqualTo(200);
        awaitClicks(code, 20);
    }

    @Test
    @DisplayName("FR-40: the statistics index covers the queries, and the table is vacuumed after few inserts")
    void schema() {
        assertThat(jdbc.sql("SELECT indexdef FROM pg_indexes WHERE indexname = 'click_events_stats_idx'")
                .query(String.class).single())
                .contains("(link_id, clicked_at) INCLUDE (referrer_host, visitor_hash)");
        assertThat(jdbc.sql("SELECT array_to_string(reloptions, ',') FROM pg_class WHERE relname = 'click_events'")
                .query(String.class).single()).isEqualTo("autovacuum_vacuum_insert_scale_factor=0.02");
    }
}
