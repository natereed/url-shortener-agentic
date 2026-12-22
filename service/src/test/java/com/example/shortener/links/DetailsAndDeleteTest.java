package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class DetailsAndDeleteTest extends IntegrationTest {

    private HttpResponse<String> details(String key, String code) {
        return call("GET", "/api/v1/links/" + code, key, null);
    }

    private HttpResponse<String> delete(String key, String code) {
        return call("DELETE", "/api/v1/links/" + code, key, null);
    }

    @Test
    @DisplayName("FR-31: details match the create response and add the status")
    void showsDetails() {
        ObjectNode created = (ObjectNode) json(create(ALICE, body(uniqueUrl())));
        HttpResponse<String> response = details(ALICE, created.get("code").stringValue());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json(response)).isEqualTo(created.put("status", "active"));
    }

    @Test
    @DisplayName("FR-32, NFR-18: expired and deleted links stay readable; deleted takes precedence")
    void showsStatus() {
        String code = newLink(ALICE, uniqueUrl());
        expire(code);
        assertThat(json(details(ALICE, code)).get("status").stringValue()).isEqualTo("expired");
        delete(ALICE, code);
        assertThat(json(details(ALICE, code)).get("status").stringValue()).isEqualTo("deleted");
    }

    @Test
    @DisplayName("FR-33, FR-34: deleting twice returns 204 and keeps the first deletion time")
    void deletes() {
        String code = newLink(ALICE, uniqueUrl());
        HttpResponse<String> response = delete(ALICE, code);
        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(response.body()).isEmpty();
        OffsetDateTime first = deletedAt(code);
        assertThat(delete(ALICE, code).statusCode()).isEqualTo(204);
        assertThat(deletedAt(code)).isEqualTo(first).isNotNull();
    }

    private OffsetDateTime deletedAt(String code) {
        return jdbc.sql("SELECT deleted_at FROM links WHERE code = :code")
                .param("code", code).query(OffsetDateTime.class).single();
    }

    @Test
    @DisplayName("FR-35, FR-36, M-19: another key's link looks exactly like a missing one")
    void hidesOtherOwners() {
        String code = newLink(ALICE, uniqueUrl());
        for (String method : new String[] {"GET", "DELETE"}) {
            HttpResponse<String> foreign = call(method, "/api/v1/links/" + code, BOB, null);
            HttpResponse<String> missing = call(method, "/api/v1/links/no-such-code", BOB, null);
            assertThat(foreign.statusCode()).isEqualTo(404);
            assertThat(withoutPath(foreign)).isEqualTo(withoutPath(missing));
            assertThat(foreign.headers().map().keySet()).isEqualTo(missing.headers().map().keySet());
        }
    }

    private static JsonNode withoutPath(HttpResponse<String> response) {
        assertThat(problem(response)).isEqualTo("link-not-found");
        ObjectNode body = (ObjectNode) json(response);
        body.remove("instance");
        return body;
    }

    @Test
    @DisplayName("M-22: another key cannot delete a link")
    void protectsOtherOwners() {
        String code = newLink(ALICE, uniqueUrl());
        delete(BOB, code);
        assertThat(get("/" + code).statusCode()).isEqualTo(302);
        assertThat(json(details(ALICE, code)).get("status").stringValue()).isEqualTo("active");
    }

    @Test
    @DisplayName("FR-22: the sequence starts at 62^3")
    void sequenceStart() {
        assertThat(jdbc.sql("SELECT start_value FROM pg_sequences WHERE sequencename = 'link_code_seq'")
                .query(Long.class).single()).isEqualTo(238_328);
    }
}
