package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.OperatorTest;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

/** Tries to get round a block as a visitor or an owner, and to misuse one as a careless operator. */
@ExtendWith(OutputCaptureExtension.class)
class BlockEvasionTest extends OperatorTest {

    @Test
    @DisplayName("SR-10, M-96, RK-1: no variant of a blocked link's path or method reveals its destination")
    void visitorVariants() throws IOException {
        String secretPath = "hidden-" + UUID.randomUUID();
        String code = newLink(ALICE, "https://example.com/" + secretPath);
        assertThat(raw(request("GET", "/" + code))).startsWith("HTTP/1.1 302").contains(secretPath);
        blockLink(code);
        String encoded = "%%%02x%s".formatted((int) code.charAt(0), code.substring(1));
        for (String path : List.of("/" + code, "/" + code + "?x=1", "/" + code + "?code=1000", "/" + code + "/",
                "//" + code, "/" + encoded, "/" + code + ";a=b", "/" + code + "%20", "/" + code + "%00",
                "/./" + code, "/x/../" + code, "http://localhost/" + code, "/" + code + ".html", "/" + code + "%2F")) {
            for (String method : List.of("GET", "HEAD", "POST", "PUT", "OPTIONS", "TRACE", "PROPFIND")) {
                assertThat(raw(request(method, path))).as(method + " " + path)
                        .doesNotStartWith("HTTP/1.1 3").doesNotContain(secretPath).doesNotContainIgnoringCase("blocked");
            }
        }
        for (String[] header : new String[][] {{"X-HTTP-Method-Override", "HEAD"}, {"Cache-Control", "only-if-cached"},
            {"If-None-Match", "*"}, {"Range", "bytes=0-1"}, {"X-API-Key", ALICE}, {"X-Operator-Key", ALEX},
            {"X-Forwarded-Host", "other.example"}}) {
            assertThat(get("/" + code, header).statusCode()).as(header[0]).isEqualTo(410);
        }
    }

    private static String request(String method, String path) {
        return method + " " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
    }

    @Test
    @DisplayName("SR-12, M-91: spelling the URL differently, idle expiry or an Idempotency-Key gets no new link for a blocked URL")
    void repeatedCreates() {
        String path = UUID.randomUUID().toString();
        String code = newLink(ALICE, "https://example.com/" + path);
        blockLink(code);
        long links = linkCount();
        for (String url : List.of("https://example.com/", "HTTPS://EXAMPLE.com/", "https://example.com:443/")) {
            for (String field : List.of("", ", \"idleExpiryDays\": 5", ", \"expiresAt\": \"2099-01-01T00:00:00Z\"",
                    ", \"alias\": null")) {
                HttpResponse<String> response = create(ALICE, "{\"url\": \"%s%s\"%s}".formatted(url, path, field),
                        "Idempotency-Key", UUID.randomUUID().toString());
                assertThat(response.statusCode()).as(url + field).isEqualTo(200);
                assertThat(json(response).get("code").stringValue()).isEqualTo(code);
            }
        }
        assertThat(linkCount()).isEqualTo(links);
        assertThat(follow(code)).isEqualTo(410);
    }

    /** The threat model accepts the first half as a residual risk. The second is the answer to it. */
    @Test
    @DisplayName("SR-2, SR-3, SR-12, M-92: deleting a blocked link and repeating the create gets round a link block, but not a key block")
    void deleteAndRepeat() {
        Key key = newKey();
        String url = uniqueUrl();
        String code = newLink(key.secret(), url);
        blockLink(code);
        call("DELETE", "/api/v1/links/" + code, key.secret(), null);
        String second = newLink(key.secret(), url);
        assertThat(second).isNotEqualTo(code);
        assertThat(follow(second)).isEqualTo(302);

        blockKey(key);
        call("DELETE", "/api/v1/links/" + second, key.secret(), null);
        String third = newLink(key.secret(), url);
        String alias = uniqueAlias();
        assertThat(create(key.secret(), body(url, alias)).statusCode()).isEqualTo(201);
        for (String each : List.of(code, second, third, alias)) {
            assertThat(follow(each)).isEqualTo(410);
        }
        unblockKey(key);
        assertThat(follow(third)).isEqualTo(302);
        assertThat(follow(second)).as("deleted").isEqualTo(410);
    }

