package com.example.shortener.api;

/** The kinds of problem in the API contract. The URN is the stable identifier for clients. */
public enum ProblemType {
    VALIDATION_ERROR("validation-error", 400, "Validation failed", "One or more values are invalid."),
    MALFORMED_REQUEST("malformed-request", 400, "Malformed request", "The request could not be read."),
    UNAUTHORIZED("unauthorized", 401, "Unauthorized", "A valid API key is required in the X-API-Key header."),
    NOT_FOUND("not-found", 404, "Not found", "There is no resource at this path."),
    LINK_NOT_FOUND("link-not-found", 404, "Link not found", "No link was found for this code."),
    KEY_NOT_FOUND("key-not-found", 404, "API key not found", "No API key was found with this name."),
    METHOD_NOT_ALLOWED("method-not-allowed", 405, "Method not allowed", "This resource does not support the method."),
    NOT_ACCEPTABLE("not-acceptable", 406, "Not acceptable", "This resource is only available as application/json."),
    ALIAS_TAKEN("alias-taken", 409, "Alias already taken", "The requested alias is already in use."),
    IDEMPOTENCY_IN_PROGRESS("idempotency-in-progress", 409, "Request in progress",
            "A request with this Idempotency-Key is still being processed."),
    LINK_GONE("link-gone", 410, "Link no longer available", "This link has expired or was deleted."),
    CONTENT_TOO_LARGE("content-too-large", 413, "Content too large", "The request body exceeds the size limit."),
    UNSUPPORTED_MEDIA_TYPE("unsupported-media-type", 415, "Unsupported media type",
            "The request body must be application/json."),
    IDEMPOTENCY_KEY_REUSED("idempotency-key-reused", 422, "Idempotency key reused",
            "This Idempotency-Key was already used with a different request body."),
    RATE_LIMITED("rate-limited", 429, "Too many requests", "The rate limit was exceeded. Try again later."),
    INTERNAL_ERROR("internal-error", 500, "Internal server error", "An unexpected error occurred."),
    SERVICE_UNAVAILABLE("service-unavailable", 503, "Service unavailable",
            "The service is temporarily unavailable. Try again later.");

    private final String urn;
    private final int status;
    private final String title;
    private final String detail;

    ProblemType(String name, int status, String title, String detail) {
        this.urn = "urn:shortener:problem:" + name;
        this.status = status;
        this.title = title;
        this.detail = detail;
    }

    public String urn() {
        return urn;
    }

    public int status() {
        return status;
    }

    public String title() {
        return title;
    }

    public String detail() {
        return detail;
    }

    /** The closest type for an error status that was set by the framework or the web server. */
    static ProblemType forStatus(int status) {
        return switch (status) {
            case 401 -> UNAUTHORIZED;
            case 404 -> NOT_FOUND;
            case 405 -> METHOD_NOT_ALLOWED;
            case 406 -> NOT_ACCEPTABLE;
            case 413 -> CONTENT_TOO_LARGE;
            case 415 -> UNSUPPORTED_MEDIA_TYPE;
            case 429 -> RATE_LIMITED;
            case 503 -> SERVICE_UNAVAILABLE;
            default -> status < 500 ? MALFORMED_REQUEST : INTERNAL_ERROR;
        };
    }
}
