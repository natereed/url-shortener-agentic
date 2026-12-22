package com.example.shortener.analytics;

import com.example.shortener.analytics.ClickMetrics.DropReason;
import com.example.shortener.redirects.Click;
import com.example.shortener.redirects.ClickRecorder;
import java.time.temporal.ChronoUnit;
import org.springframework.stereotype.Component;

/** Removes the raw personal data from a click and queues the rest. Never waits: a full queue drops the click. */
@Component
class QueueingClickRecorder implements ClickRecorder {

    private final VisitorHasher hasher;
    private final ClickQueue queue;
    private final ClickMetrics metrics;

    QueueingClickRecorder(VisitorHasher hasher, ClickQueue queue, ClickMetrics metrics) {
        this.hasher = hasher;
        this.queue = queue;
        this.metrics = metrics;
    }

    @Override
    public void record(Click click) {
        ClickEvent event = new ClickEvent(
                click.linkId(),
                // The database would round, which could move a click into the next day.
                click.clickedAt().truncatedTo(ChronoUnit.MICROS),
                ReferrerHosts.hostOf(click.referrer()),
                hasher.hash(click.clientIp(), click.userAgent()));
        if (!queue.offer(event)) {
            metrics.dropped(DropReason.QUEUE_FULL, 1);
        }
    }
}
