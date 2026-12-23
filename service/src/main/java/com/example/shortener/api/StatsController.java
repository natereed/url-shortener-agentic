package com.example.shortener.api;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import com.example.shortener.analytics.StatsService;
import com.example.shortener.links.Owner;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Statistics")
@SecurityRequirement(name = OpenApiConfig.API_KEY_SCHEME)
class StatsController {

    private static final String DATE_PATTERN = "^[0-9]{4}-[0-9]{2}-[0-9]{2}$";

    private final StatsService stats;

    StatsController(StatsService stats) {
        this.stats = stats;
    }

    @GetMapping(path = "/api/v1/links/{code}/stats", produces = APPLICATION_JSON_VALUE)
    @Operation(operationId = "getLinkStats", summary = "Get a link's click statistics", description = """
            Returns click statistics for a period of whole UTC days. Every figure is limited to that period. \
            Statistics stay available after the link expires or is blocked or deleted.

            | Given | Period |
            |---|---|
            | Neither `from` nor `to` | Today and the 29 days before it |
            | Only `to` | The 30 days ending on `to` |
            | Only `from` | From `from` to today |
            | Both | From `from` to `to`, both inclusive |

            The period may be at most 366 days. It is validated before the link is looked up, so an invalid period \
            gets 400 whether or not the code exists.

            Clicks are written in the background and normally appear within 5 seconds. Some clicks may be lost under \
            overload or in a crash.""")
    @ApiResponse(responseCode = "200", description = "Statistics for the period.")
    @ApiResponse(responseCode = "400", ref = OpenApiConfig.RESPONSES + "InvalidPeriod")
    @ApiResponse(responseCode = "401", ref = OpenApiConfig.RESPONSES + "Unauthorized")
    @ApiResponse(responseCode = "404", ref = OpenApiConfig.RESPONSES + "ManagedLinkNotFound")
    @ApiResponse(responseCode = "406", ref = OpenApiConfig.RESPONSES + "NotAcceptable")
    @ApiResponse(responseCode = "429", ref = OpenApiConfig.RESPONSES + "TooManyRequests")
    @ApiResponse(responseCode = "500", ref = OpenApiConfig.RESPONSES + "InternalServerError")
    @ApiResponse(responseCode = "503", ref = OpenApiConfig.RESPONSES + "ServiceUnavailable")
    LinkStatsResponse get(
            @Parameter(hidden = true) @AuthenticationPrincipal Owner owner,
            @CodeParameter @PathVariable String code,
            @Parameter(name = "from", in = ParameterIn.QUERY, example = "2030-01-01",
                    description = "First day of the period, in UTC, inclusive. Must not be later than the last day "
                            + "of the period.",
                    schema = @Schema(type = "string", format = "date", minLength = 10, maxLength = 10,
                            pattern = DATE_PATTERN))
            @RequestParam(required = false) String from,
            @Parameter(name = "to", in = ParameterIn.QUERY, example = "2030-01-03",
                    description = "Last day of the period, in UTC, inclusive.",
                    schema = @Schema(type = "string", format = "date", minLength = 10, maxLength = 10,
                            pattern = DATE_PATTERN))
            @RequestParam(required = false) String to) {
        return LinkStatsResponse.of(stats.get(owner, code, from, to));
    }
}
