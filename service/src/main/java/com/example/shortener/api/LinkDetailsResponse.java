package com.example.shortener.api;

import com.example.shortener.links.Link;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.util.Locale;

@Schema(name = "LinkDetails", description = "A link with its current status.")
record LinkDetailsResponse(
        @JsonUnwrapped LinkResponse link,

        @Schema(requiredMode = RequiredMode.REQUIRED, allowableValues = {"active", "expired", "deleted", "blocked"},
                description = """
                        The link's state when the response was produced:

                        - `active`: it redirects. This includes the grace period after `idleExpiresAt`.
                        - `expired`: its `expiresAt` has been reached, or it has idle expiry and was not visited \
                        before its idle deadline and the grace period had passed.
                        - `deleted`: its owner deleted it. This takes precedence over `blocked` and `expired`.
                        - `blocked`: an operator of the service blocked the link or the API key that owns it, so it \
                        does not redirect. This takes precedence over `expired`. Added in version 1.2.""")
        String status) {

    static LinkDetailsResponse of(Link link, String publicBaseUrl) {
        return new LinkDetailsResponse(LinkResponse.of(link, publicBaseUrl),
                link.state().name().toLowerCase(Locale.ROOT));
    }
}
