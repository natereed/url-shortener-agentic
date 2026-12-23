package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.OperatorTest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** What blocks do to links, over HTTP. */
@ExtendWith(OutputCaptureExtension.class)
class BlockTest extends OperatorTest {

    private static final Duration IDLE = Duration.ofDays(30);
    private static final Duration GRACE = Duration.ofMinutes(10);

    @Autowired
    private VisitWriter writer;

    private double gone() {
        return get("/actuator/prometheus").body().lines()
                .filter(line -> line.startsWith("shortener_redirects_total{outcome=\"gone\"}"))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ')))).sum();
    }

    /** Everything that a client can see, except for values that belong to the request. */
    private static String visible(HttpResponse<String> response) {
        Map<String, List<String>> headers = new TreeMap<>(response.headers().map());
        headers.keySet().removeIf(name -> List.of("x-request-id", "date").contains(name.toLowerCase()));
        String body = response.body();
        if (!body.isEmpty()) {
            ObjectNode problem = (ObjectNode) json(response);
            problem.remove("instance");
            body = problem.toString();
        }
        return response.statusCode() + " " + headers + " " + body;
    }

    @Test
    @DisplayName("SR-1, SR-10, M-100, M-101, RK-6, RK-7: a blocked link's 410 is the one of an expired or deleted link")
    void looksLikeAnyGoneLink() {
        // Codes of one length, because the body's length is a header.
        String blocked = "blkd-" + uniqueAlias().substring(2, 10);
        String expired = "expd-" + uniqueAlias().substring(2, 10);
        String deleted = "deld-" + uniqueAlias().substring(2, 10);
        for (String code : List.of(blocked, expired, deleted)) {
            assertThat(create(BOB, body(uniqueUrl(), code)).statusCode()).isEqualTo(201);
        }
        HttpResponse<String> active = get("/" + blocked);
        assertThat(active.statusCode()).isEqualTo(302);
        assertThat(active.headers().firstValue("Cache-Control")).hasValueSatisfying(
                value -> assertThat(value).contains("no-store"));

        blockLink(blocked);
        jdbc.sql("UPDATE links SET expires_at = created_at WHERE code = :code").param("code", expired).update();
        call("DELETE", "/api/v1/links/" + deleted, BOB, null);
        double before = gone();
        for (String method : List.of("GET", "HEAD")) {
            HttpResponse<String> response = call(method, "/" + blocked, null, null);
            assertThat(response.statusCode()).isEqualTo(410);
            assertThat(response.headers().firstValue("Cache-Control")).hasValueSatisfying(
                    value -> assertThat(value).contains("no-store"));
            assertThat(visible(response))
                    .isEqualTo(visible(call(method, "/" + expired, null, null)))
                    .isEqualTo(visible(call(method, "/" + deleted, null, null)))
                    .doesNotContainIgnoringCase("block").doesNotContain(REASON);
        }
        assertThat(gone()).isEqualTo(before + 6);
    }

    @Test
    @DisplayName("SR-2, SR-3, SR-11, M-92, M-102: a key block covers links from before and after it, with and without alias")
    void blocksKey() {
        Key key = newKey();
        List<String> codes = new ArrayList<>(List.of(newLink(key.secret(), uniqueUrl())));
        codes.add(json(create(key.secret(), body(uniqueUrl(), uniqueAlias()))).get("code").stringValue());
        String other = newLink(ALICE, uniqueUrl());

        assertThat(blockKey(key).get("blocked").booleanValue()).isTrue();

        HttpResponse<String> created = create(key.secret(), body(uniqueUrl(), uniqueAlias()));
        assertThat(created.statusCode()).as("the key still authenticates").isEqualTo(201);
        assertThat(json(created).propertyNames())
                .containsExactlyInAnyOrder("code", "shortUrl", "url", "createdAt", "expiresAt");
        codes.add(json(created).get("code").stringValue());
        codes.add(newLink(key.secret(), uniqueUrl()));
        for (String code : codes) {
            assertThat(follow(code)).isEqualTo(410);
            JsonNode details = details(key.secret(), code);
            assertThat(details.get("status").stringValue()).isEqualTo("blocked");
            assertThat(details.propertyNames())
                    .containsExactlyInAnyOrder("code", "shortUrl", "url", "createdAt", "expiresAt", "status");
            assertThat(details.toString()).doesNotContain(REASON, "alex");
        }
        assertThat(follow(other)).isEqualTo(302);
    }

