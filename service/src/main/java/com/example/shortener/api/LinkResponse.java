package com.example.shortener.api;

import com.example.shortener.links.Link;
import com.fasterxml.jackson.annotation.JsonInclude;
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
                description = "The link's fixed expiry, in UTC, or `null` if it has none. Visits never change it. A "
                        + "link with idle expiry can expire earlier; see `idleExpiresAt`.")
        Instant expiresAt,

        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(requiredMode = RequiredMode.NOT_REQUIRED, minimum = "1", maximum = "365", example = "30",
                description = "The number of 24-hour periods without a visit after which the link expires. Present "
                        + "only if the link has idle expiry.")
        Integer idleExpiryDays,

        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(requiredMode = RequiredMode.NOT_REQUIRED, format = "date-time",
                example = "2030-02-14T09:30:00.123456Z",
                description = """
                        When the link will expire if it is not visited again, in UTC. This is the latest visit, or \
                        the creation time if there is none, plus `idleExpiryDays` periods of 24 hours, or \
                        `expiresAt` if that is earlier. Present only if the link has idle expiry.

                        The grace period is not included, so this time can be slightly in the past while the link is \
                        still active.

                        While a link is blocked, this is the deadline from before the block, and it can pass without \
                        the link expiring. If the link had not expired when it was blocked, removing the block starts \
                        a new idle period, which counts from that moment as if it were a visit.""")
        Instant idleExpiresAt) {

    static LinkResponse of(Link link, String publicBaseUrl) {
        return new LinkResponse(link.code(), publicBaseUrl + "/" + link.code(), link.url(),
                link.createdAt(), link.expiresAt(), link.idleExpiryDays(), link.idleExpiresAt());
    }
}
