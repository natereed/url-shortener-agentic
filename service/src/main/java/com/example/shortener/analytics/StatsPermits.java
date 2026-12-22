package com.example.shortener.analytics;

import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.links.LinkException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Limits how many statistics requests run at once, so that they cannot use up the database
 * connections that redirects need. One API key can only take some of the permits.
 */
@Component
class StatsPermits {

    private final Semaphore all;
    private final Map<Long, Semaphore> byKey = new ConcurrentHashMap<>();
    private final int perKey;
    private final long waitNanos;

    StatsPermits(ShortenerProperties properties) {
        this.all = new Semaphore(properties.stats().maxConcurrent(), true);
        this.perKey = properties.stats().maxConcurrentPerKey();
        this.waitNanos = properties.stats().permitTimeout().toNanos();
    }

    /** Runs the work with a permit, or throws a "busy" exception if none becomes free in time. */
    <T> T run(long apiKeyId, Supplier<T> work) {
        long deadline = System.nanoTime() + waitNanos;
        Semaphore own = byKey.computeIfAbsent(apiKeyId, id -> new Semaphore(perKey, true));
        // The key's own limit comes first, so that its waiting requests do not hold shared permits.
        acquire(own, deadline);
        try {
            acquire(all, deadline);
            try {
                return work.get();
            } finally {
                all.release();
            }
        } finally {
            own.release();
        }
    }

    private static void acquire(Semaphore permits, long deadline) {
        try {
            if (permits.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new LinkException(LinkException.Reason.BUSY);
    }
}
