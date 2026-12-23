package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.OperatorTest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** The mitigations that version 1.1 introduced and that the threat model numbers since 1.2. */
class ReleasedMitigationsTest extends OperatorTest {

    private static final Duration IDLE = Duration.ofDays(30);
    private static final Duration GRACE = Duration.ofMinutes(10);

    @Autowired
    private VisitWriter writer;
    @Autowired
    private VisitStore store;
    @Autowired
    private LinkService links;
    @Autowired
    private LinkRepository repository;

    @AfterEach
    void storeWaitingVisits() {
        writer.storeWaiting();
    }

    private String deadline(String code) {
        return details(ALICE, code).get("idleExpiresAt").stringValue();
    }

    private Map<String, Object> row(String code) {
        return jdbc.sql("SELECT to_jsonb(l) - 'last_visited_at' AS link, last_visited_at FROM links l WHERE code = :code")
                .param("code", code).query().singleRow();
    }

    @Test
    @DisplayName("M-67: URLs that differ only in their fragment get their own links, also beside a link that 1.0 created")
    void fragments() {
        String page = uniqueUrl();
        String released = uniqueAlias();
        jdbc.sql("""
                        INSERT INTO links (code, api_key_id, url, normalized_url_hash, custom_alias, created_at)
                        SELECT :code, id, :url, :hash, false, now() FROM api_keys WHERE name = 'alice'""")
                .param("code", released).param("url", page + "#one").param("hash", Hashes.sha256(page)).update();
        assertThat(json(create(ALICE, body(page + "#one"))).get("code").stringValue()).isEqualTo(released);
        String second = newLink(ALICE, page + "#two");
        String third = newLink(ALICE, page + "#three");
        assertThat(List.of(released, second, third)).doesNotHaveDuplicates();
        assertThat(get("/" + released).headers().firstValue("Location")).contains(page + "#one");
        assertThat(get("/" + second).headers().firstValue("Location")).contains(page + "#two");
        assertThat(get("/" + third).headers().firstValue("Location")).contains(page + "#three");
    }

    @Test
    @DisplayName("M-68, RK-14: with 10,000 fragments and block state in the query, the duplicate check still uses its index")
    void fragmentIndex() {
        String page = uniqueUrl();
        long owner = jdbc.sql("SELECT id FROM api_keys WHERE name = 'alice'").query(Long.class).single();
        String prefix = uniqueAlias();
        jdbc.sql("""
                        INSERT INTO links (code, api_key_id, url, normalized_url_hash, custom_alias, created_at)
                        SELECT :prefix || n, :owner, :page || '#' || n, :hash, false, now()
                          FROM generate_series(1, 10000) n""")
                .param("prefix", prefix).param("owner", owner).param("page", page)
                .param("hash", Hashes.sha256(page)).update();
        jdbc.sql("ANALYZE links").update();
        assertThat(jdbc.sql("EXPLAIN " + LinkRepository.FIND_ACTIVE_DUPLICATE)
                .param("owner", owner).param("hash", Hashes.sha256(page)).param("fragment", "#9999")
                .params(LinkState.at(clock.instant(), GRACE)).query(String.class).list())
                .anyMatch(line -> line.contains("Index Scan using links_dedupe_fragment_idx"));
        assertThat(repository.findActiveDuplicate(owner, Hashes.sha256(page), "#9999", clock.instant()))
                .map(Link::code).contains(prefix + "9999");
    }

    @Test
    @DisplayName("M-69: an idleExpiryDays that is no whole number from 1 to 365 is a 400 that names the field")
    void idleDays() {
        for (String days : List.of("0", "366", "1.5", "1e999999999", "\"30\"")) {
            HttpResponse<String> response = create(ALICE,
                    "{\"url\": \"%s\", \"idleExpiryDays\": %s}".formatted(uniqueUrl(), days));
            assertThat(response.statusCode()).as(days).isEqualTo(400);
            assertThat(json(response).get("errors").findValuesAsString("field")).containsExactly("idleExpiryDays");
        }
    }

    @Test
    @DisplayName("M-70: requests that are no visits, including those answered with 410, do not move the idle deadline")
    void otherRequests() {
        String url = uniqueUrl();
        String code = newIdleLink(ALICE, url);
        String before = deadline(code);
        clock.advance(Duration.ofDays(1));
        call("HEAD", "/" + code, null, null);
        stats(ALICE, code, "");
        assertThat(create(ALICE, body(url)).statusCode()).isEqualTo(200);
        blockLink(code);
        assertThat(follow(code)).isEqualTo(410);
        writer.storeWaiting();
        assertThat(deadline(code)).isEqualTo(before);
    }

    @Test
    @DisplayName("M-71: a visit stored too late revives nothing, and an earlier visit never moves the deadline back")
    void lateVisits() {
        String code = newIdleLink(ALICE, uniqueUrl());
        long id = jdbc.sql("SELECT id FROM links WHERE code = :code").param("code", code).query(Long.class).single();
        Instant visited = start.plus(Duration.ofDays(2));
        clock.set(visited);
        store.store(List.of(new Visit(id, visited)));
        store.store(List.of(new Visit(id, visited.minusSeconds(60))));
        assertThat(deadline(code)).isEqualTo(visited.plus(IDLE).toString());
        Instant stop = visited.plus(IDLE).plus(GRACE);
        for (Instant time : List.of(stop.minusSeconds(4), stop)) {
            clock.set(time);
            store.store(List.of(new Visit(id, stop.minusSeconds(30))));
        }
        assertThat(follow(code)).isEqualTo(410);
    }

    @Test
    @DisplayName("M-72: while visits cannot be stored, redirects work and 10,000 visits to a link leave one waiting entry")
    void visitsDuringOutage() throws Exception {
        writer.storeWaiting();
        String code = newIdleLink(ALICE, uniqueUrl());
        try (Connection other = connect()) {
            other.setAutoCommit(false);
            // Reading stays possible, storing does not.
            other.createStatement().execute("LOCK TABLE links IN EXCLUSIVE MODE");
            assertThat(follow(code)).isEqualTo(302);
            Link link = links.findForRedirect(code, clock.instant()).orElseThrow();
            for (int i = 0; i < 10_000; i++) {
                links.recordVisit(link, clock.instant());
            }
            assertThat(follow(code)).isEqualTo(302);
            assertThat(get("/actuator/prometheus").body()).contains("shortener_visits_waiting 1.0");
            other.rollback();
        }
    }

    @Test
    @DisplayName("M-73: apart from its click, following an idle link stores only the time of the visit")
    void storesOnlyVisitTime() {
        String code = newIdleLink(ALICE, uniqueUrl());
        Map<String, Object> before = row(code);
        clock.advance(Duration.ofHours(1));
        assertThat(get("/" + code, "User-Agent", "agent-hush", "Referer", "https://hush.example/").statusCode())
                .isEqualTo(302);
        writer.storeWaiting();
        Map<String, Object> after = row(code);
        assertThat(after.get("link")).isEqualTo(before.get("link"));
        assertThat(before.get("last_visited_at")).isNull();
        assertThat(((java.sql.Timestamp) after.get("last_visited_at")).toInstant()).isEqualTo(clock.instant());
        JsonNode details = details(ALICE, code);
        assertThat(details.toString()).doesNotContain("hush");
    }
}
