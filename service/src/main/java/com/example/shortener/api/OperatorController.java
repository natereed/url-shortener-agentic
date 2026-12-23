package com.example.shortener.api;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import com.example.shortener.api.BlockRequests.KeyBlockRequest;
import com.example.shortener.api.BlockRequests.LinkBlockRequest;
import com.example.shortener.api.BlockResponses.KeyBlocksResponse;
import com.example.shortener.api.BlockResponses.LinkBlocksResponse;
import com.example.shortener.links.BlockRecord.Action;
import com.example.shortener.links.BlockService;
import com.example.shortener.links.Operator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Blocks and unblocks links and API keys. The targets are not in the path, because a key can have a name
 * such as "..". Every method takes the operator, and fails if the caller is an API key's owner instead.
 */
@RestController
@RequestMapping("/api/v1/operator")
@Tag(name = "Operators")
@SecurityRequirement(name = OpenApiConfig.OPERATOR_KEY_SCHEME)
class OperatorController {

    private final BlockService blocks;

    OperatorController(BlockService blocks) {
        this.blocks = blocks;
    }

    @GetMapping(path = "/links", produces = APPLICATION_JSON_VALUE)
    @Operation(operationId = "getLinkBlocks", summary = "Look up a link's blocks", description = """
            Shows whether a link is blocked, whether the block is on the link, on its owning API key or on both, and \
            the link's block records. It works for any existing link, whichever key owns it and whatever its status.""")
    @ApiResponse(responseCode = "200", description = "The link's blocks and records.")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "InvalidOperatorLookup")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "OperatorUnauthorized")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "OperatorLinkNotFound")
    @ApiResponse(responseCode = "406", ref = OpenApiConfig.RESPONSES + "NotAcceptable")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "OperatorServiceUnavailable")
    LinkBlocksResponse findLink(
            @Parameter(hidden = true) @AuthenticationPrincipal(errorOnInvalidType = true) Operator operator,
            @Parameter(name = "code", in = ParameterIn.QUERY, required = true, example = "1002",
                    description = """
                            The link's code, which is case-sensitive. A missing or empty value gets 400. Any other \
                            value that does not match the pattern cannot be a code and gets 404.""",
                    schema = @Schema(type = "string", minLength = 3, maxLength = 32,
                            pattern = OpenApiConfig.CODE_PATTERN))
            @RequestParam(required = false) String code) {
        return LinkBlocksResponse.of(blocks.findLink(code));
    }

    @PostMapping(path = "/links/block", consumes = APPLICATION_JSON_VALUE, produces = APPLICATION_JSON_VALUE)
    @Operation(operationId = "blockLink", summary = "Block a link", description = """
            Blocks one existing link, whichever API key owns it and whatever its status. Its short URL then returns \
            410.

            The block covers this link only. Another link to the same URL is not affected, and the URL can be \
            shortened again with an alias or by another key. To stop everything a key creates, block the key.

            Blocking a link that already has a link block succeeds and is recorded, but changes nothing else.""",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    description = "The link and the reason. The body may be at most 16 KB.",
                    content = @Content(mediaType = APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = LinkBlockRequest.class))))
    @ApiResponse(responseCode = "200", description = """
            The block is confirmed: it is recorded and in force on every instance that runs version 1.2 or later. No \
            request for the link that such an instance receives from now on gets a 302. A request already in \
            progress may still get one.""")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "InvalidOperatorAction")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "OperatorUnauthorized")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "OperatorLinkNotFound")
    @ApiResponse(responseCode = "406", ref = OpenApiConfig.RESPONSES + "NotAcceptable")
    @ApiResponse(responseCode = "413", ref = OpenApiConfig.RESPONSES + "OperatorContentTooLarge")
    @ApiResponse(responseCode = "415", ref = OpenApiConfig.RESPONSES + "OperatorUnsupportedMediaType")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "OperatorServiceUnavailable")
    LinkBlocksResponse blockLink(
            @Parameter(hidden = true) @AuthenticationPrincipal(errorOnInvalidType = true) Operator operator,
            @RequestBody JsonNode body,
            @Parameter(hidden = true) HttpServletRequest request) {
        return changeLink(operator, Action.BLOCK, body, request);
    }

    @PostMapping(path = "/links/unblock", consumes = APPLICATION_JSON_VALUE, produces = APPLICATION_JSON_VALUE)
    @Operation(operationId = "unblockLink", summary = "Remove the block on a link", description = """
            Removes the link block. If the owning API key is also blocked, the link stays blocked until that block \
            is removed too.

            With no block left, the link redirects again unless its `expiresAt` has passed, it had already expired \
            when it was blocked, or its owner deleted it. The idle period of an unexpired link with idle expiry \
            starts again in full. The `status` in the response shows the result.

            Unblocking a link that has no link block succeeds and is recorded, but changes nothing else and does not \
            restart an idle period.""",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    description = "The link and the reason. The body may be at most 16 KB.",
                    content = @Content(mediaType = APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = LinkBlockRequest.class))))
    @ApiResponse(responseCode = "200", description = "The link has no link block, and the action is recorded.")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "InvalidOperatorAction")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "OperatorUnauthorized")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "OperatorLinkNotFound")
    @ApiResponse(responseCode = "406", ref = OpenApiConfig.RESPONSES + "NotAcceptable")
    @ApiResponse(responseCode = "413", ref = OpenApiConfig.RESPONSES + "OperatorContentTooLarge")
    @ApiResponse(responseCode = "415", ref = OpenApiConfig.RESPONSES + "OperatorUnsupportedMediaType")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "OperatorServiceUnavailable")
    LinkBlocksResponse unblockLink(
            @Parameter(hidden = true) @AuthenticationPrincipal(errorOnInvalidType = true) Operator operator,
            @RequestBody JsonNode body,
            @Parameter(hidden = true) HttpServletRequest request) {
        return changeLink(operator, Action.UNBLOCK, body, request);
    }

    @GetMapping(path = "/keys", produces = APPLICATION_JSON_VALUE)
    @Operation(operationId = "getKeyBlocks", summary = "Look up an API key's block", description = """
            Shows whether an API key is blocked, and its block records. The key is identified by its configured \
            name, never by its secret value. Revoked keys can be looked up too.""")
    @ApiResponse(responseCode = "200", description = "The key's block and records.")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "InvalidOperatorLookup")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "OperatorUnauthorized")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "KeyNotFound")
    @ApiResponse(responseCode = "406", ref = OpenApiConfig.RESPONSES + "NotAcceptable")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "OperatorServiceUnavailable")
    KeyBlocksResponse findKey(
            @Parameter(hidden = true) @AuthenticationPrincipal(errorOnInvalidType = true) Operator operator,
            @Parameter(name = "name", in = ParameterIn.QUERY, required = true, example = "marketing",
                    description = """
                            The API key's configured name, which is case-sensitive. Never send the key itself. A \
                            missing or empty value gets 400. Any other value that does not match the pattern cannot \
                            be a name and gets 404.""",
                    schema = @Schema(type = "string", minLength = 1, maxLength = 100,
                            pattern = OpenApiConfig.KEY_NAME_PATTERN))
            @RequestParam(required = false) String name) {
        return KeyBlocksResponse.of(blocks.findKey(name));
    }

    @PostMapping(path = "/keys/block", consumes = APPLICATION_JSON_VALUE, produces = APPLICATION_JSON_VALUE)
    @Operation(operationId = "blockKey", summary = "Block an API key", description = """
            Blocks every link that the API key has created or creates later. Their short URLs then return 410. The \
            key itself still authenticates, and its create requests are answered as usual.

            The block stays in force when the key's secret is replaced under the same name, or when the key is \
            revoked. A key that is already revoked can be blocked.

            Blocking a key that is already blocked succeeds and is recorded, but changes nothing else.""",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    description = "The API key's name and the reason. The body may be at most 16 KB.",
                    content = @Content(mediaType = APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = KeyBlockRequest.class))))
    @ApiResponse(responseCode = "200", description = """
            The block is confirmed: it is recorded and in force on every instance that runs version 1.2 or later. No \
            request for one of the key's links that such an instance receives from now on gets a 302. A request \
            already in progress may still get one.""")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "InvalidOperatorAction")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "OperatorUnauthorized")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "KeyNotFound")
    @ApiResponse(responseCode = "406", ref = OpenApiConfig.RESPONSES + "NotAcceptable")
    @ApiResponse(responseCode = "413", ref = OpenApiConfig.RESPONSES + "OperatorContentTooLarge")
    @ApiResponse(responseCode = "415", ref = OpenApiConfig.RESPONSES + "OperatorUnsupportedMediaType")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "OperatorServiceUnavailable")
    KeyBlocksResponse blockKey(
            @Parameter(hidden = true) @AuthenticationPrincipal(errorOnInvalidType = true) Operator operator,
            @RequestBody JsonNode body,
            @Parameter(hidden = true) HttpServletRequest request) {
        return changeKey(operator, Action.BLOCK, body, request);
    }

    @PostMapping(path = "/keys/unblock", consumes = APPLICATION_JSON_VALUE, produces = APPLICATION_JSON_VALUE)
    @Operation(operationId = "unblockKey", summary = "Remove the block on an API key", description = """
            Removes the key block. Links of the key that also have a link block stay blocked until that block is \
            removed too.

            Each link with no block left redirects again unless its `expiresAt` has passed, it had already expired \
            when it was blocked, or its owner deleted it. The idle period of each unexpired link with idle expiry \
            starts again in full.

            For a key with very many such links, this can take up to a configured limit, 60 seconds by default. If \
            the limit is exceeded, the response is 503 and the key stays blocked.

            Unblocking a key that is not blocked succeeds and is recorded, but changes nothing else and does not \
            restart any idle period.""",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    description = "The API key's name and the reason. The body may be at most 16 KB.",
                    content = @Content(mediaType = APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = KeyBlockRequest.class))))
    @ApiResponse(responseCode = "200", description = "The key is not blocked, and the action is recorded.")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "InvalidOperatorAction")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "OperatorUnauthorized")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "KeyNotFound")
    @ApiResponse(responseCode = "406", ref = OpenApiConfig.RESPONSES + "NotAcceptable")
    @ApiResponse(responseCode = "413", ref = OpenApiConfig.RESPONSES + "OperatorContentTooLarge")
    @ApiResponse(responseCode = "415", ref = OpenApiConfig.RESPONSES + "OperatorUnsupportedMediaType")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "OperatorServiceUnavailable")
    KeyBlocksResponse unblockKey(
            @Parameter(hidden = true) @AuthenticationPrincipal(errorOnInvalidType = true) Operator operator,
            @RequestBody JsonNode body,
            @Parameter(hidden = true) HttpServletRequest request) {
        return changeKey(operator, Action.UNBLOCK, body, request);
    }

    private LinkBlocksResponse changeLink(Operator operator, Action action, JsonNode body,
            HttpServletRequest request) {
        BlockRequests.requireObject(body, new ServletServerHttpRequest(request));
        return LinkBlocksResponse.of(blocks.changeLink(operator, action,
                BlockRequests.text(body, "code"), BlockRequests.text(body, "reason")));
    }

    private KeyBlocksResponse changeKey(Operator operator, Action action, JsonNode body,
            HttpServletRequest request) {
        BlockRequests.requireObject(body, new ServletServerHttpRequest(request));
        return KeyBlocksResponse.of(blocks.changeKey(operator, action,
                BlockRequests.text(body, "name"), BlockRequests.text(body, "reason")));
    }
}
