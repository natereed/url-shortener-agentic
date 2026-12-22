package com.example.shortener.analytics;

import java.time.LocalDate;
import java.util.List;

/** A link's statistics for a period of whole UTC days. Every figure is limited to that period. */
public record LinkStats(
        String code,
        LocalDate from,
        LocalDate to,
        long totalClicks,
        long uniqueVisitors,
        List<DailyClicks> clicksPerDay,
        List<ReferrerClicks> topReferrers,
        long directClicks) {

    public record DailyClicks(LocalDate date, long clicks) {
    }

    public record ReferrerClicks(String host, long clicks) {
    }
}
