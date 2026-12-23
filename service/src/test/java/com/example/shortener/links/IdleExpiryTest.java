package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import com.example.shortener.TestClock;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** Links with idle expiry, over HTTP, with a clock that the tests move and a visit store that they can break. */
@DirtiesContext
@Import(IdleExpiryTest.Controls.class)
@TestPropertySource(properties = "shortener.database.pool-size=5")
class IdleExpiryTest extends IntegrationTest {

    private static final Duration GRACE = Duration.ofMinutes(10);
    private static final Duration MONTH = Duration.ofDays(30);
    private static final Duration MICRO = Duration.of(1, ChronoUnit.MICROS);

    @TestConfiguration(proxyBeanMethods = false)
    static class Controls {
        volatile boolean storeFails;

        @Bean
        @Primary
        TestClock testClock() {
            return new TestClock();
        }

        @Bean
        @Primary
        VisitStore breakableStore(@Qualifier("jdbcVisitStore") VisitStore real) {
            return visits -> {
                if (storeFails) {
                    throw new IllegalStateException("store failure");
                }
                return real.store(visits);
            };
        }
    }

    @Autowired
    private Controls controls;
    @Autowired
    private TestClock clock;
    @Autowired
    private VisitWriter writer;
    @Autowired
    @Qualifier("jdbcVisitStore")
    private VisitStore store;

    private Instant start;

    @BeforeEach
    void setClock() {
        start = Instant.now().truncatedTo(ChronoUnit.MICROS);
        clock.set(start);
    }

    @AfterEach
    void repair() {
        recorder.failing = false;
        controls.storeFails = false;
        writer.storeWaiting();
    }

    private static String idleBody(String url, String days) {
        return "{\"url\": \"%s\", \"idleExpiryDays\": %s}".formatted(url, days);
    }

    private String idleLink(String url) {
        HttpResponse<String> response = create(ALICE, idleBody(url, "30"));
        assertThat(response.statusCode()).isEqualTo(201);
        return json(response).get("code").stringValue();
    }

    private JsonNode details(String code) {
        return json(call("GET", "/api/v1/links/" + code, ALICE, null));
    }

    private Instant deadline(String code) {
        return Instant.parse(details(code).get("idleExpiresAt").stringValue());
    }

    private void visit(String code) {
        assertThat(get("/" + code).statusCode()).isEqualTo(302);
    }

    private void at(Instant time) {
        clock.set(time);
    }

    private long id(String code) {
        return jdbc.sql("SELECT id FROM links WHERE code = :code").param("code", code).query(Long.class).single();
    }

    /** Asserts that the redirect, the details and the duplicate check agree. */
    private void assertActive(String code, String url) {
        assertThat(call("HEAD", "/" + code, null, null).statusCode()).isEqualTo(302);
        assertThat(details(code).get("status").stringValue()).isEqualTo("active");
        HttpResponse<String> duplicate = create(ALICE, body(url));
        assertThat(duplicate.statusCode()).isEqualTo(200);
        assertThat(json(duplicate).get("code").stringValue()).isEqualTo(code);
    }

    private void assertExpired(String code) {
        HttpResponse<String> response = get("/" + code);
        assertThat(response.statusCode()).isEqualTo(410);
        assertThat(problem(response)).isEqualTo("link-gone");
        assertThat(details(code).get("status").stringValue()).isEqualTo("expired");
    }

