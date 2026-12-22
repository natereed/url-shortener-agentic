package com.example.shortener.api;

import com.example.shortener.links.Link;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.Locale;

@Schema(name = "LinkDetails", description = "A link with its current status.")
record LinkDetailsResponse(
        @JsonUnwrapped LinkResponse link,

        @Schema(requiredMode = RequiredMode.REQUIRED, allowableValues = {"active", "expired", "deleted"},
                description = """
                        The link's state when the response was produced:

                        - `active`: it redirects.
                        - `expired`: its `expiresAt` has been reached.
                        - `deleted`: its owner deleted it. This takes precedence over `expired`.""")
        String status) {

    static LinkDetailsResponse of(Link link, String publicBaseUrl, Instant now) {
        return new LinkDetailsResponse(LinkResponse.of(link, publicBaseUrl),
                link.status(now).name().toLowerCase(Locale.ROOT));
    }
}
