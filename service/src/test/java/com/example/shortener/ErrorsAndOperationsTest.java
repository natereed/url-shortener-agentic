package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.codes.AliasPolicy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;
import tools.jackson.databind.JsonNode;

@ExtendWith(OutputCaptureExtension.class)
class ErrorsAndOperationsTest extends IntegrationTest {

    @Autowired
    private Map<String, RequestMappingInfoHandlerMapping> mappings;

    private static void assertProblem(HttpResponse<String> response, int status, String type) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(problem(response)).isEqualTo(type);
        assertThat(response.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(response.body()).doesNotContain("Exception", "SELECT", "com.example.", "org.", "Tomcat");
        assertThat(response.headers().map()).doesNotContainKey("Server");
    }

    @Test
    @DisplayName("FR-54, NFR-4, M-61: framework errors are problem details without internals")
    void framework() {
        assertProblem(create(ALICE, "{\"url\": "), 400, "malformed-request");
        assertProblem(create(ALICE, "[]"), 400, "malformed-request");
        assertProblem(create(ALICE, "null"), 400, "malformed-request");
        assertProblem(create(ALICE, ""), 400, "malformed-request");
        assertProblem(get("/"), 404, "not-found");
        assertProblem(get("/a/b"), 404, "not-found");
        assertProblem(get("/error"), 404, "not-found");
        assertProblem(call("GET", "/api/v1/unknown", ALICE, null), 404, "not-found");
        assertProblem(call("GET", "/api/v1/links/abc", ALICE, null, "Accept", "text/html"), 406, "not-acceptable");
        assertProblem(get("/no-such-code", "Accept", "text/html"), 404, "link-not-found");

        HttpResponse<String> method = call("PUT", "/api/v1/links", ALICE, "{}");
        assertProblem(method, 405, "method-not-allowed");
        assertThat(method.headers().firstValue("Allow")).contains("POST");
        assertProblem(call("POST", "/some-code", null, null), 405, "method-not-allowed");
        assertProblem(call("BREW", "/some-code", null, null), 405, "method-not-allowed");

        long before = linkCount();
        assertProblem(create(ALICE, body(uniqueUrl()), "Accept", "text/html"), 406, "not-acceptable");
        assertProblem(send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/links"))
                .header("X-API-Key", ALICE).header("Content-Type", "text/plain")
                .POST(BodyPublishers.ofString(body(uniqueUrl()))).build()), 415, "unsupported-media-type");
        assertThat(linkCount()).isEqualTo(before);
    }

    @Test
    @DisplayName("FR-54, M-61: malformed HTTP requests get problem details")
    void malformedHttp() throws IOException {
        for (String request : List.of(
                "GET /<x> HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "GET /1000 HTTP/1.1\r\n\r\n",
                "GET /a%2Fb HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "GET //x HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
                "GET /1000 HTTP/1.1\r\nHost: localhost\r\nBad Header: x\r\n\r\n")) {
            assertThat(raw(request)).as(request).startsWith("HTTP/1.1 400")
                    .contains("application/problem+json", "urn:shortener:problem:malformed-request", "X-Request-Id:")
                    .doesNotContain("Exception", "Tomcat", "<html");
        }
    }

    @Test
    @DisplayName("CR-41, CR-42: an unsafe path is a 400 on every operation with a code, and a malformed code a 404")
    void malformedPaths() throws IOException {
        for (String[] operation : new String[][] {
            {"GET", "/", ""}, {"GET", "/api/v1/links/", ""}, {"DELETE", "/api/v1/links/", ""},
            {"GET", "/api/v1/links/", "/stats"}}) {
            for (String unsafe : List.of("a%2Fb", "a%5Cb", "a%2Eb", "a%00b")) {
                String path = operation[1] + unsafe + operation[2];
                assertThat(raw(operation[0] + " " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"))
                        .as(operation[0] + " " + path).startsWith("HTTP/1.1 400")
                        .contains("urn:shortener:problem:malformed-request");
            }
            assertProblem(call(operation[0], operation[1] + "a.b" + operation[2], ALICE, null), 404, "link-not-found");
        }
    }

    @Test
    @DisplayName("M-47: a body over 16 KB is a 413, with or without a Content-Length")
    void limitsBody() {
        String large = body(uniqueUrl()) + " ".repeat(16 * 1024);
        assertProblem(create(ALICE, large), 413, "content-too-large");
        byte[] bytes = large.getBytes();
        assertProblem(send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/links"))
                .header("X-API-Key", ALICE).header("Content-Type", "application/json")
                .POST(BodyPublishers.ofByteArrays(List.of(bytes))).build()), 413, "content-too-large");
        String largest = body(uniqueUrl());
        assertThat(create(ALICE, largest + " ".repeat(16 * 1024 - largest.length())).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("NFR-26, NFR-27, M-53: a safe request id is reused and logged, and any other is replaced")
    void requestIds(CapturedOutput output) {
        assertThat(create(ALICE, body(uniqueUrl()), "X-Request-Id", "my-id_1.x").headers().firstValue("X-Request-Id"))
                .contains("my-id_1.x");
        assertThat(logLines(output)).anyMatch(line -> line.path("requestId").asString("").equals("my-id_1.x"));
        for (String id : List.of("x".repeat(65), "a b", "a\"b", "<x>")) {
            assertThat(get("/no-such-code", "X-Request-Id", id).headers().firstValue("X-Request-Id").orElseThrow())
                    .matches("[0-9a-f-]{36}");
        }
        assertThat(output).doesNotContain("x".repeat(65), "a\\\"b");
    }

    @Test
    @DisplayName("M-54, M-64: logs are JSON lines, and creates and deletes are traceable to a key")
    void structuredLogs(CapturedOutput output) {
        get("/x%0d%0a%7B%22action%22:%22forged%22%7D");
        create(ALICE, body(uniqueUrl(), "x\n{\"action\":\"forged\"}"));
        String code = json(create(ALICE, body(uniqueUrl()), "X-Request-Id", "create-1")).get("code").stringValue();
        call("DELETE", "/api/v1/links/" + code, ALICE, null, "X-Request-Id", "delete-1");

        List<JsonNode> lines = logLines(output);
        assertThat(lines).noneMatch(line -> line.toString().contains("forged"));
        for (String action : List.of("create", "delete")) {
            assertThat(lines).filteredOn(line -> line.path("action").asString("").equals("link." + action))
                    .singleElement().satisfies(line -> {
                        assertThat(line.get("code").stringValue()).isEqualTo(code);
                        assertThat(line.get("apiKeyName").stringValue()).isEqualTo("alice");
                        assertThat(line.get("requestId").stringValue()).isEqualTo(action + "-1");
                    });
        }
    }

    /** Fails if a line is not JSON. */
    private static List<JsonNode> logLines(CapturedOutput output) {
        return output.getOut().lines().filter(line -> !line.isBlank()).map(JSON::readTree).toList();
    }

    @Test
    @DisplayName("NFR-1, NFR-9, NFR-10, NFR-11, M-26, M-55, M-56: keys, URL queries and visitor data are not logged")
    void keepsSecretsOut(CapturedOutput output) throws IOException {
        String unknownKey = "unknown-key-0123456789abcdef0123456789";
        String code = newLink(ALICE, uniqueUrl() + "?token=hush");
        StringBuilder responses = new StringBuilder();
        for (HttpResponse<String> response : List.of(
                create(unknownKey, body(uniqueUrl())),
                create(ALICE, "{\"url\": \"ftp://example.com/?token=hush\"}"),
                create(ALICE, "{\"url\": \"https://example.com/?token=hush\" oops"),
                call("GET", "/api/v1/links/" + code, BOB, null),
                get("/" + code, "User-Agent", "agent-hush", "Referer", "https://ref.example/hush"))) {
            responses.append(response.body());
        }
        responses.append(raw("GET /<x>?token=hush HTTP/1.1\r\nHost: localhost\r\nX-API-Key: " + ALICE + "\r\n\r\n"));
        responses.append(raw("GET /1000 HTTP/1.1\r\nHost: localhost\r\nX-API-Key : " + ALICE + "\r\n\r\n"));
        String metrics = get("/actuator/prometheus").body();
        for (String text : List.of(output.getAll(), responses.toString(), metrics)) {
            assertThat(text).doesNotContain(ALICE, BOB, unknownKey, "hush", "127.0.0.1");
        }
    }

    @Test
    @DisplayName("NFR-24, NFR-25, M-57: the listed metrics exist, without codes or URLs as labels")
    void metrics() {
        String code = newLink(ALICE, uniqueUrl());
        get("/" + code);
        call("GET", "/api/v1/links/" + code, ALICE, null);
        get("/no-such-code");
        String metrics = get("/actuator/prometheus").body();
        assertThat(metrics).contains(
                "shortener_redirects_total{outcome=\"redirected\"}", "shortener_redirects_total{outcome=\"not_found\"}",
                "shortener_redirects_total{outcome=\"gone\"}", "shortener_rate_limited_total{limiter=\"redirect\"}",
                "http_server_requests_seconds_count", "jvm_memory_used_bytes", "hikaricp_connections_active");
        assertThat(metrics).doesNotContain("\"" + code + "\"", "/" + code, "no-such-code", "example.com", "alice");
    }

    @Test
    @DisplayName("NFR-7, M-62, M-63: only health and Prometheus are exposed, without details")
    void actuator() {
        assertThat(json(get("/actuator/health")).get("status").stringValue()).isEqualTo("UP");
        assertThat(get("/actuator/health").body()).doesNotContain("components", "details", "db", "PostgreSQL");
        assertThat(get("/actuator/health/liveness").statusCode()).isEqualTo(200);
        assertThat(get("/actuator/health/readiness").statusCode()).isEqualTo(200);
        for (String path : List.of("env", "heapdump", "loggers", "configprops", "info", "health/db", "metrics")) {
            assertProblem(get("/actuator/" + path), 404, "not-found");
        }
        assertProblem(get("/actuator"), 404, "link-not-found");
    }

    @Test
    @DisplayName("M-12: no alias can shadow or be shadowed by a route")
    void routesAreReserved() {
        List<String> patterns = mappings.values().stream()
                .flatMap(mapping -> mapping.getHandlerMethods().keySet().stream())
                .flatMap(info -> info.getPatternValues().stream()).toList();
        assertThat(patterns).contains("/{code}", "/api/v1/links", "/actuator/health", "/v3/api-docs");
        assertThat(patterns).filteredOn(pattern -> !pattern.equals("/{code}"))
                .allMatch(pattern -> AliasPolicy.violation(pattern.split("/")[1]).isPresent());
    }
}
