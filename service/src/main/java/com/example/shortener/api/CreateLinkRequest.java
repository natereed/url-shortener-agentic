package com.example.shortener.api;

import com.example.shortener.links.CreateLinkCommand;
import com.example.shortener.links.CreateLinkCommand.Value;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.server.ServletServerHttpRequest;
import tools.jackson.databind.JsonNode;

/**
 * Documents the create request's body. The controller reads the body as a JSON tree, so
 * that a value of the wrong type is reported against its field instead of being converted.
 */
@Schema(name = "CreateLinkRequest", description = "Unknown properties are ignored.")
record CreateLinkRequest(
        @Schema(requiredMode = RequiredMode.REQUIRED, format = "uri", maxLength = 2048,
                pattern = OpenApiConfig.LONG_URL_PATTERN, example = "https://example.com/articles/42?ref=newsletter",
                description = """
                        The long URL to shorten, at most 2,048 characters. Non-ASCII characters must already be \
                        percent-encoded, or punycode in the host.

                        Beyond the pattern, the URL is rejected with 400 if it has no host or an invalid port, \
                        contains user information, has a percent sign in the host, or points to this service's own \
                        public host, ignoring case and port. The service never fetches the URL.""")
        String url,

        @Schema(types = {"string", "null"}, requiredMode = RequiredMode.NOT_REQUIRED, minLength = 3, maxLength = 32,
                pattern = OpenApiConfig.CODE_PATTERN, example = "spring-sale",
                description = """
                        A custom code, used exactly as given. Absent or `null` means that a code is generated.

                        These reserved words are rejected with 400, ignoring case: `api`, `actuator`, `health`, \
                        `metrics`, `docs`, `swagger-ui`, `v3`, `static`, `admin`, `login`, `error`, `webjars`.""")
        String alias,

        @Schema(types = {"string", "null"}, requiredMode = RequiredMode.NOT_REQUIRED, format = "date-time",
                example = "2030-04-01T00:00:00Z",
                description = """
                        When the link expires. It must be in the future and include a UTC offset. Absent or `null` \
                        means the configured default expiry, or no expiry if there is no default.""")
        String expiresAt) {

    static CreateLinkCommand toCommand(JsonNode body, ServletServerHttpRequest request) {
        if (body == null || !body.isObject()) {
            throw new HttpMessageNotReadableException("The body is not a JSON object", request);
        }
        return new CreateLinkCommand(value(body, "url"), value(body, "alias"), value(body, "expiresAt"));
    }

    private static Value value(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return Value.ABSENT;
        }
        return node.isString() ? new Value(node.stringValue(), false) : new Value(node.toString(), true);
    }
}
