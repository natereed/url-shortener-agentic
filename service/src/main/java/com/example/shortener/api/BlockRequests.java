package com.example.shortener.api;

import com.example.shortener.links.BlockService.Text;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.server.ServletServerHttpRequest;
import tools.jackson.databind.JsonNode;

/**
 * Documents the bodies of block and unblock requests. Like {@link CreateLinkRequest}, they are read as
 * JSON trees, so that a value of the wrong type is reported against its field.
 */
final class BlockRequests {

    private static final String REASON = """
            Why the action is taken, as free text of 1 to 500 Unicode characters. It must not be blank or contain a \
            null character. It is stored with the record and never deleted automatically, so it should not contain \
            personal data.""";

    private BlockRequests() {
    }

    @Schema(name = "LinkBlockRequest", description = "A link to block or unblock. Unknown properties are ignored.")
    record LinkBlockRequest(
            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 3, maxLength = 32,
                    pattern = OpenApiConfig.CODE_PATTERN, example = "1002",
                    description = "The link's code, which is case-sensitive. A missing or empty value gets 400. Any "
                            + "other string that does not match the pattern cannot be a code and gets 404.")
            String code,

            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 500, pattern = "\\S",
                    example = "Phishing page, report 4711", description = REASON)
            String reason) {
    }

    @Schema(name = "KeyBlockRequest", description = "An API key to block or unblock. Unknown properties are ignored.")
    record KeyBlockRequest(
            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 100,
                    pattern = OpenApiConfig.KEY_NAME_PATTERN, example = "marketing",
                    description = "The API key's configured name, which is case-sensitive. Never send the key itself. "
                            + "A missing or empty value gets 400. Any other string that does not match the pattern "
                            + "cannot be a name and gets 404.")
            String name,

            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 500, pattern = "\\S",
                    example = "Key leaked and used for phishing, report 4712", description = REASON)
            String reason) {
    }

    static void requireObject(JsonNode body, ServletServerHttpRequest request) {
        if (!body.isObject()) {
            throw new HttpMessageNotReadableException("The body is not a JSON object", request);
        }
    }

    static Text text(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return new Text(null, false);
        }
        return node.isString() ? new Text(node.stringValue(), false) : new Text(null, true);
    }
}
