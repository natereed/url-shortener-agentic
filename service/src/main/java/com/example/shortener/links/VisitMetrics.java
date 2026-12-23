package com.example.shortener.links;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
class VisitMetrics {

    private final Counter stored;
    private final Counter rejected;

    VisitMetrics(MeterRegistry registry, VisitTracker tracker, Clock clock) {
        Gauge.builder("shortener.visits.waiting", tracker, VisitTracker::size)
                .description("Links with idle expiry whose latest visit is not stored yet")
                .register(registry);
        TimeGauge.builder("shortener.visits.oldest.age", tracker, TimeUnit.MILLISECONDS, visits -> visits.oldest()
                        .map(oldest -> Math.max(0, Duration.between(oldest, clock.instant()).toMillis())).orElse(0L))
                .description("How long the oldest visit has been waiting. Links in use can expire if this "
                        + "reaches the grace period")
                .register(registry);
        this.stored = Counter.builder("shortener.visits.stored")
                .description("Updates of a link's latest visit")
                .register(registry);
        this.rejected = Counter.builder("shortener.visits.rejected")
                .description("Visits not stored because the link had stopped or was about to")
                .register(registry);
    }

    void handled(VisitStore.Result result) {
        stored.increment(result.stored());
        rejected.increment(result.rejected());
    }
}
