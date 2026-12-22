package com.example.shortener.api;

import com.example.shortener.links.Link;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;

@Schema(name = "Link")
record LinkResponse(
        @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 3, maxLength = 32,
                pattern = OpenApiConfig.CODE_PATTERN, example = "1000",
                description = "A custom alias, or a generated base62 value of at least four characters. "
                        + "Case-sensitive.")
        String code,

        @Schema(requiredMode = RequiredMode.REQUIRED, format = "uri", example = "http://localhost:8080/1000",
                description = "The configured public base URL followed by `/` and the code. It never depends on the "
                        + "request's `Host` header.")
        String shortUrl,

        @Schema(requiredMode = RequiredMode.REQUIRED, format = "uri", maxLength = 2048,
                pattern = OpenApiConfig.LONG_URL_PATTERN, example = "https://example.com/articles/42?ref=newsletter",
                description = "The long URL exactly as submitted when the link was created, including any fragment.")
        String url,

        @Schema(requiredMode = RequiredMode.REQUIRED, format = "date-time", example = "2030-01-15T09:30:00.123456Z",
                description = "When the link was created, in UTC.")
        Instant createdAt,

        @Schema(types = {"string", "null"}, requiredMode = RequiredMode.REQUIRED, format = "date-time",
                example = "2030-04-01T00:00:00Z",
                description = "When the link expires, in UTC, or `null` if it never expires.")
        Instant expiresAt) {

    static LinkResponse of(Link link, String publicBaseUrl) {
        return new LinkResponse(link.code(), publicBaseUrl + "/" + link.code(), link.url(),
                link.createdAt(), link.expiresAt());
    }
}
