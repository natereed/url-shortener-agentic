package com.example.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;

/** Exports the generated OpenAPI document to target/openapi.json and compares it with the agreed contract. */
class OpenApiExportTest extends IntegrationTest {

    @Test
    @DisplayName("FR-56, NFR-32, CR-43, CR-48, SR-23: the document covers every operation in the contract")
    void exportsAndMatchesContract() throws Exception {
        HttpResponse<String> response = get("/v3/api-docs", "Host", "evil.example");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).doesNotContain("evil.example");
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/openapi.json"), response.body());

        JsonNode generated = json(response);
        JsonNode contract;
        try (InputStream file = getClass().getResourceAsStream("/contract/openapi.yaml")) {
            contract = JSON.valueToTree(new Yaml().load(file));
        }
        List<String> compared = new ArrayList<>();
        for (Map.Entry<String, JsonNode> path : contract.get("paths").properties()) {
            for (String method : List.of("get", "post", "delete")) {
                JsonNode expected = path.getValue().get(method);
                if (expected == null) {
                    continue;
                }
                String name = expected.get("operationId").stringValue();
                JsonNode actual = generated.at("/paths").path(path.getKey()).path(method);
                assertThat(actual.path("operationId").asString("")).isEqualTo(name);
                assertThat(actual.get("tags")).as(name).isEqualTo(expected.get("tags"));
                for (String scheme : List.of("ApiKeyAuth", "OperatorKeyAuth")) {
                    assertThat(actual.path("security").findValues(scheme)).as(name)
                            .hasSameSizeAs(expected.get("security").findValues(scheme));
                }
                assertThat(parameters(generated, actual)).as(name).isEqualTo(
                        union(parameters(contract, expected), parameters(contract, path.getValue())));
                assertThat(actual.get("responses").propertyNames()).as(name)
                        .containsExactlyInAnyOrderElementsOf(expected.get("responses").propertyNames());
                for (String status : expected.get("responses").propertyNames()) {
                    JsonNode expectedResponse = resolve(contract, expected.get("responses").get(status));
                    JsonNode actualResponse = resolve(generated, actual.get("responses").get(status));
                    assertThat(actualResponse.path("headers").propertyNames()).as(name + " " + status)
                            .containsExactlyInAnyOrderElementsOf(expectedResponse.path("headers").propertyNames());
                    assertThat(actualResponse.path("content").propertyNames()).as(name + " " + status)
                            .containsExactlyInAnyOrderElementsOf(expectedResponse.path("content").propertyNames());
                }
                compared.add(name);
            }
        }
        assertThat(compared).containsExactlyInAnyOrder("createLink", "getLink", "deleteLink", "getLinkStats", "followLink",
                "getLinkBlocks", "blockLink", "unblockLink", "getKeyBlocks", "blockKey", "unblockKey");
        assertThat(generated.get("paths").propertyNames())
                .containsExactlyInAnyOrderElementsOf(contract.get("paths").propertyNames());

        for (String schema : List.of("CreateLinkRequest", "Link", "LinkDetails", "Problem", "ValidationProblem",
                "FieldError", "LinkStats", "DailyClicks", "ReferrerClicks",
                "LinkBlockRequest", "KeyBlockRequest", "LinkBlocks", "KeyBlocks", "BlockRecord")) {
            assertThat(members(generated, schema, "properties")).as(schema)
                    .isEqualTo(members(contract, schema, "properties"));
            assertThat(members(generated, schema, "required")).as(schema)
                    .isEqualTo(members(contract, schema, "required"));
        }
        assertThat(generated.at("/info/version")).isEqualTo(contract.at("/info/version"));
        assertThat(generated.at("/components/schemas/CreateLinkRequest/properties/idleExpiryDays/type"))
                .extracting(JsonNode::stringValue).containsExactlyInAnyOrder("integer", "null");
        for (String property : List.of("CreateLinkRequest/properties/idleExpiryDays", "Link/properties/idleExpiryDays")) {
            for (String limit : List.of("minimum", "maximum")) {
                String pointer = "/components/schemas/" + property + "/" + limit;
                assertThat(generated.at(pointer).asInt()).as(pointer).isEqualTo(contract.at(pointer).asInt());
            }
        }
        for (String type : List.of("alias", "expiresAt")) {
            assertThat(generated.at("/components/schemas/CreateLinkRequest/properties/" + type + "/type"))
                    .extracting(JsonNode::stringValue).containsExactlyInAnyOrder("string", "null");
        }
        assertThat(generated.at("/components/schemas/Problem/properties/type/enum"))
                .containsExactlyInAnyOrderElementsOf(contract.at("/components/schemas/Problem/properties/type/enum"));
        for (String schema : List.of("LinkDetails", "LinkBlocks")) {
            assertThat(generated.at("/components/schemas/" + schema).findValue("status").get("enum")).as(schema)
                    .containsExactlyInAnyOrderElementsOf(contract.at("/components/schemas/LinkStatus/enum"));
        }
        assertThat(generated.at("/components/schemas/BlockRecord/properties/action/enum")).containsExactlyInAnyOrderElementsOf(
                contract.at("/components/schemas/BlockRecord/properties/action/enum"));
        for (String member : List.of("type", "in", "name")) {
            String pointer = "/components/securitySchemes/OperatorKeyAuth/" + member;
            assertThat(generated.at(pointer)).as(pointer).isEqualTo(contract.at(pointer));
        }
    }

    private static Set<String> parameters(JsonNode document, JsonNode holder) {
        Set<String> names = new TreeSet<>();
        for (JsonNode parameter : holder.path("parameters")) {
            JsonNode resolved = resolve(document, parameter);
            names.add(resolved.get("in").stringValue() + ":" + resolved.get("name").stringValue()
                    + ":" + resolved.path("required").asBoolean(false));
        }
        return names;
    }

    private static Set<String> union(Set<String> first, Set<String> second) {
        Set<String> all = new TreeSet<>(first);
        all.addAll(second);
        return all;
    }

    /** The property or required names of a schema, including those from its allOf parts. */
    private static Set<String> members(JsonNode document, String schema, String keyword) {
        return members(document, document.at("/components/schemas/" + schema), keyword);
    }

    private static Set<String> members(JsonNode document, JsonNode schema, String keyword) {
        JsonNode resolved = resolve(document, schema);
        Set<String> names = new TreeSet<>();
        if (resolved.path(keyword).isObject()) {
            names.addAll(resolved.get(keyword).propertyNames());
        }
        for (JsonNode name : resolved.path(keyword)) {
            if (resolved.path(keyword).isArray()) {
                names.add(name.stringValue());
            }
        }
        for (JsonNode part : resolved.path("allOf")) {
            names.addAll(members(document, part, keyword));
        }
        return names;
    }

    private static JsonNode resolve(JsonNode document, JsonNode node) {
        return node.has("$ref") ? document.at(node.get("$ref").stringValue().substring(1)) : node;
    }
}