    @ParameterizedTest
    @CsvSource({"1, 1", "30, 30", "365, 365", "30.0, 30", "3e1, 30"})
    @DisplayName("CR-8, R-12, CR-14, CR-24, CR-26: an idle link shows its setting and its first deadline")
    void creates(String submitted, int days) {
        for (String alias : new String[] {null, uniqueAlias()}) {
            HttpResponse<String> response = create(ALICE, """
                    {"url": "%s", "alias": %s, "idleExpiryDays": %s}""".formatted(
                    uniqueUrl(), alias == null ? null : "\"" + alias + "\"", submitted));
            assertThat(response.statusCode()).isEqualTo(201);
            JsonNode link = json(response);
            assertThat(link.get("idleExpiryDays").toString()).isEqualTo(Integer.toString(days));
            assertThat(link.get("idleExpiresAt").stringValue())
                    .isEqualTo(start.plus(Duration.ofDays(days)).toString());
            assertThat(link.get("expiresAt").isNull()).isTrue();
            JsonNode details = details(link.get("code").stringValue());
            assertThat(details.get("idleExpiresAt")).isEqualTo(link.get("idleExpiresAt"));
            assertThat(details.get("idleExpiryDays")).isEqualTo(link.get("idleExpiryDays"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "366", "1.5", "0.5", "1e999999999", "1e-999999999", "365.00000000000000001",
        "99999999999999999999999", "\"30\"", "\"\"", "true", "[]", "{}"})
    @DisplayName("CR-9, R-12: anything but a whole number from 1 to 365 is a 400 that names the field")
    void rejects(String days) {
        HttpResponse<String> response = create(ALICE, idleBody(uniqueUrl(), days));
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(problem(response)).isEqualTo("validation-error");
        assertThat(json(response).get("errors").findValuesAsString("field")).containsExactly("idleExpiryDays");
    }

    @Test
    @DisplayName("CR-9: an invalid idleExpiryDays is reported together with the other fields")
    void reportsAllFields() {
        HttpResponse<String> response = create(ALICE,
                "{\"url\": \"x\", \"alias\": \"a\", \"expiresAt\": 1, \"idleExpiryDays\": 0}");
        assertThat(json(response).get("errors").findValuesAsString("field"))
                .containsExactly("url", "alias", "expiresAt", "idleExpiryDays");
    }

    @Test
    @DisplayName("CR-10, CR-27, R-12: without idleExpiryDays a link has the fields of 1.0, stores no visits and never idles out")
    void withoutIdleExpiry() {
        String url = uniqueUrl();
        HttpResponse<String> created = create(ALICE, idleBody(url, "null"));
        assertThat(json(created).propertyNames())
                .containsExactlyInAnyOrder("code", "shortUrl", "url", "createdAt", "expiresAt");
        String code = json(created).get("code").stringValue();
        visit(code);
        writer.storeWaiting();
        assertThat(lastVisit(code)).isNull();
        clock.advance(Duration.ofDays(4000));
        assertActive(code, url);
        assertThat(details(code).propertyNames())
                .containsExactlyInAnyOrder("code", "shortUrl", "url", "createdAt", "expiresAt", "status");
    }

    private OffsetDateTime lastVisit(String code) {
        return jdbc.sql("SELECT last_visited_at FROM links WHERE code = :code").param("code", code)
                .query((rs, row) -> rs.getObject(1, OffsetDateTime.class)).list().getFirst();
    }

    @Test
    @DisplayName("CR-6, CR-17, CR-22, CR-25: an idle link is active to the end of the grace period and expired from then on")
    void expires() {
        String url = uniqueUrl();
        String code = idleLink(url);
        Instant stop = start.plus(MONTH).plus(GRACE);
        at(stop.minus(MICRO));
        assertActive(code, url);
        assertThat(deadline(code)).as("excludes the grace period").isEqualTo(start.plus(MONTH));

        at(stop);
        assertExpired(code);
        assertThat(stats(ALICE, code, "").statusCode()).isEqualTo(200);
        assertThat(newLink(ALICE, url)).isNotEqualTo(code);
        assertThat(create(BOB, body(url, code)).statusCode()).as("the code stays taken").isEqualTo(409);
        assertThat(call("DELETE", "/api/v1/links/" + code, ALICE, null).statusCode()).isEqualTo(204);
        assertThat(details(code).get("status").stringValue()).isEqualTo("deleted");
    }

    @Test
    @DisplayName("CR-15, CR-17, CR-23: each GET restarts the period, also during the grace period")
    void visitsRestartThePeriod() {
        String url = uniqueUrl();
        String code = idleLink(url);
        Instant first = start.plus(Duration.ofDays(20));
        at(first);
        visit(code);
        writer.storeWaiting();
        assertThat(deadline(code)).isEqualTo(first.plus(MONTH));

        Instant second = first.plus(MONTH).plus(Duration.ofMinutes(5));
        at(second);
        visit(code);
        writer.storeWaiting();
        assertThat(deadline(code)).isEqualTo(second.plus(MONTH));
        at(second.plus(MONTH));
        assertActive(code, url);
        at(second.plus(MONTH).plus(GRACE));
        assertExpired(code);
    }

    @Test
    @DisplayName("CR-15: HEAD, details, statistics and duplicate creates are not visits")
    void otherRequestsAreNotVisits() {
        String url = uniqueUrl();
        String code = idleLink(url);
        clock.advance(Duration.ofDays(1));
        assertActive(code, url);
        stats(ALICE, code, "");
        writer.storeWaiting();
        assertThat(deadline(code)).isEqualTo(start.plus(MONTH));
    }

    @Test
    @DisplayName("CR-29: a visit counts even if recording its click fails")
    void countsWithoutClick() {
        String code = idleLink(uniqueUrl());
        clock.advance(Duration.ofDays(1));
        recorder.failing = true;
        visit(code);
        writer.storeWaiting();
        assertThat(deadline(code)).isEqualTo(start.plus(Duration.ofDays(31)));
        assertThat(storedClicks(code)).isZero();
    }

    @Test
    @DisplayName("CR-28, CR-30, R-6: a link in use survives when visits cannot be stored for most of the grace period")
    void survivesLateWrites() {
        String url = uniqueUrl();
        String code = idleLink(url);
        Instant visited = start.plus(MONTH).minusSeconds(1);
        at(visited);
        controls.storeFails = true;
        visit(code);
        writer.storeWaiting();
        assertThat(lastVisit(code)).isNull();

        at(start.plus(MONTH).plus(GRACE).minus(JdbcVisitStore.MARGIN).minus(MICRO));
        controls.storeFails = false;
        writer.storeWaiting();
        assertThat(deadline(code)).isEqualTo(visited.plus(MONTH));
        clock.advance(GRACE);
        assertActive(code, url);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 5})
    @DisplayName("CR-20, CR-21, R-5: a visit stored after the stop time, or just before it, does not revive the link")
    void doesNotRevive(long secondsBeforeStop) {
        String url = uniqueUrl();
        String code = idleLink(url);
        Instant stop = start.plus(MONTH).plus(GRACE);
        at(stop.minusSeconds(30));
        controls.storeFails = true;
        visit(code);
        at(stop.minusSeconds(secondsBeforeStop));
        controls.storeFails = false;
        writer.storeWaiting();
        assertThat(lastVisit(code)).isNull();

        at(stop);
        assertExpired(code);
        String replacement = newLink(ALICE, url);
        writer.storeWaiting();
        assertExpired(code);
        assertActive(replacement, url);
    }

    @Test
    @DisplayName("CR-19, CR-24: a fixed expiry wins if it is earlier, has no grace period and is never moved")
    void fixedExpiryWins() {
        String url = uniqueUrl();
        Instant expiry = start.plus(Duration.ofDays(40));
        String code = json(create(ALICE, """
                {"url": "%s", "expiresAt": "%s", "idleExpiryDays": 30}""".formatted(url, expiry)))
                .get("code").stringValue();
        assertThat(deadline(code)).isEqualTo(start.plus(MONTH));
        clock.advance(Duration.ofDays(20));
        visit(code);
        writer.storeWaiting();
        assertThat(deadline(code)).isEqualTo(expiry);
        assertThat(details(code).get("expiresAt").stringValue()).isEqualTo(expiry.toString());
        at(expiry.minus(MICRO));
        assertActive(code, url);
        at(expiry);
        assertExpired(code);
    }

    @Test
    @DisplayName("CR-13, CR-26: a duplicate returns the existing link with its own idle setting, whatever was asked for")
    void duplicateKeepsSetting() {
        String url = uniqueUrl();
        JsonNode first = json(create(ALICE, idleBody(url, "30")));
        clock.advance(Duration.ofDays(1));
        for (String days : List.of("7", "null")) {
            HttpResponse<String> duplicate = create(ALICE, idleBody(url, days));
            assertThat(duplicate.statusCode()).isEqualTo(200);
            assertThat(json(duplicate)).isEqualTo(first);
        }
        String plain = uniqueUrl();
        JsonNode without = json(create(ALICE, body(plain)));
        assertThat(json(create(ALICE, idleBody(plain, "7")))).isEqualTo(without);
    }

    @Test
    @DisplayName("CR-11, R-10: idleExpiryDays is part of the body that an idempotency key is compared with")
    void idempotency() {
        String url = uniqueUrl();
        String key = UUID.randomUUID().toString();
        HttpResponse<String> first = create(ALICE, idleBody(url, "30"), "Idempotency-Key", key);
        assertThat(create(ALICE, idleBody(url, "30"), "Idempotency-Key", key).body()).isEqualTo(first.body());
        for (String days : List.of("31", "null", "0", "\"30\"")) {
            HttpResponse<String> reused = create(ALICE, idleBody(url, days), "Idempotency-Key", key);
            assertThat(reused.statusCode()).as(days).isEqualTo(422);
        }

        String other = UUID.randomUUID().toString();
        assertThat(create(ALICE, body(url), "Idempotency-Key", other).statusCode()).isEqualTo(200);
        assertThat(create(ALICE, idleBody(url, "null"), "Idempotency-Key", other).statusCode()).isEqualTo(200);
        assertThat(create(ALICE, idleBody(url, "30"), "Idempotency-Key", other).statusCode()).isEqualTo(422);
    }

    @Test
    @DisplayName("CR-16, CR-34, R-8: an earlier visit that another instance stores later never moves the deadline back")
    void storesOutOfOrder() {
        String code = idleLink(uniqueUrl());
        long id = id(code);
        Instant later = start.plus(Duration.ofDays(2));
        at(later);
        assertThat(store.store(List.of(new Visit(id, later))).stored()).isEqualTo(1);
        VisitStore.Result earlier = store.store(List.of(new Visit(id, later.minusSeconds(60))));
        assertThat(earlier).isEqualTo(new VisitStore.Result(Set.of(id), 0, 0));
        assertThat(deadline(code)).isEqualTo(later.plus(MONTH));
    }

    @Test
    @DisplayName("CR-28, CR-30: a locked link delays neither its redirect nor other visits, and is stored later")
    void skipsLockedLinks() throws Exception {
        String locked = idleLink(uniqueUrl());
        String free = idleLink(uniqueUrl());
        clock.advance(Duration.ofDays(1));
        Instant expected = clock.instant().plus(MONTH);
        try (Connection other = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                PreparedStatement lock = other.prepareStatement("SELECT 1 FROM links WHERE code = ? FOR UPDATE")) {
            other.setAutoCommit(false);
            lock.setString(1, locked);
            lock.execute();
            visit(locked);
            visit(free);
            writer.storeWaiting();
            assertThat(deadline(free)).isEqualTo(expected);
            assertThat(deadline(locked)).isEqualTo(start.plus(MONTH));
        }
        writer.storeWaiting();
        assertThat(deadline(locked)).isEqualTo(expected);
    }

    @Test
    @DisplayName("CR-50: the visit metrics are published without codes or ids")
    void metrics() {
        assertThat(get("/actuator/prometheus").body()).contains("shortener_visits_waiting ",
                "shortener_visits_oldest_age_seconds ", "shortener_visits_stored_total ",
                "shortener_visits_rejected_total ");
    }
}
