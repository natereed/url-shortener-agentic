package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.example.shortener.IntegrationTest;
import com.example.shortener.codes.Base62;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

class CreateLinkTest extends IntegrationTest {

    @Test
    @DisplayName("FR-1, FR-2, FR-21: creates a link with a counter code and no expiry")
    void createsLink() {
        String url = uniqueUrl() + "?a=1#part";
        HttpResponse<String> response = create(ALICE, body(url));
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode link = json(response);
        assertThat(link.propertyNames()).containsExactlyInAnyOrder("code", "shortUrl", "url", "createdAt", "expiresAt");
        assertThat(link.get("code").stringValue()).matches("[0-9A-Za-z]{4,}");
        assertThat(link.get("shortUrl").stringValue()).isEqualTo(BASE_URL + "/" + link.get("code").stringValue());
        assertThat(link.get("url").stringValue()).isEqualTo(url);
        assertThat(Instant.parse(link.get("createdAt").stringValue()))
                .isCloseTo(Instant.now(), within(1, ChronoUnit.MINUTES));
        assertThat(link.get("expiresAt").isNull()).isTrue();
    }

    @Test
    @DisplayName("FR-2, M-8: shortUrl ignores Host and X-Forwarded-Host")
    void ignoresHost() {
        HttpResponse<String> response = create(ALICE, body(uniqueUrl()),
                "Host", "evil.example", "X-Forwarded-Host", "evil.example");
        assertThat(json(response).get("shortUrl").stringValue()).startsWith(BASE_URL + "/");
    }

    @Test
    @DisplayName("FR-3, FR-25: an alias is used exactly as given and is case-sensitive")
    void usesAlias() {
        String alias = uniqueAlias() + "_X";
        assertThat(json(create(ALICE, body(uniqueUrl(), alias))).get("code").stringValue()).isEqualTo(alias);
        assertThat(create(ALICE, body(uniqueUrl(), alias.toLowerCase())).statusCode()).isEqualTo(201);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ab", "a b c", "Login", "WEBJARS", "error", "a'; DROP TABLE links;--"})
    @DisplayName("FR-4, FR-5, FR-55, M-11: a bad alias is a 400 that names the field")
    void rejectsAlias(String alias) {
        assertInvalid(create(ALICE, body(uniqueUrl(), alias)), "alias");
    }

    @Test
    @DisplayName("FR-6, M-15: an alias stays taken after expiry and deletion, for every key")
    void aliasIsNeverReleased() {
        String alias = uniqueAlias();
        String url = uniqueUrl();
        create(ALICE, body(url, alias));
        assertTaken(alias);
        expire(alias);
        assertTaken(alias);
        call("DELETE", "/api/v1/links/" + alias, ALICE, null);
        assertTaken(alias);
        assertThat(json(call("GET", "/api/v1/links/" + alias, ALICE, null)).get("url").stringValue()).isEqualTo(url);
    }

    private void assertTaken(String alias) {
        for (String key : List.of(ALICE, BOB)) {
            HttpResponse<String> response = create(key, body(uniqueUrl(), alias));
            assertThat(response.statusCode()).isEqualTo(409);
            assertThat(problem(response)).isEqualTo("alias-taken");
        }
    }

    @Test
    @DisplayName("FR-6: exactly one of many concurrent requests gets an alias")
    void concurrentAlias() throws Exception {
        String alias = uniqueAlias();
        List<HttpResponse<String>> responses = concurrently(20, () -> create(ALICE, body(uniqueUrl(), alias)));
        assertThat(responses).filteredOn(r -> r.statusCode() == 201).hasSize(1);
        assertThat(responses).filteredOn(r -> r.statusCode() == 409).hasSize(19);
    }

    @Test
    @DisplayName("FR-7: a future expiry is stored and returned in UTC")
    void storesExpiry() {
        HttpResponse<String> response = create(ALICE, """
                {"url": "%s", "expiresAt": "2099-01-01T02:00:00.123+02:00"}""".formatted(uniqueUrl()));
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(json(response).get("expiresAt").stringValue()).isEqualTo("2099-01-01T00:00:00.123Z");
    }

    @ParameterizedTest
    @ValueSource(strings = {"tomorrow", "2099-01-01T00:00:00", "2099-01-01", "2020-01-01T00:00:00Z",
        "2099-02-30T00:00:00Z", "9999-12-31T23:59:59-10:00", ""})
    @DisplayName("FR-8: a malformed, local or past expiry is a 400")
    void rejectsExpiry(String expiresAt) {
        assertInvalid(create(ALICE, JSON.writeValueAsString(Map.of("url", uniqueUrl(), "expiresAt", expiresAt))),
                "expiresAt");
    }

    @Test
    @DisplayName("FR-10, FR-16: a duplicate returns the existing link with 200 and its own expiry")
    void returnsDuplicate() {
        String path = uniqueUrl().substring("https://example.com".length());
        JsonNode first = json(create(ALICE, body("https://example.com" + path + "#a")));
        HttpResponse<String> second = create(ALICE, """
                {"url": "HTTPS://EXAMPLE.com:443%s#a", "alias": null, "expiresAt": "2099-01-01T00:00:00Z"}"""
                .formatted(path));
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(json(second)).isEqualTo(first);
    }

    @Test
    @DisplayName("FR-11, M-23: other keys' links, aliases, and expired or deleted links never match")
    void createsWhenNotDuplicate() {
        String url = uniqueUrl();
        create(ALICE, body(url, uniqueAlias()));
        String first = newLink(ALICE, url);
        assertThat(newLink(BOB, url)).isNotEqualTo(first);
        expire(first);
        String second = newLink(ALICE, url);
        call("DELETE", "/api/v1/links/" + second, ALICE, null);
        assertThat(newLink(ALICE, url)).isNotIn(first, second);
    }

    @Test
    @DisplayName("FR-10, NFR-19, M-50: 100 concurrent creates make one link while redirects keep working")
    void concurrentDuplicates() throws Exception {
        String url = uniqueUrl();
        String other = newLink(ALICE, uniqueUrl());
        long before = linkCount();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<List<HttpResponse<String>>> redirects = executor.submit(
                    () -> concurrently(50, () -> get("/" + other)));
            List<HttpResponse<String>> creates = concurrently(100, () -> create(ALICE, body(url)));
            assertThat(creates).filteredOn(r -> r.statusCode() == 201).hasSize(1);
            assertThat(creates).filteredOn(r -> r.statusCode() == 200).hasSize(99);
            assertThat(creates).extracting(r -> json(r).get("code")).containsOnly(json(creates.getFirst()).get("code"));
            assertThat(redirects.get()).extracting(HttpResponse::statusCode).containsOnly(302);
        }
        assertThat(linkCount()).isEqualTo(before + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}", "{\"url\": null}", "{\"url\": 5}", "{\"url\": \"javascript:alert(1)\"}", "{\"url\": \"http:///x\"}",
        "{\"url\": \"https://a@b.example/\"}", "{\"url\": \"https://SHO.rt:99/x\"}",
        "{\"url\": \"https://example.com/\\r\\nSet-Cookie: a=b\"}", "{\"url\": \"https://example.com%0d%0a/\"}"})
    @DisplayName("FR-12, FR-14, FR-15, FR-55, M-1, M-2, M-3, M-5, M-6: a bad url is a 400 that names the field")
    void rejectsUrl(String body) {
        assertInvalid(create(ALICE, body), "url");
    }