    @Test
    @DisplayName("SR-5, M-87, RK-4: blocking and unblocking a key leaves its links and clicks as they were")
    void restoresLinks() {
        Key key = newKey();
        String url = uniqueUrl() + "?a=b%20c#part";
        String plain = newLink(key.secret(), url);
        String idle = newIdleLink(key.secret(), uniqueUrl());
        String expired = newLink(key.secret(), uniqueUrl());
        expire(expired);
        String deleted = newLink(key.secret(), uniqueUrl());
        call("DELETE", "/api/v1/links/" + deleted, key.secret(), null);
        assertThat(follow(plain)).isEqualTo(302);
        awaitClicks(plain, 1);
        String rows = """
                SELECT to_jsonb(l) - 'last_visited_at' AS link FROM links l
                WHERE api_key_id = (SELECT id FROM api_keys WHERE name = :name) ORDER BY id""";
        List<String> before = jdbc.sql(rows).param("name", key.name()).query(String.class).list();

        blockKey(key);
        for (String code : List.of(plain, idle, expired, deleted)) {
            assertThat(follow(code)).isEqualTo(410);
        }
        clock.advance(Duration.ofHours(1));
        unblockKey(key);

        assertThat(jdbc.sql(rows).param("name", key.name()).query(String.class).list()).isEqualTo(before);
        assertThat(storedClicks(plain)).isEqualTo(1);
        assertThat(get("/" + plain).headers().firstValue("Location")).contains(url);
        assertThat(follow(idle)).isEqualTo(302);
        assertThat(status(key.secret(), expired)).isEqualTo("expired");
        assertThat(status(key.secret(), deleted)).isEqualTo("deleted");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("SR-6, SR-17, M-90, M-94: with a link block and a key block, removing either one leaves the link blocked")
    void blocksAreIndependent(boolean linkFirst) {
        Key key = newKey();
        String code = newLink(key.secret(), uniqueUrl());
        blockLink(code);
        blockKey(key);
        JsonNode both = lookUpLink(code);
        assertThat(both.get("keyName").stringValue()).isEqualTo(key.name());
        assertThat(both.get("linkBlocked").booleanValue()).isTrue();
        assertThat(both.get("keyBlocked").booleanValue()).isTrue();
        assertThat(both.get("records")).as("only the link's own").hasSize(1);

        if (linkFirst) {
            assertThat(unblockLink(code).get("status").stringValue()).isEqualTo("blocked");
        } else {
            unblockKey(key);
        }
        assertThat(follow(code)).isEqualTo(410);
        JsonNode one = lookUpLink(code);
        assertThat(one.get("linkBlocked").booleanValue()).isEqualTo(!linkFirst);
        assertThat(one.get("keyBlocked").booleanValue()).isEqualTo(linkFirst);

        if (linkFirst) {
            unblockKey(key);
        } else {
            assertThat(unblockLink(code).get("status").stringValue()).isEqualTo("active");
        }
        assertThat(follow(code)).isEqualTo(302);
    }

    private void change(boolean link, boolean block, String code, Key key) {
        if (link) {
            assertThat((block ? blockLink(code) : unblockLink(code)).get("linkBlocked").booleanValue()).isEqualTo(block);
        } else {
            assertThat((block ? blockKey(key) : unblockKey(key)).get("blocked").booleanValue()).isEqualTo(block);
        }
    }

    /** The link's deadline is day 30. The columns are the days of both blocks and of their removals. */
    @ParameterizedTest
    @CsvSource({
        "5, 6, 7, 8, true",
        "10, 20, 50, 100, true",
        "10, 40, 50, 100, true",
        "10, 20, 25, 100, true",
        "30, 40, 50, 100, true",
        "31, 32, 33, 34, false"})
    @DisplayName("SR-5, SR-7, M-88, RK-8: time under overlapping blocks never idles a link out, or revives one that had")
    void overlappingBlocks(int first, int second, int firstRemoval, int secondRemoval, boolean restored) {
        for (boolean linkFirst : new boolean[] {true, false}) {
            for (boolean sameOrder : new boolean[] {true, false}) {
                clock.set(start);
                Key key = newKey();
                String url = uniqueUrl();
                String code = newIdleLink(key.secret(), url);
                clock.set(start.plus(Duration.ofDays(first)));
                change(linkFirst, true, code, key);
                clock.set(start.plus(Duration.ofDays(second)));
                change(!linkFirst, true, code, key);
                clock.set(start.plus(Duration.ofDays(firstRemoval)));
                change(linkFirst == sameOrder, false, code, key);
                assertThat(follow(code)).isEqualTo(410);
                clock.set(start.plus(Duration.ofDays(secondRemoval)));
                assertThat(create(key.secret(), body(url)).statusCode()).isEqualTo(restored ? 200 : 201);
                change(linkFirst != sameOrder, false, code, key);

                assertThat(status(key.secret(), code)).isEqualTo(restored ? "active" : "expired");
                if (restored) {
                    assertThat(details(key.secret(), code).get("idleExpiresAt").stringValue())
                            .as("a full new period").isEqualTo(clock.instant().plus(IDLE).toString());
                    clock.advance(IDLE.plus(GRACE).minusSeconds(1));
                    assertThat(status(key.secret(), code)).isEqualTo("active");
                    clock.advance(Duration.ofSeconds(1));
                    assertThat(status(key.secret(), code)).isEqualTo("expired");
                }
            }
        }
    }

    @Test
    @DisplayName("SR-7, RK-8: a link counts as expired when it was blocked from the exact moment of its stop time")
    void blockedAtStopTime() {
        for (Duration early : List.of(Duration.ZERO, Duration.ofNanos(1_000))) {
            clock.set(start);
            String code = newIdleLink(ALICE, uniqueUrl());
            clock.set(start.plus(IDLE).plus(GRACE).minus(early));
            blockLink(code);
            clock.advance(Duration.ofDays(1));
            assertThat(unblockLink(code).get("status").stringValue()).isEqualTo(early.isZero() ? "expired" : "active");
        }
    }

    @Test
    @DisplayName("SR-5, M-88: unblocking brings back no link that was deleted or whose expiresAt passed meanwhile")
    void doesNotReviveLinks() {
        String deleted = newLink(ALICE, uniqueUrl());
        String expired = json(create(ALICE, """
                {"url": "%s", "expiresAt": "%s", "idleExpiryDays": 30}""".formatted(
                uniqueUrl(), start.plus(Duration.ofDays(2))))).get("code").stringValue();
        blockLink(deleted);
        blockLink(expired);
        assertThat(call("DELETE", "/api/v1/links/" + deleted, ALICE, null).statusCode()).isEqualTo(204);
        clock.advance(Duration.ofDays(2));
        assertThat(unblockLink(deleted).get("status").stringValue()).isEqualTo("deleted");
        assertThat(unblockLink(expired).get("status").stringValue()).isEqualTo("expired");
        assertThat(follow(deleted)).isEqualTo(410);
        assertThat(follow(expired)).isEqualTo(410);
    }

    @Test
    @DisplayName("SR-7, SR-14, M-89: repeating an action is recorded but restarts no idle period and keeps the block's time")
    void repeatedActions() {
        Key key = newKey();
        String code = newIdleLink(key.secret(), uniqueUrl());
        String deadline = start.plus(IDLE).toString();
        clock.advance(Duration.ofDays(1));
        assertThat(unblockLink(code).get("records").get(0).get("changed").booleanValue()).isFalse();
        assertThat(unblockKey(key).get("records").get(0).get("changed").booleanValue()).isFalse();
        assertThat(details(key.secret(), code).get("idleExpiresAt").stringValue()).isEqualTo(deadline);

        assertThat(blockLink(code).get("records").get(0).get("changed").booleanValue()).isTrue();
        // Long after the deadline. If this replaced the time of the block, the link would seem to have idled out.
        clock.advance(Duration.ofDays(60));
        assertThat(blockLink(code).get("records").get(0).get("changed").booleanValue()).isFalse();
        assertThat(details(key.secret(), code).get("idleExpiresAt").stringValue()).isEqualTo(deadline);
        JsonNode unblocked = unblockLink(code);
        assertThat(unblocked.get("status").stringValue()).isEqualTo("active");
        assertThat(unblocked.get("records").findValuesAsString("action"))
                .containsExactly("unblock", "block", "block", "unblock");
    }

    @Test
    @DisplayName("SR-7: a visit that was still waiting when its link was blocked neither fails nor shortens the new period")
    void waitingVisit() {
        String code = newIdleLink(ALICE, uniqueUrl());
        assertThat(follow(code)).isEqualTo(302);
        blockLink(code);
        writer.storeWaiting();
        clock.advance(Duration.ofDays(40));
        unblockLink(code);
        assertThat(details(ALICE, code).get("idleExpiresAt").stringValue())
                .isEqualTo(clock.instant().plus(IDLE).toString());
    }

    @Test
    @DisplayName("SR-12, M-91: repeating a create returns the blocked link, also once its idle deadline has passed")
    void duplicateOfBlockedLink() {
        String url = uniqueUrl();
        String code = newIdleLink(ALICE, url);
        blockLink(code);
        long links = linkCount();
        for (Duration wait : List.of(Duration.ZERO, Duration.ofDays(100))) {
            clock.advance(wait);
            HttpResponse<String> repeated = create(ALICE, body(url));
            assertThat(repeated.statusCode()).isEqualTo(200);
            assertThat(json(repeated).get("code").stringValue()).isEqualTo(code);
        }
        assertThat(linkCount()).isEqualTo(links);
        assertThat(follow(code)).isEqualTo(410);
    }

    @Test
    @DisplayName("SR-12: a blocked link that expired, idled out before the block or was deleted is not returned")
    void noDuplicateOfInactiveBlockedLink() {
        String expired = uniqueUrl();
        String expiredCode = json(create(ALICE, "{\"url\": \"%s\", \"expiresAt\": \"%s\"}".formatted(
                expired, start.plusSeconds(60)))).get("code").stringValue();
        String idledOut = uniqueUrl();
        String idledOutCode = newIdleLink(ALICE, idledOut);
        String deleted = uniqueUrl();
        String deletedCode = newLink(ALICE, deleted);
        blockLink(expiredCode);
        blockLink(deletedCode);
        call("DELETE", "/api/v1/links/" + deletedCode, ALICE, null);
        clock.advance(IDLE.plus(GRACE));
        blockLink(idledOutCode);
        for (String url : List.of(expired, idledOut, deleted)) {
            assertThat(create(ALICE, body(url)).statusCode()).isEqualTo(201);
        }
    }

    @Test
    @DisplayName("SR-21: a link block covers neither the same URL with an alias nor another key's link to it")
    void coversOneLink() {
        String url = uniqueUrl();
        blockLink(newLink(ALICE, url));
        String other = newLink(BOB, url);
        String alias = uniqueAlias();
        assertThat(create(ALICE, body(url, alias)).statusCode()).isEqualTo(201);
        assertThat(follow(other)).isEqualTo(302);
        assertThat(follow(alias)).isEqualTo(302);
    }

    @Test
    @DisplayName("M-95: deleting a blocked link neither frees its code nor lets it redirect after the block")
    void deletedBlockedLink() {
        String code = uniqueAlias();
        create(ALICE, body(uniqueUrl(), code));
        blockLink(code);
        assertThat(create(ALICE, body(uniqueUrl(), code)).statusCode()).isEqualTo(409);
        assertThat(call("DELETE", "/api/v1/links/" + code, ALICE, null).statusCode()).isEqualTo(204);
        assertThat(lookUpLink(code).get("status").stringValue()).isEqualTo("deleted");
        assertThat(create(ALICE, body(uniqueUrl(), code)).statusCode()).isEqualTo(409);
        assertThat(follow(code)).isEqualTo(410);
        unblockLink(code);
        assertThat(follow(code)).isEqualTo(410);
    }

    @Test
    @DisplayName("SR-1, SR-11: the owner of a blocked link keeps access, and an idempotent retry still replays")
    void ownerKeepsAccess() {
        String url = uniqueUrl();
        HttpResponse<String> created = create(ALICE, body(url), "Idempotency-Key", url);
        String code = json(created).get("code").stringValue();
        blockLink(code);
        HttpResponse<String> retry = create(ALICE, body(url), "Idempotency-Key", url);
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.body()).isEqualTo(created.body());
        assertThat(status(ALICE, code)).isEqualTo("blocked");
        assertThat(follow(code)).isEqualTo(410);
        assertThat(json(stats(ALICE, code, "")).get("totalClicks").intValue()).isZero();
        assertThat(call("DELETE", "/api/v1/links/" + code, ALICE, null).statusCode()).isEqualTo(204);
        assertThat(status(ALICE, code)).isEqualTo("deleted");
    }

