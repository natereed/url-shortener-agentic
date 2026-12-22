package com.example.shortener.analytics;

import com.example.shortener.config.ShortenerProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** Holds clicks between the redirects and the single {@link ClickWriter}. It never grows past its capacity. */
@Component
class ClickQueue {

    private final BlockingQueue<ClickEvent> events;
    private final int batchSize;
    private final Semaphore wakeUps = new Semaphore(0);

    ClickQueue(ShortenerProperties properties) {
        this.events = new ArrayBlockingQueue<>(properties.clicks().queueCapacity());
        this.batchSize = properties.clicks().batchSize();
    }

    /** Adds a click without waiting. Returns false if the queue is full. */
    boolean offer(ClickEvent event) {
        if (!events.offer(event)) {
            return false;
        }
        if (events.size() >= batchSize) {
            wakeUp();
        }
        return true;
    }

    /** Waits until a full batch is ready, the time is up, or {@link #wakeUp} is called. */
    void awaitBatch(Duration limit) throws InterruptedException {
        if (events.size() < batchSize) {
            wakeUps.tryAcquire(limit.toNanos(), TimeUnit.NANOSECONDS);
        }
        wakeUps.drainPermits();
    }

    void wakeUp() {
        wakeUps.release();
    }

    /** Removes up to one batch of clicks, oldest first, without waiting. */
    List<ClickEvent> takeBatch() {
        List<ClickEvent> batch = new ArrayList<>();
        events.drainTo(batch, batchSize);
        return batch;
    }

    /** Empties the queue and returns how many clicks it held. */
    int discardAll() {
        return events.drainTo(new ArrayList<>());
    }

    int size() {
        return events.size();
    }
}