    @Test
    @DisplayName("FR-13, M-49: a url of 2,048 characters is accepted and one of 2,049 is a 400")
    void limitsUrlLength() {
        String longest = (uniqueUrl() + "/" + "a".repeat(2048)).substring(0, 2048);
        assertThat(create(ALICE, body(longest)).statusCode()).isEqualTo(201);
        assertInvalid(create(ALICE, body(longest + "a")), "url");
    }

    @Test
    @DisplayName("FR-55: every invalid field is reported")
    void reportsAllFields() {
        HttpResponse<String> response = create(ALICE, "{\"url\": \"x\", \"alias\": \"a\", \"expiresAt\": 1}");
        assertThat(json(response).get("errors").findValuesAsString("field"))
                .containsExactly("url", "alias", "expiresAt");
    }

    @Test
    @DisplayName("FR-23, M-14: a create succeeds when the next 100 codes are taken by aliases")
    void skipsTakenCodes() {
        String current = newLink(ALICE, uniqueUrl());
        long value = sequenceValue();
        assertThat(Base62.encode(value)).isEqualTo(current);
        List<String> aliases = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            String alias = Base62.encode(value + i);
            assertThat(create(BOB, body(uniqueUrl(), alias)).statusCode()).isEqualTo(201);
            aliases.add(alias);
        }
        assertThat(newLink(ALICE, uniqueUrl())).isNotIn(aliases).isEqualTo(Base62.encode(value + 101));
    }

    @ParameterizedTest
    @CsvSource({"docs", "Docs", "LOGIN"})
    @DisplayName("FR-24, M-13: the counter skips reserved words")
    void skipsReservedWords(String word) {
        long original = sequenceValue();
        long value = 0;
        for (char digit : word.toCharArray()) {
            value = value * 62 + "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".indexOf(digit);
        }
        setSequence(value - 1);
        try {
            assertThat(newLink(ALICE, uniqueUrl())).isEqualTo(Base62.encode(value + 1));
        } finally {
            setSequence(original);
        }
    }

    private long sequenceValue() {
        return jdbc.sql("SELECT last_value FROM link_code_seq").query(Long.class).single();
    }

    private void setSequence(long value) {
        jdbc.sql("SELECT setval('link_code_seq', :value)").param("value", value).query(Long.class).single();
    }

    @Test
    @DisplayName("M-9, M-10: creating, reading and following a link never contacts its destination")
    void neverFetches() throws Exception {
        try (ServerSocket listener = new ServerSocket(0)) {
            listener.setSoTimeout(500);
            String code = newLink(ALICE, "http://localhost:" + listener.getLocalPort() + "/");
            assertThat(call("GET", "/api/v1/links/" + code, ALICE, null).statusCode()).isEqualTo(200);
            assertThat(get("/" + code).statusCode()).isEqualTo(302);
            assertThatThrownBy(listener::accept)
                    .isInstanceOf(SocketTimeoutException.class);
        }
        assertThat(create(ALICE, body("http://169.254.169.254/" + uniqueAlias())).statusCode()).isEqualTo(201);
        assertThat(create(ALICE, body("http://nowhere.invalid/" + uniqueAlias())).statusCode()).isEqualTo(201);
    }

    private static void assertInvalid(HttpResponse<String> response, String field) {
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(problem(response)).isEqualTo("validation-error");
        assertThat(json(response).get("errors").findValuesAsString("field")).containsExactly(field);
    }

    static <T> List<T> concurrently(int count, Callable<T> task) throws Exception {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<T> results = new ArrayList<>();
            for (Future<T> future : executor.invokeAll(Collections.nCopies(count, task))) {
                results.add(future.get());
            }
            return results;
        }
    }
}
