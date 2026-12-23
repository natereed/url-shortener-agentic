package com.example.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.OperatorTest;
import com.example.shortener.links.Hashes;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.node.ObjectNode;

/** Who can reach the operator operations, and what their keys can do elsewhere. */
@ExtendWith(OutputCaptureExtension.class)
class OperatorAccessTest extends OperatorTest {

    private static final String UNKNOWN = "unknown-operator-key-0123456789abcdef";

    private String blockState() {
        return jdbc.sql("""
                        SELECT concat_ws(' ', (SELECT count(*) FROM links WHERE blocked_at IS NOT NULL),
                            (SELECT count(*) FROM api_keys WHERE blocked_at IS NOT NULL),
                            (SELECT count(*) FROM block_records))""").query(String.class).single();
    }

    @Test
    @DisplayName("SR-8, M-74, RK-2: every operator operation refuses other callers in the same way, whatever they ask for")
    void refusesOthers() {
        Key key = newKey();
        String code = newLink(key.secret(), uniqueUrl());
        String before = blockState();
        List<HttpResponse<String>> refused = new ArrayList<>();
        for (String[] credential : new String[][] {{}, {"X-Operator-Key", UNKNOWN}, {"X-Operator-Key", ""},
            {"X-Operator-Key", key.secret()}, {"X-API-Key", key.secret()}, {"X-API-Key", ALEX},
            {"Authorization", "Bearer " + ALEX}}) {
            for (String[] target : new String[][] {{LINKS, "code", code}, {LINKS, "code", "no-such-code"},
                {KEYS, "name", key.name()}, {KEYS, "name", "no-such-key"}}) {
                refused.add(get(target[0] + "?" + target[1] + "=" + target[2], credential));
                for (String verb : List.of("/block", "/unblock")) {
                    for (String body : List.of(action(target[1], target[2], REASON), "{}", "not json",
                            "x".repeat(20_000))) {
                        refused.add(call("POST", target[0] + verb, null, body, credential));
                    }
                }
            }
            refused.add(get("/api/v1/operator/unknown", credential));
        }
        for (HttpResponse<String> response : refused) {
            assertThat(response.statusCode()).isEqualTo(401);
            ObjectNode problem = (ObjectNode) json(response);
            assertThat(problem.remove("instance").stringValue()).isEqualTo(response.uri().getPath());
            assertThat(problem).isEqualTo(JSON.readTree("""
                    {"type": "urn:shortener:problem:unauthorized", "title": "Unauthorized", "status": 401,
                     "detail": "A valid operator key is required in the X-Operator-Key header."}"""));
        }
        assertThat(blockState()).isEqualTo(before);
        assertThat(follow(code)).isEqualTo(302);
    }

    @Test
    @DisplayName("SR-8, M-75, RK-2: no variant of an operator path does anything without an operator key")
    void pathVariants() throws IOException {
        Key key = newKey();
        String code = newLink(key.secret(), uniqueUrl());
        String before = blockState();
        String body = action("code", code, REASON);
        for (String path : List.of("/api/v1/operator/links/block/", "//api/v1/operator/links/block",
                "/api/v1//operator/links/block", "/api/v1/operator//links/block", "/api/v1/%6fperator/links/block",
                "/%61pi/v1/operator/links/block", "/api/v1/operator/links%2Fblock", "/api/v1/operator%2Flinks/block",
                "/api/v1/operator;x/links/block", "/api/v1/operator/links;x/block", "/api/v1/operator/links/block;x",
                "/api/v1/links/../operator/links/block", "/api/v1/./operator/links/block",
                "/api/v1/Operator/links/block", "/API/v1/operator/links/block", "/api/v1/operator/links/block%00",
                "/api/v1/operator/links/block.json", "/api\\v1\\operator\\links\\block",
                "/api/v1/operator/links/%62lock")) {
            for (String credential : List.of("X-No-Key: x", "X-API-Key: " + key.secret(),
                    "X-Operator-Key: " + key.secret())) {
                String response = raw(("POST %s HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n%s\r\n"
                        + "Content-Type: application/json\r\nContent-Length: %d\r\n\r\n%s").formatted(
                        path, credential, body.length(), body));
                assertThat(response).as(path).matches("(?s)HTTP/1.1 (400|401|404|405) .*").doesNotContain("linkBlocked");
                String lookup = raw("GET %s?code=%s HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n%s\r\n\r\n"
                        .formatted(path.replace("/block", ""), code, credential));
                assertThat(lookup).as(path).matches("(?s)HTTP/1.1 (400|401|404|405) .*").doesNotContain("linkBlocked");
            }
        }
        assertThat(blockState()).isEqualTo(before);
        assertThat(follow(code)).isEqualTo(302);
    }

