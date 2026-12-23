package com.example.shortener.redirects;

import com.example.shortener.api.CodeParameter;
import com.example.shortener.api.OpenApiConfig;
import com.example.shortener.links.Link;
import com.example.shortener.links.LinkException;
import com.example.shortener.links.LinkService;
import com.example.shortener.links.LinkState;
import com.example.shortener.security.ClientIpResolver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Redirects")
class RedirectController {

    private static final Logger log = LoggerFactory.getLogger(RedirectController.class);

    private final LinkService links;
    private final ClickRecorder clicks;
    private final ClientIpResolver clientIps;
    private final Clock clock;
    private final Counter redirected;
    private final Counter notFound;
    private final Counter gone;

    RedirectController(LinkService links, ClickRecorder clicks, ClientIpResolver clientIps, Clock clock,
            MeterRegistry metrics) {
        this.links = links;
        this.clicks = clicks;
        this.clientIps = clientIps;
        this.clock = clock;
        this.redirected = outcome(metrics, "redirected");
        this.notFound = outcome(metrics, "not_found");
        this.gone = outcome(metrics, "gone");
    }

    private static Counter outcome(MeterRegistry metrics, String outcome) {
        return Counter.builder("shortener.redirects")
                .description("Redirect requests by outcome")
                .tag("outcome", outcome)
                .register(metrics);
    }

    @GetMapping("/{code}")
    @Operation(operationId = "followLink", summary = "Redirect to the long URL", security = {}, description = """
            Redirects a visitor to the link's long URL. No API key is needed.

            Each 302 records one click, unless the click queue is full. Other responses record none. Requests are \
            rate-limited per client IP, and those ending in 404 or 410 count towards the limit.

            If the link has idle expiry, each 302 also restarts its idle period, even if the click is not recorded. \
            Other responses do not.

            `HEAD` returns the same status and headers but records no click and does not restart the idle period.""")
    @ApiResponse(responseCode = "302", description = "The link is active. The response has no body.",
            content = @Content,
            headers = {
                @Header(name = "Location", required = true,
                        description = "The long URL exactly as submitted, including any fragment.",
                        schema = @Schema(type = "string", format = "uri", maxLength = 2048,
                                pattern = OpenApiConfig.LONG_URL_PATTERN)),
                @Header(name = "Cache-Control", required = true,
                        description = "Prevents caching, so later clicks are counted and deletion, expiry or a block "
                                + "takes effect immediately.",
                        schema = @Schema(type = "string", _const = "no-store"))
            })
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "MalformedPath")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "LinkNotFound")
    @ApiResponse(responseCode = "410", ref = OpenApiConfig.RESPONSES + "LinkGone")
    @ApiResponse(responseCode = "429", ref = OpenApiConfig.RESPONSES + "TooManyRequests")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "ServiceUnavailable")
    ResponseEntity<Void> follow(@CodeParameter @PathVariable String code,
            @Parameter(hidden = true) HttpServletRequest request) {
        Instant now = clock.instant();
        Link link = links.findForRedirect(code, now).orElse(null);
        if (link == null) {
            notFound.increment();
            throw new LinkException(LinkException.Reason.NOT_FOUND);
        }
        if (link.state() != LinkState.ACTIVE) {
            gone.increment();
            throw new LinkException(LinkException.Reason.GONE);
        }
        redirected.increment();
        if (request.getMethod().equals("GET")) {
            // First, and apart from the click, because a click may be dropped but a visit must count.
            links.recordVisit(link, now);
            recordClick(link, now, request);
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, link.url())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    private void recordClick(Link link, Instant now, HttpServletRequest request) {
        try {
            clicks.record(new Click(link.id(), now, clientIps.resolve(request),
                    request.getHeader(HttpHeaders.USER_AGENT), request.getHeader(HttpHeaders.REFERER)));
        } catch (RuntimeException e) {
            // Analytics must never break a redirect. The message could quote personal data.
            log.warn("Could not record a click: {}", e.getClass().getSimpleName());
        }
    }
}
