package com.example.shortener.ratelimit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Token buckets, one for each client, that refill continuously. The number of buckets is
 * bounded so that requests from very many addresses cannot use up the memory.
 */
class RateLimiter {

    /** How many of the least recently used buckets to examine for a full one before evicting. */
    private static final int EVICTION_SCAN = 50;

    private final int capacity;
    private final double tokensPerNano;
    private final int maxBuckets;
    private final LongSupplier nanoTime;
    private final Counter rejections;

    /** Ordered from the least to the most recently used. */
    private final Map<Object, Bucket> buckets = new LinkedHashMap<>(16, 0.75f, true);

    private static final class Bucket {
        private double tokens;
        private long updatedAt;
    }

    RateLimiter(String name, int perMinute, int maxBuckets, LongSupplier nanoTime, MeterRegistry metrics) {
        this.capacity = perMinute;
        this.tokensPerNano = (double) perMinute / TimeUnit.MINUTES.toNanos(1);
        this.maxBuckets = maxBuckets;
        this.nanoTime = nanoTime;
        this.rejections = Counter.builder("shortener.rate.limited")
                .description("Requests rejected by a rate limit")
                .tag("limiter", name)
                .register(metrics);
    }

    /** Takes a token for the client. Returns 0 if there was one, or the seconds until there will be. */
    synchronized long tryAcquire(Object client) {
        long now = nanoTime.getAsLong();
        Bucket bucket = buckets.get(client);
        if (bucket == null) {
            if (buckets.size() >= maxBuckets) {
                evict(now);
            }
            bucket = new Bucket();
            bucket.tokens = capacity;
            bucket.updatedAt = now;
            buckets.put(client, bucket);
        }
        bucket.tokens = tokensAt(bucket, now);
        bucket.updatedAt = now;
        if (bucket.tokens >= 1) {
            bucket.tokens--;
            return 0;
        }
        rejections.increment();
        double waitNanos = (1 - bucket.tokens) / tokensPerNano;
        return Math.max(1, (long) Math.ceil(waitNanos / TimeUnit.SECONDS.toNanos(1)));
    }

    synchronized int bucketCount() {
        return buckets.size();
    }

    /** Prefers a full bucket, because forgetting it changes nothing for its client. */
    private void evict(long now) {
        Iterator<Map.Entry<Object, Bucket>> oldestFirst = buckets.entrySet().iterator();
        Object victim = null;
        for (int i = 0; i < EVICTION_SCAN && oldestFirst.hasNext(); i++) {
            Map.Entry<Object, Bucket> entry = oldestFirst.next();
            if (victim == null) {
                victim = entry.getKey();
            }
            if (tokensAt(entry.getValue(), now) >= capacity) {
                victim = entry.getKey();
                break;
            }
        }
        buckets.remove(victim);
    }

    private double tokensAt(Bucket bucket, long now) {
        return Math.min(capacity, bucket.tokens + (now - bucket.updatedAt) * tokensPerNano);
    }
}
