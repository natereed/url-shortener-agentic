package com.example.shortener.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RateLimiterTest {

    private final AtomicLong time = new AtomicLong();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    private RateLimiter limiter(int perMinute, int maxBuckets) {
        return new RateLimiter("test", perMinute, maxBuckets, time::get, metrics);
    }

    @Test
    @DisplayName("FR-52, FR-53, NFR-24: allows the limit, then rejects until a token is back")
    void limits() {
        RateLimiter limiter = limiter(6, 10);
        for (int i = 0; i < 6; i++) {
            assertThat(limiter.tryAcquire("a")).isZero();
        }
        assertThat(limiter.tryAcquire("a")).isEqualTo(10);
        assertThat(limiter.tryAcquire("b")).isZero();
        assertThat(metrics.get("shortener.rate.limited").tag("limiter", "test").counter().count()).isEqualTo(1);

        time.addAndGet(TimeUnit.SECONDS.toNanos(4));
        assertThat(limiter.tryAcquire("a")).isEqualTo(6);
        time.addAndGet(TimeUnit.SECONDS.toNanos(6) + 1_000);
        assertThat(limiter.tryAcquire("a")).isZero();
        assertThat(limiter.tryAcquire("a")).isPositive();
    }

    @Test
    @DisplayName("M-36: the number of buckets is bounded and new clients are still served")
    void boundsBuckets() {
        RateLimiter limiter = limiter(2, 100);
        for (int i = 0; i < 10_000; i++) {
            assertThat(limiter.tryAcquire(i)).isZero();
            assertThat(limiter.bucketCount()).isLessThanOrEqualTo(100);
        }
    }

    @Test
    @DisplayName("M-36: a refilled bucket is evicted before one that is still in use")
    void evictsFullBucketsFirst() {
        RateLimiter limiter = limiter(60, 2);
        for (int i = 0; i < 61; i++) {
            limiter.tryAcquire("exhausted");
        }
        limiter.tryAcquire("light");
        time.addAndGet(TimeUnit.SECONDS.toNanos(2));
        limiter.tryAcquire("new"); // "light" is full again, although "exhausted" is older.
        limiter.tryAcquire("exhausted");
        limiter.tryAcquire("exhausted");
        assertThat(limiter.tryAcquire("exhausted")).isPositive();
    }

    @Test
    @DisplayName("M-35: a /64 shares a bucket, and IPv4-mapped addresses count as IPv4")
    void groupsAddresses() {
        assertThat(bucket("2001:db8:1:2::1")).isEqualTo(bucket("2001:db8:1:2:ffff::9"));
        assertThat(bucket("2001:db8:1:2::1")).isNotEqualTo(bucket("2001:db8:1:3::1"));
        assertThat(bucket("::ffff:192.0.2.1")).isEqualTo(bucket("192.0.2.1"))
                .isNotEqualTo(bucket("::ffff:192.0.2.2"));
    }

    private static String bucket(String address) {
        return RedirectLimitFilter.bucketFor(InetAddress.ofLiteral(address));
    }
}
