package com.example.shortener.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.shortener.TestProperties;
import com.example.shortener.links.LinkException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** There are four permits, and a key can hold two of them. */
class StatsPermitsTest {

    private final StatsPermits permits = new StatsPermits(TestProperties.with("", List.of()));

    private void assertBusy(long key) {
        assertThatThrownBy(() -> permits.run(key, () -> "done"))
                .isInstanceOfSatisfying(LinkException.class,
                        e -> assertThat(e.reason()).isEqualTo(LinkException.Reason.BUSY));
    }

    @Test
    @DisplayName("M-52: a key gets two permits, all keys together get four, and permits are returned")
    void limits() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                hold(executor, 1, release);
                assertBusy(1);
                assertThat(permits.<String>run(2, () -> "done")).isEqualTo("done");
                hold(executor, 2, release);
                assertBusy(3);
            } finally {
                release.countDown();
            }
        }
        assertThatThrownBy(() -> permits.run(1, () -> {
            throw new IllegalArgumentException();
        })).isInstanceOf(IllegalArgumentException.class);
        for (int i = 0; i < 5; i++) {
            assertThat(permits.<String>run(1, () -> "done")).isEqualTo("done");
        }
    }

    /** Takes both of a key's permits until released. */
    private void hold(ExecutorService executor, long key, CountDownLatch release) throws InterruptedException {
        CountDownLatch held = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) {
            executor.submit(() -> permits.run(key, () -> {
                held.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
        }
        held.await();
    }
}
