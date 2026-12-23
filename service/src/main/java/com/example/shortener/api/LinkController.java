package com.example.shortener.api;

import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.InvalidRequestException;
import com.example.shortener.links.InvalidRequestException.FieldError;
import com.example.shortener.links.LinkService;
import com.example.shortener.links.Owner;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/v1/links")
@Tag(name = "Links")
@SecurityRequirement(name = OpenApiConfig.API_KEY_SCHEME)
class LinkController {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final Pattern IDEMPOTENCY_KEY_FORMAT = Pattern.compile("[ -~]{1,255}");

    private final LinkService links;
    private final JsonMapper json;
    private final String publicBaseUrl;

    LinkController(LinkService links, JsonMapper json, ShortenerProperties properties) {
        this.links = links;
        this.json = json;
        this.publicBaseUrl = properties.publicBaseUrl();
    }

    @PostMapping(consumes = APPLICATION_JSON_VALUE, produces = APPLICATION_JSON_VALUE)
    @Operation(operationId = "createLink", summary = "Create a short link", description = """
            Creates a link and returns 201.

            **Duplicates.** If the request has no `alias` and the same API key already has an active link without an \
            alias for the same normalized URL, that link is returned with 200 and nothing is created. Its expiry is \
            unchanged, even if the request has a different `expiresAt` or `idleExpiryDays`, or omits them. Links of \
            other keys, links with an alias, and expired or deleted links never match.

            A blocked link matches in the same way if it would be active without the block. It is returned with 200 \
            and stays blocked, so repeating a create does not get round a block.

            For this comparison only, the scheme and host are lower-cased and a default port is removed. The path, \
            query and fragment are compared unchanged, so URLs that differ only in their fragment get different \
            links. An empty fragment (`#` at the end) differs from no fragment.

            **Safe retries.** Send an `Idempotency-Key` to retry without creating a second link.

            **Blocked API keys.** A create by a blocked key is answered as usual, but the link is blocked from the \
            start. This response does not show it; the `status` in the link's details does.""",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    description = "The link to create. The body may be at most 16 KB.",
                    content = @Content(mediaType = APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = CreateLinkRequest.class))))
    @ApiResponse(responseCode = "200",
            description = "An existing active or blocked link for the same normalized URL. Nothing was created.",
            content = @Content(mediaType = APPLICATION_JSON_VALUE,
                    schema = @Schema(implementation = LinkResponse.class)))
    @ApiResponse(responseCode = "201",
            description = "The link was created. An idempotent replay returns the original status and body.",
            content = @Content(mediaType = APPLICATION_JSON_VALUE,
                    schema = @Schema(implementation = LinkResponse.class)))
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "BadRequest")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "Unauthorized")
    @ApiResponse(responseCode = "406", ref = OpenApiConfig.RESPONSES + "NotAcceptable")
    @ApiResponse(responseCode = "409", ref = OpenApiConfig.RESPONSES + "Conflict")
    @ApiResponse(responseCode = "413", ref = OpenApiConfig.RESPONSES + "ContentTooLarge")
    @ApiResponse(responseCode = "415", ref = OpenApiConfig.RESPONSES + "UnsupportedMediaType")
    @ApiResponse(responseCode = "422", ref = OpenApiConfig.RESPONSES + "IdempotencyKeyReused")
    @ApiResponse(responseCode = "429", ref = OpenApiConfig.RESPONSES + "TooManyRequests")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "ServiceUnavailable")
    ResponseEntity<String> create(
            @Parameter(hidden = true) @AuthenticationPrincipal Owner owner,
            @Parameter(name = IDEMPOTENCY_KEY, in = ParameterIn.HEADER,
                    description = """
                            A unique value chosen by the client, such as a UUID, that makes a create safe to retry. \
                            Keys are scoped to the API key and remembered for 24 hours by default. Only successful \
                            creates are remembered. A retry returns the original response, even if the link has since \
                            expired or been blocked or deleted.""",
                    schema = @Schema(type = "string", minLength = 1, maxLength = 255, pattern = "^[ -~]{1,255}$"),
                    example = "7f3c1b1e-52a4-4a0e-9c1d-0d3f6b8e2a11")
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @RequestBody JsonNode body,
            @Parameter(hidden = true) HttpServletRequest request) {
        if (idempotencyKey != null && !IDEMPOTENCY_KEY_FORMAT.matcher(idempotencyKey).matches()) {
            throw new InvalidRequestException(List.of(
                    new FieldError(IDEMPOTENCY_KEY, "must be 1 to 255 printable ASCII characters")));
        }
        LinkService.CreateResponse response = links.create(
                owner,
                CreateLinkRequest.toCommand(body, new ServletServerHttpRequest(request)),
                idempotencyKey,
                link -> json.writeValueAsString(LinkResponse.of(link, publicBaseUrl)));
        return ResponseEntity.status(response.status()).contentType(APPLICATION_JSON).body(response.body());
    }

    @GetMapping(path = "/{code}", produces = APPLICATION_JSON_VALUE)
    @Operation(operationId = "getLink", summary = "Get a link's details", description = """
            Returns the link to its owner. Expired, blocked and deleted links remain readable, and `status` shows which state \
            the link is in.

            For a link with idle expiry, the response also shows `idleExpiryDays` and `idleExpiresAt`. A visit \
            normally appears in `idleExpiresAt` within 5 seconds. Reading the details does not count as a visit.""")
    @ApiResponse(responseCode = "200", description = "The link's details.")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "MalformedPath")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "Unauthorized")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "ManagedLinkNotFound")
    @ApiResponse(responseCode = "406", ref = OpenApiConfig.RESPONSES + "NotAcceptable")
    @ApiResponse(responseCode = "429", ref = OpenApiConfig.RESPONSES + "TooManyRequests")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "ServiceUnavailable")
    LinkDetailsResponse get(
            @Parameter(hidden = true) @AuthenticationPrincipal Owner owner,
            @CodeParameter @PathVariable String code) {
        return LinkDetailsResponse.of(links.get(owner, code), publicBaseUrl);
    }

    @DeleteMapping("/{code}")
    @Operation(operationId = "deleteLink", summary = "Delete a link", description = """
            Soft-deletes the link. Its short URL then returns 410, its code is never reused, and its details and \
            statistics stay available to the owner.

            Deleting a link that is already deleted also returns 204 and keeps the original deletion time.""")
    @ApiResponse(responseCode = "204", description = "The link is deleted. The response has no body.",
            content = @Content)
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "MalformedPath")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "Unauthorized")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "ManagedLinkNotFound")
    @ApiResponse(responseCode = "429", ref = OpenApiConfig.RESPONSES + "TooManyRequests")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "ServiceUnavailable")
    ResponseEntity<Void> delete(
            @Parameter(hidden = true) @AuthenticationPrincipal Owner owner,
            @CodeParameter @PathVariable String code) {
        links.delete(owner, code);
        return ResponseEntity.noContent().build();
    }
}
