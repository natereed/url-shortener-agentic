package com.example.shortener.api;

import com.example.shortener.links.InvalidRequestException.FieldError;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * An RFC 9457 problem response. It writes itself, so that controllers, filters and the
 * web server's error valve all produce the same format whatever the Accept header says.
 */
public record Problem(ProblemType type, String detail, List<FieldError> errors, Map<String, String> headers) {

    private static final JsonMapper JSON = new JsonMapper();
    private static final int RETRY_UNAVAILABLE_SECONDS = 5;

    public static Problem of(ProblemType type) {
        return of(type, type.detail());
    }

    public static Problem of(ProblemType type, String detail) {
        return new Problem(type, detail, List.of(), type == ProblemType.SERVICE_UNAVAILABLE
                ? Map.of("Retry-After", Integer.toString(RETRY_UNAVAILABLE_SECONDS)) : Map.of());
    }

    public static Problem invalid(List<FieldError> errors) {
        return new Problem(ProblemType.VALIDATION_ERROR, ProblemType.VALIDATION_ERROR.detail(), errors, Map.of());
    }

    public static Problem rateLimited(long retryAfterSeconds) {
        return new Problem(ProblemType.RATE_LIMITED, ProblemType.RATE_LIMITED.detail(), List.of(),
                Map.of("Retry-After", Long.toString(retryAfterSeconds)));
    }

    public Problem withHeader(String name, String value) {
        Map<String, String> all = new LinkedHashMap<>(headers);
        all.put(name, value);
        return new Problem(type, detail, errors, all);
    }

    public void write(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.resetBuffer();
        response.setStatus(type.status());
        headers.forEach(response::setHeader);
        response.setContentType("application/problem+json");
        byte[] body = json(type.status(), request.getRequestURI()).getBytes(StandardCharsets.UTF_8);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    /** @param path the request's path, without its query string because that can hold private data */
    String json(int status, String path) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", type.urn());
        body.put("title", type.title());
        body.put("status", status);
        body.put("detail", detail);
        body.put("instance", path == null || path.isEmpty() ? "/" : path);
        if (!errors.isEmpty()) {
            body.put("errors", errors);
        }
        return JSON.writeValueAsString(body);
    }
}
