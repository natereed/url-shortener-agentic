package com.example.shortener.analytics;

import com.example.shortener.analytics.ClickMetrics.DropReason;
import com.example.shortener.config.ShortenerProperties;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Writes queued clicks to the database in batches, on one background thread. It stops
 * after the web server, and first writes what is left in the queue, up to a time limit.
 */
@Component
class ClickWriter implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ClickWriter.class);

    /** Higher phases stop first, so no request can add a click once the writer stops. */
    static final int PHASE = WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE - 1024;

    private final ClickQueue queue;
    private final ClickStore store;
    private final ClickMetrics metrics;
    private final ShortenerProperties.Clicks settings;
    private volatile Run current;

    ClickWriter(ClickQueue queue, ClickStore store, ClickMetrics metrics, ShortenerProperties properties) {
        this.queue = queue;
        this.store = store;
        this.metrics = metrics;
        this.settings = properties.clicks();
    }

    @Override
    public int getPhase() {
        return PHASE;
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

    @Override
    public void stop() {
        Run run = current;
        if (run == null) {
            return;
        }
        run.stopping = true;
        queue.wakeUp();
        try {
            run.thread.join(settings.drainLimit());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        run.abandonRest();
        current = null;
    }

    /** One start-to-stop cycle. A writer can be started again after it was stopped. */
    private final class Run implements Runnable {

        private final Thread thread = Thread.ofPlatform().name("click-writer").daemon().unstarted(this);
        private volatile boolean stopping;

        // Guarded by this, so that each click is counted once even if the time limit passes during an insert.
        private boolean abandoned;
        private int inProgress;

        @Override
        public void run() {
            try {
                while (!stopping) {
                    queue.awaitBatch(settings.flushInterval());
                    write(takeBatch());
                }
                for (List<ClickEvent> batch = takeBatch(); !batch.isEmpty(); batch = takeBatch()) {
                    write(batch);
                }
            } catch (InterruptedException e) {
                // Only abandonRest interrupts this thread, and it has counted the remaining clicks.
            }
        }

        private void write(List<ClickEvent> batch) throws InterruptedException {
            if (batch.isEmpty()) {
                return;
            }
            Duration delay = settings.retryDelay();
            for (int attempt = 1; ; attempt++) {
                try {
                    store.insert(batch);
                    if (finishBatch()) {
                        metrics.written(batch.size());
                    }
                    return;
                } catch (RuntimeException e) {
                    if (attempt >= settings.insertAttempts()) {
                        if (finishBatch()) {
                            metrics.dropped(DropReason.INSERT_FAILED, batch.size());
                            // The message could quote row values.
                            log.warn("Dropped {} clicks after {} failed inserts: {}", batch.size(), attempt,
                                    e.getClass().getSimpleName());
                        }
                        return;
                    }
                }
                Thread.sleep(delay);
                delay = delay.multipliedBy(2);
            }
        }

        private synchronized List<ClickEvent> takeBatch() {
            List<ClickEvent> batch = abandoned ? List.of() : queue.takeBatch();
            inProgress = batch.size();
            return batch;
        }

        /** Returns false if the batch was already counted as dropped. */
        private synchronized boolean finishBatch() {
            inProgress = 0;
            return !abandoned;
        }

        private synchronized void abandonRest() {
            abandoned = true;
            thread.interrupt();
            int lost = inProgress + queue.discardAll();
            if (lost > 0) {
                metrics.dropped(DropReason.SHUTDOWN, lost);
                log.warn("Dropped {} clicks that were not written within the shutdown limit", lost);
            }
        }
    }
}