    @Test
    @DisplayName("M-103: another key's blocked link looks missing to details, delete and statistics")
    void hidesOtherKeysBlockedLink() {
        String code = newLink(ALICE, uniqueUrl());
        blockLink(code);
        for (String[] operation : new String[][] {{"GET", ""}, {"DELETE", ""}, {"GET", "/stats"}}) {
            HttpResponse<String> foreign = call(operation[0], "/api/v1/links/" + code + operation[1], BOB, null);
            HttpResponse<String> missing = call(operation[0], "/api/v1/links/no-such-code" + operation[1], BOB, null);
            assertThat(foreign.statusCode()).isEqualTo(404);
            assertThat(problem(foreign)).isEqualTo(problem(missing));
            assertThat(json(foreign).get("detail")).isEqualTo(json(missing).get("detail"));
        }
        assertThat(status(ALICE, code)).isEqualTo("blocked");
    }

    @Test
    @DisplayName("SR-9, SR-14, M-104, M-105, RK-3: each action adds one record and one log line, and the log leaves out the reason")
    void records(CapturedOutput output) {
        Key key = newKey();
        String code = newLink(key.secret(), uniqueUrl());
        long before = recordCount();
        String unblockedAt = start.plus(Duration.ofHours(1)).toString();
        for (String[] target : new String[][] {{LINKS, "code", code}, {KEYS, "name", key.name()}}) {
            clock.set(start);
            operate(ALEX, "POST", target[0] + "/block", action(target[1], target[2], "first hush-reason"));
            clock.advance(Duration.ofHours(1));
            operate(SAM, "POST", target[0] + "/unblock", action(target[1], target[2], "second hush-reason"));
            JsonNode records = json(operate(SAM, "GET", target[0] + "?" + target[1] + "=" + target[2], null))
                    .get("records");
            assertThat(records).isEqualTo(JSON.readTree("""
                    [{"action": "unblock", "operator": "sam", "reason": "second hush-reason",
                      "recordedAt": "%s", "changed": true},
                     {"action": "block", "operator": "alex", "reason": "first hush-reason",
                      "recordedAt": "%s", "changed": true}]""".formatted(unblockedAt, start)));
        }
        assertThat(recordCount()).isEqualTo(before + 4);
        for (String[] line : new String[][] {{"link.block", code, "alex"}, {"link.unblock", code, "sam"},
            {"key.block", key.name(), "alex"}, {"key.unblock", key.name(), "sam"}}) {
            assertThat(output.getAll().lines().filter(l -> l.contains("\"" + line[0] + "\"")
                    && l.contains("\"" + line[1] + "\"") && l.contains("\"operatorName\":\"" + line[2] + "\"")))
                    .as(line[0]).hasSize(1);
        }
        assertThat(output.getAll()).doesNotContain("hush-reason");
    }
}
