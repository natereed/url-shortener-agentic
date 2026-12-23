package com.example.shortener.api;

import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.InvalidRequestException.FieldError;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.JsonSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.tags.Tag;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The parts of the OpenAPI document that controllers share: error responses, headers and
 * security. springdoc generates the rest from the controllers.
 */
@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {

    public static final String API_KEY_SCHEME = "ApiKeyAuth";
    public static final String OPERATOR_KEY_SCHEME = "OperatorKeyAuth";
    public static final String RESPONSES = "#/components/responses/";
    public static final String CODE_PATTERN = "^[A-Za-z0-9_-]{3,32}$";
    public static final String KEY_NAME_PATTERN = "^[A-Za-z0-9._-]{1,100}$";
    public static final String LONG_URL_PATTERN = "^[Hh][Tt][Tt][Pp][Ss]?://[!-~]+$";

    private static final String SCHEMAS = "#/components/schemas/";
    private static final String HEADERS = "#/components/headers/";
    private static final String RETRY_AFTER = "Retry-After";

    @Bean
    OpenAPI openApi(ShortenerProperties properties) {
        return new OpenAPI()
                .info(new Info().title("URL Shortener API").version("1.2.0")
                        .summary("Create short links, redirect visitors and report click analytics.")
                        .description("""
                                Management operations live under `/api/v1` and require an API key in the `X-API-Key` \
                                header. The redirect, `GET /{code}`, is public. Operator operations live under \
                                `/api/v1/operator` and require an operator key in the `X-Operator-Key` header instead.

                                Every error is an RFC 9457 problem detail with content type \
                                `application/problem+json`. The `type` member is the stable identifier for clients \
                                to act on.

                                Codes are sequential and can be enumerated, so a short link must not be relied on to \
                                keep its destination secret.

                                **Idle expiry.** A link created with `idleExpiryDays` expires when it has not been \
                                visited for that many periods of 24 hours. A visit is a `GET /{code}` request that \
                                is answered with 302. Each visit restarts the period, but never extends the link \
                                past its `expiresAt`. Once expired, a link is not revived by later visits.

                                The link keeps working for a short grace period after its idle deadline, 10 minutes \
                                by default, so that visits still being stored are not missed. A visit in the last \
                                moments of the grace period may not count. The grace period does not apply to \
                                `expiresAt`.

                                **Blocked links.** An operator of the service can block a link that you own, or \
                                everything your API key has created or creates later. A blocked link does not \
                                redirect: its short URL returns the same 410 as an expired or deleted link. Its owner \
                                sees the `status` value `blocked` in the link's details, and can still read its \
                                details and statistics and delete it. A blocked API key still authenticates and can \
                                create links, but they are blocked from the start.

                                An operator can also remove a block. The link then redirects again, unless its \
                                `expiresAt` has passed, it had already expired when it was blocked, or its owner \
                                deleted it. Time spent blocked never makes a link expire through lack of use: when \
                                the last block on an unexpired link with idle expiry is removed, its idle period \
                                starts again in full."""))
                // Set explicitly, because springdoc would otherwise use the request's Host header.
                .addServersItem(new Server().url(properties.publicBaseUrl()))
                .addTagsItem(new Tag().name("Links")
                        .description("Create, read and delete links. Requires an API key."))
                .addTagsItem(new Tag().name("Statistics")
                        .description("Click analytics for a link. Requires an API key."))
                .addTagsItem(new Tag().name("Redirects")
                        .description("Public redirects from short codes to long URLs."))
                .addTagsItem(new Tag().name("Operators")
                        .description("Block and unblock links and API keys, and look up their blocks. Requires an "
                                + "operator key. An API key does not work here, and an operator key does not work on "
                                + "any other operation. If the service has no operator key configured, every one of "
                                + "these operations returns 401."))
                .components(components());
    }

    /** Every operation accepts and returns a request id. */
    @Bean
    OpenApiCustomizer requestIds() {
        return api -> {
            api.getPaths().values().stream().flatMap(path -> path.readOperations().stream()).forEach(operation -> {
                operation.addParametersItem(new Parameter().$ref("#/components/parameters/RequestId"));
                operation.getResponses().values().stream()
                        .filter(response -> response.get$ref() == null)
                        .forEach(response -> response.addHeaderObject(RequestIds.HEADER, requestIdHeader()));
            });
        };
    }

    private static Components components() {
        Components components = new Components()
                .addSecuritySchemes(API_KEY_SCHEME, new SecurityScheme()
                        .type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.HEADER).name("X-API-Key")
                        .description("The caller's API key. It identifies the owner of links and is rate-limited "
                                + "separately from other keys."))
                .addSecuritySchemes(OPERATOR_KEY_SCHEME, new SecurityScheme()
                        .type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.HEADER).name("X-Operator-Key")
                        .description("An operator's key. It authorizes blocking, unblocking and looking up blocks, "
                                + "and nothing else. Each operator key has a configured name, which is stored in the "
                                + "record of every action taken with it. It is not an API key."))
                .addParameters("RequestId", new Parameter().name(RequestIds.HEADER).in("header").required(false)
                        .description("An optional request id for correlating logs. It is reused if it matches the "
                                + "pattern. Otherwise a new id is generated; it never causes an error.")
                        .schema(ref("RequestId")))
                .addHeaders(RequestIds.HEADER, new Header().required(true)
                        .description("The id of this request, for correlating with service logs.")
                        .schema(ref("RequestId")))
                .addHeaders(RETRY_AFTER, new Header().required(true)
                        .description("The number of seconds to wait before trying again.")
                        .schema(type("integer").minimum(BigDecimal.ONE)))
                .addSchemas("RequestId", type("string").minLength(1).maxLength(64)
                        .pattern("^[A-Za-z0-9._-]{1,64}$"))
                .addSchemas("Problem", problemSchema())
                .addSchemas("ValidationProblem", validationProblemSchema())
                .addSchemas("MalformedRequestProblem", specialized(ProblemType.MALFORMED_REQUEST)
                        .description("A problem detail for a request that could not be read."));
        ModelConverters.getInstance(true).read(FieldError.class).forEach((name, schema) -> {
            schema.setRequired(List.of("field", "message"));
            components.addSchemas(name, schema);
        });

        components.addResponses("BadRequest", response(
                "The body is not readable JSON (`malformed-request`), or a field or the `Idempotency-Key` header is "
                        + "invalid (`validation-error`).",
                new JsonSchema().oneOf(List.of(ref("ValidationProblem"), ref("MalformedRequestProblem")))));
        components.addResponses("InvalidPeriod", response(
                "A date is malformed, `from` is later than `to`, or the period is longer than 366 days "
                        + "(`validation-error`), or the path is rejected before the code is looked at, for example "
                        + "because it contains an encoded slash, `%2F` (`malformed-request`). See the `code` "
                        + "parameter. A path is rejected before the API key is checked.",
                new JsonSchema().oneOf(List.of(ref("ValidationProblem"), ref("MalformedRequestProblem")))));
        components.addResponses("MalformedPath", response(
                "The path is rejected before the code is looked at, for example because it contains an encoded slash "
                        + "(`%2F`). See the `code` parameter. On management operations, this happens before the API "
                        + "key is checked.",
                ref("MalformedRequestProblem")));
        components.addResponses("Conflict", problem(
                "Either the alias is already the code of a link (`alias-taken`), or a request with the same "
                        + "`Idempotency-Key` is still being processed (`idempotency-in-progress`)."));
        components.addResponses("Unauthorized", problem(
                "The `X-API-Key` header is missing or its key is invalid or revoked. The response is the same "
                        + "whether or not the requested code exists."));
        components.addResponses("ManagedLinkNotFound", problem(
                "The code does not exist, or the link belongs to another API key. The two cases cannot be told "
                        + "apart from the response."));
        components.addResponses("LinkNotFound", problem(
                "No link has this code. This includes values that do not have the shape of a code, unless the "
                        + "path itself is rejected with 400."));
        components.addResponses("LinkGone", problem(
                "The link has expired, at its `expiresAt` or through lack of use, was deleted, or is blocked by an "
                        + "operator. The response is the same in every case and does not show which one applies."));
        components.addResponses("NotAcceptable", problem(
                "The request's `Accept` header does not allow `application/json`."));
        components.addResponses("ContentTooLarge", problem("The request body is larger than 16 KB."));
        components.addResponses("UnsupportedMediaType", problem(
                "The request body's content type is not `application/json`."));
        components.addResponses("IdempotencyKeyReused", problem(
                "The `Idempotency-Key` was already used by this API key for a completed create with a different "
                        + "body."));
        components.addResponses("TooManyRequests", retryable(
                "The rate limit was exceeded. Management operations are limited per API key, and redirects per "
                        + "client IP."));
        components.addResponses("InternalServerError", problem(
                "An unexpected error occurred. The response reveals no internal details."));
        components.addResponses("ServiceUnavailable", retryable(
                "The database is unavailable or too slow, or too many statistics requests are running."));
        addOperatorResponses(components);
        return components;
    }

    private static void addOperatorResponses(Components components) {
        components.addResponses("InvalidOperatorAction", response(
                "The body is not readable JSON (`malformed-request`), or the target or the reason is missing or "
                        + "invalid (`validation-error`). Nothing was changed or recorded. The body is validated "
                        + "before the target is looked up, so an invalid reason gets 400 whether or not the target "
                        + "exists.",
                new JsonSchema().oneOf(List.of(ref("ValidationProblem"), ref("MalformedRequestProblem")))));
        components.addResponses("InvalidOperatorLookup", response(
                "The query parameter that identifies the link or key is missing or empty.",
                ref("ValidationProblem")));
        components.addResponses("OperatorUnauthorized", problem(
                "The `X-Operator-Key` header is missing or its key is invalid. An API key is not accepted instead. "
                        + "Nothing was changed. The operator key is checked before the rest of the request, so the "
                        + "response is the same whether or not the link or key exists."));
        components.addResponses("OperatorLinkNotFound", problem(
                "No link has this code. Nothing was changed or recorded."));
        components.addResponses("KeyNotFound", problem(
                "No API key has this name. Nothing was changed or recorded."));
        components.addResponses("OperatorContentTooLarge", problem(
                "The request body is larger than 16 KB. Nothing was changed."));
        components.addResponses("OperatorUnsupportedMediaType", problem(
                "The request body's content type is not `application/json`. Nothing was changed."));
        components.addResponses("OperatorServiceUnavailable", retryable(
                "The database is unavailable or too slow, or another action on the same target is still running. A "
                        + "block or unblock is not confirmed. In rare cases it has still taken effect, because only "
                        + "the database's reply was lost. Look up the target to check, or repeat the action, which "
                        + "is harmless."));
    }

    private static ApiResponse problem(String description) {
        return response(description, ref("Problem"));
    }

    private static ApiResponse retryable(String description) {
        ApiResponse response = problem(description);
        response.addHeaderObject(RETRY_AFTER, new Header().$ref(HEADERS + RETRY_AFTER));
        return response;
    }

    private static ApiResponse response(String description, Schema<?> schema) {
        ApiResponse response = new ApiResponse().description(description).content(new Content()
                .addMediaType("application/problem+json", new MediaType().schema(schema)));
        response.addHeaderObject(RequestIds.HEADER, requestIdHeader());
        return response;
    }

    private static Header requestIdHeader() {
        return new Header().$ref(HEADERS + RequestIds.HEADER);
    }

    private static Schema<?> problemSchema() {
        Schema<Object> type = type("string").format("uri")
                .description("Identifies the kind of problem. Stable across releases. Only operator operations return "
                        + "`key-not-found`.");
        type.setEnum(Arrays.stream(ProblemType.values()).<Object>map(ProblemType::urn).toList());
        return type("object").description("An RFC 9457 problem detail.")
                .addProperty("type", type)
                .addProperty("title", type("string").minLength(1))
                .addProperty("status", type("integer")
                        .minimum(BigDecimal.valueOf(400)).maximum(BigDecimal.valueOf(599)))
                .addProperty("detail", type("string").minLength(1))
                .addProperty("instance", type("string").format("uri-reference")
                        .description("The path of the request, without its query string."))
                .required(List.of("type", "title", "status", "detail", "instance"));
    }

    private static Schema<?> validationProblemSchema() {
        Schema<?> schema = specialized(ProblemType.VALIDATION_ERROR)
                .description("A problem detail that names each invalid field or parameter.");
        schema.getAllOf().getLast()
                .addProperty("errors", type("array").items(ref("FieldError")).minItems(1))
                .required(List.of("errors"));
        return schema;
    }

    private static Schema<?> specialized(ProblemType problem) {
        Schema<Object> type = type("string");
        type.setConst(problem.urn());
        Schema<Object> status = type("integer");
        status.setConst(problem.status());
        return new JsonSchema().allOf(List.of(ref("Problem"),
                type("object").addProperty("type", type).addProperty("status", status)));
    }

    @SuppressWarnings("unchecked")
    private static Schema<Object> type(String type) {
        Schema<Object> schema = new JsonSchema();
        schema.setTypes(Set.of(type));
        return schema;
    }

    @SuppressWarnings("rawtypes")
    private static Schema ref(String name) {
        return new JsonSchema().$ref(SCHEMAS + name);
    }
}
