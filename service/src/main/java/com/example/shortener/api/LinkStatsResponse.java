package com.example.shortener.api;

import com.example.shortener.analytics.LinkStats;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.LocalDate;
import java.util.List;

@Schema(name = "LinkStats")
record LinkStatsResponse(
        @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 3, maxLength = 32,
                pattern = OpenApiConfig.CODE_PATTERN, example = "1000", description = "The link's code.")
        String code,

        @Schema(requiredMode = RequiredMode.REQUIRED, format = "date", example = "2030-01-01",
                description = "First day of the period used, inclusive.")
        LocalDate from,

        @Schema(requiredMode = RequiredMode.REQUIRED, format = "date", example = "2030-01-03",
                description = "Last day of the period used, inclusive.")
        LocalDate to,

        @Schema(requiredMode = RequiredMode.REQUIRED, minimum = "0", example = "17",
                description = "Clicks in the period. Equals the sum of `clicksPerDay`.")
        long totalClicks,

        @Schema(requiredMode = RequiredMode.REQUIRED, minimum = "0", example = "9",
                description = "Distinct visitors over the whole period, not the sum of daily counts. This is an "
                        + "estimate based on a salted hash of IP and user agent.")
        long uniqueVisitors,

        @ArraySchema(minItems = 1, maxItems = 366, arraySchema = @Schema(requiredMode = RequiredMode.REQUIRED,
                description = "One entry for every day in the period, in date order, including days with no clicks."))
        List<DailyClicks> clicksPerDay,

        @ArraySchema(maxItems = 10, arraySchema = @Schema(requiredMode = RequiredMode.REQUIRED,
                description = "Up to 10 referrer hosts, highest count first. Clicks without a referrer are not "
                        + "listed here; see `directClicks`."))
        List<ReferrerClicks> topReferrers,

        @Schema(requiredMode = RequiredMode.REQUIRED, minimum = "0", example = "6",
                description = "Clicks in the period that had no referrer.")
        long directClicks) {

    @Schema(name = "DailyClicks")
    record DailyClicks(
            @Schema(requiredMode = RequiredMode.REQUIRED, format = "date", example = "2030-01-01",
                    description = "A UTC day.")
            LocalDate date,

            @Schema(requiredMode = RequiredMode.REQUIRED, minimum = "0", example = "12",
                    description = "Clicks on that UTC day.")
            long clicks) {
    }

    @Schema(name = "ReferrerClicks")
    record ReferrerClicks(
            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 255,
                    example = "news.example.org",
                    description = "The referrer's host. Its path and query are never stored.")
            String host,

            @Schema(requiredMode = RequiredMode.REQUIRED, minimum = "1", example = "8",
                    description = "Clicks from that host in the period.")
            long clicks) {
    }

    static LinkStatsResponse of(LinkStats stats) {
        return new LinkStatsResponse(stats.code(), stats.from(), stats.to(), stats.totalClicks(),
                stats.uniqueVisitors(),
                stats.clicksPerDay().stream().map(day -> new DailyClicks(day.date(), day.clicks())).toList(),
                stats.topReferrers().stream().map(entry -> new ReferrerClicks(entry.host(), entry.clicks())).toList(),
                stats.directClicks());
    }
}