    @Test
    @DisplayName("SR-8, M-76: an operator key opens none of the owners' operations")
    void operatorIsNoOwner() {
        String code = newLink(ALICE, uniqueUrl());
        long links = linkCount();
        for (String header : List.of("X-API-Key", "X-Operator-Key")) {
            for (HttpResponse<String> response : List.of(
                    create(null, body(uniqueUrl()), header, ALEX),
                    call("GET", "/api/v1/links/" + code, null, null, header, ALEX),
                    call("DELETE", "/api/v1/links/" + code, null, null, header, ALEX),
                    call("GET", "/api/v1/links/" + code + "/stats", null, null, header, ALEX))) {
                assertThat(response.statusCode()).isEqualTo(401);
                assertThat(json(response).get("detail").stringValue()).contains("X-API-Key");
            }
        }
        assertThat(linkCount()).isEqualTo(links);
        assertThat(follow(code)).isEqualTo(302);
    }

    @Test
    @DisplayName("SR-9, M-80, M-81, RK-5: operator keys reach no log line, metric, response or table, and work only in the header")
    void leaksNoKey(CapturedOutput output) throws IOException {
        Key key = newKey();
        String code = newLink(key.secret(), uniqueUrl());
        String body = action("code", code, REASON);
        StringBuilder seen = new StringBuilder();
        HttpResponse<String> query = get(LINKS + "?code=" + code + "&X-Operator-Key=" + ALEX);
        assertThat(query.statusCode()).isEqualTo(401);
        seen.append(query.body());
        for (String submitted : List.of(ALEX, SAM, UNKNOWN)) {
            seen.append(operate(submitted, "POST", LINKS + "/block", body).body());
            seen.append(operate(submitted, "GET", LINKS + "?code=" + code, null).body());
            seen.append(operate(submitted, "GET", LINKS, null).body());
            seen.append(operate(submitted, "POST", LINKS + "/block", "not json").body());
            seen.append(operate(submitted, "PUT", KEYS, "{}").body());
            seen.append(get("/" + code, "X-Operator-Key", submitted).body());
            seen.append(raw("GET /<x> HTTP/1.1\r\nHost: localhost\r\nX-Operator-Key: " + submitted + "\r\n\r\n"));
            seen.append(raw("GET /1000 HTTP/1.1\r\nHost: localhost\r\nX-Operator-Key : " + submitted + "\r\n\r\n"));
        }
        seen.append(get("/actuator/prometheus").body()).append(get("/v3/api-docs").body());
        assertThat(seen).contains("\"operator\":\"alex\"", "\"operator\":\"sam\"").doesNotContain(ALEX, SAM, UNKNOWN);
        assertThat(output.getAll()).contains("\"link.block\"").doesNotContain(ALEX, SAM, UNKNOWN);

        for (String table : jdbc.sql("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")
                .query(String.class).list()) {
            for (String submitted : List.of(ALEX, SAM, UNKNOWN)) {
                for (String form : List.of(submitted, HexFormat.of().formatHex(submitted.getBytes()),
                        HexFormat.of().formatHex(Hashes.sha256(submitted)))) {
                    assertThat(jdbc.sql("SELECT count(*) FROM \"" + table + "\" t WHERE strpos(t::text, :form) > 0")
                            .param("form", form).query(Long.class).single()).as(table).isZero();
                }
            }
        }
    }
}
