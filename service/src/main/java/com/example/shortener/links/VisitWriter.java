package com.example.shortener.links;

import com.example.shortener.config.BackgroundWriter;
import com.example.shortener.config.ShortenerProperties;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Stores the waiting visits every second, on a thread of its own, so that trouble with clicks does not
 * delay them. Visits that cannot be stored wait for the next round, however often that happens.
 */
@Component
class VisitWriter implements BackgroundWriter {

    private static final Logger log = LoggerFactory.getLogger(VisitWriter.class);

    /** Not configurable, because a long interval would use up the grace period. */
    private static final Duration INTERVAL = Duration.ofSeconds(1);

    /** Small enough that one transaction finishes well within its time limit. */
    static final int GROUP_SIZE = 500;

    private final VisitTracker tracker;
    private final VisitStore store;
    private final VisitMetrics metrics;
    private final Duration drainLimit;
    private volatile Run current;
    private boolean failing;

    VisitWriter(VisitTracker tracker, VisitStore store, VisitMetrics metrics, ShortenerProperties properties) {
        this.tracker = tracker;
        this.store = store;
        this.metrics = metrics;
        this.drainLimit = properties.clicks().drainLimit();
    }

    /** Tries once to store every waiting visit. A group that fails does not hold up the others. */
    synchronized void storeWaiting() {
        List<Visit> visits = tracker.waiting();
        RuntimeException failure = null;
        for (int start = 0; start < visits.size(); start += GROUP_SIZE) {
            List<Visit> group = visits.subList(start, Math.min(start + GROUP_SIZE, visits.size()));
            try {
                VisitStore.Result result = store.store(group);
                group.stream().filter(visit -> result.handled().contains(visit.linkId())).forEach(tracker::remove);
                metrics.handled(result);
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        // Logged once for each failure period rather than every second.
        if (failure != null && !failing) {
            log.warn("Could not store visits, will keep trying: {}", failure.getClass().getSimpleName());
        } else if (failure == null && failing) {
            log.info("Visits are being stored again");
        }
        failing = failure != null;
    }

    @Override
    public boolean isRunning() {
        return current != null;
    }

    @Override
    public void start() {
        if (current == null) {
            current = new Run();
            current.thread.start();
        }
    }

    /** Stores what is left, for as long as the drain limit allows. */
    @Override
    public void stop() {
        Run run = current;
        if (run == null) {
            return;
        }
        run.stopping.countDown();
        try {
            run.thread.join(drainLimit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        run.abandoned = true;
        run.thread.interrupt();
        int lost = tracker.size();
        if (lost > 0) {
            log.warn("The latest visits to {} links were not stored within the shutdown limit", lost);
        }
        current = null;
    }

    /** One start-to-stop cycle. A writer can be started again after it was stopped. */
    private final class Run implements Runnable {

        private final Thread thread = Thread.ofPlatform().name("visit-writer").daemon().unstarted(this);
        private final CountDownLatch stopping = new CountDownLatch(1);
        private volatile boolean abandoned;

        @Override
        public void run() {
            try {
                while (!stopping.await(INTERVAL.toMillis(), TimeUnit.MILLISECONDS)) {
                    storeWaiting();
                }
                storeWaiting();
                while (tracker.size() > 0 && !abandoned) {
                    Thread.sleep(INTERVAL);
                    storeWaiting();
                }
            } catch (InterruptedException e) {
                // Only stop interrupts this thread, once the time limit has passed.
            }
        }
    }
}
