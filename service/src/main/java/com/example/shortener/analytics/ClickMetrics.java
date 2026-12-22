package com.example.shortener.analytics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class ClickMetrics {

    enum DropReason { QUEUE_FULL, INSERT_FAILED, SHUTDOWN }

    private final Counter written;
    private final Map<DropReason, Counter> dropped = new EnumMap<>(DropReason.class);

    ClickMetrics(MeterRegistry registry, ClickQueue queue) {
        Gauge.builder("shortener.click.queue.depth", queue, ClickQueue::size)
                .description("Clicks waiting to be written")
                .register(registry);
        this.written = Counter.builder("shortener.clicks.written")
                .description("Clicks stored in the database")
                .register(registry);
        for (DropReason reason : DropReason.values()) {
            dropped.put(reason, Counter.builder("shortener.clicks.dropped")
                    .description("Clicks lost before they were stored")
                    .tag("reason", reason.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
    }

    void written(int clicks) {
        written.increment(clicks);
    }

    void dropped(DropReason reason, int clicks) {
        dropped.get(reason).increment(clicks);
    }
}