    @Test
    @DisplayName("SR-16, M-86, RK-4: a code in another case, or a short URL instead of a code, blocks nothing")
    void nearMisses() {
        String code = "Near-" + uniqueAlias().substring(2);
        create(ALICE, body(uniqueUrl(), code));
        String twin = code.toLowerCase();
        create(ALICE, body(uniqueUrl(), twin));
        long before = recordCount();
        for (String wrong : List.of(code.toUpperCase(), BASE_URL + "/" + code, "/" + code, code + " ", " " + code,
                code + "\n", code + "?")) {
            assertThat(problem(operate(ALEX, "POST", LINKS + "/block", action("code", wrong, REASON))))
                    .as(wrong).isEqualTo("link-not-found");
        }
        // The fields of the other kind of target are not taken for this one's.
        assertThat(operate(ALEX, "POST", LINKS + "/block", action("name", "alice", REASON)).statusCode()).isEqualTo(400);
        assertThat(operate(ALEX, "POST", KEYS + "/block", action("code", code, REASON)).statusCode()).isEqualTo(400);
        assertThat(recordCount()).isEqualTo(before);
        blockLink(code);
        assertThat(follow(code)).isEqualTo(410);
        assertThat(follow(twin)).isEqualTo(302);
    }

    @Test
    @DisplayName("SR-2, SR-16, RK-5: a key's secret sent instead of its name blocks nothing and is neither returned nor logged")
    void secretInsteadOfName(CapturedOutput output) {
        Key key = newKey();
        long before = recordCount();
        for (HttpResponse<String> response : List.of(
                operate(ALEX, "POST", KEYS + "/block", action("name", key.secret(), REASON)),
                operate(ALEX, "GET", KEYS + "?name=" + key.secret(), null))) {
            assertThat(problem(response)).isEqualTo("key-not-found");
            assertThat(response.body()).doesNotContain(key.secret());
        }
        assertThat(recordCount()).isEqualTo(before);
        assertThat(output.getAll()).doesNotContain(key.secret());
    }

    @Test
    @DisplayName("SR-2, SR-16: keys named with dots only, or like another kind of path, can be blocked and looked up")
    void unusualNames() {
        for (String name : List.of("..", ".", "links", "_.-", "x".repeat(100))) {
            jdbc.sql("INSERT INTO api_keys (name, key_hash, created_at) VALUES (:name, :hash, now())")
                    .param("name", name).param("hash", Hashes.sha256("unusual " + name)).update();
            Key key = new Key(name, null);
            assertThat(blockKey(key).get("blocked").booleanValue()).as(name).isTrue();
            JsonNode found = lookUpKey(key);
            assertThat(found.get("name").stringValue()).isEqualTo(name);
            assertThat(found.get("records")).hasSize(1);
            assertThat(unblockKey(key).get("blocked").booleanValue()).isFalse();
        }
    }

    @Test
    @DisplayName("SR-8, SR-9: with both headers each side uses only its own, and of two operator keys only the first counts")
    void severalCredentials() {
        String code = newLink(ALICE, uniqueUrl());
        String body = action("code", code, REASON);
        assertThat(call("POST", LINKS + "/block", ALICE, body, "X-Operator-Key", SAM).statusCode()).isEqualTo(200);
        assertThat(lookUpLink(code).get("records").get(0).get("operator").stringValue()).isEqualTo("sam");
        HttpResponse<String> own = call("GET", "/api/v1/links/" + code, BOB, null, "X-Operator-Key", ALEX);
        assertThat(own.statusCode()).as("an operator key adds nothing to an owner's request").isEqualTo(404);
        assertThat(call("POST", LINKS + "/unblock", null, body, "X-Operator-Key", ALICE, "X-Operator-Key", ALEX)
                .statusCode()).isEqualTo(401);
        assertThat(follow(code)).isEqualTo(410);
    }
}
