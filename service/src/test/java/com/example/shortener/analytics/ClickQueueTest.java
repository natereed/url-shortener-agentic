package com.example.shortener.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.TestProperties;
import com.example.shortener.redirects.Click;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The queue holds 10 clicks and hands out batches of 5. Nothing reads it unless the test does. */
class ClickQueueTest {

    private static final Duration LONG = Duration.ofSeconds(30);

    private final ClickQueue queue = new ClickQueue(TestProperties.with("", List.of()));
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final QueueingClickRecorder recorder = new QueueingClickRecorder(
            new VisitorHasher(TestProperties.with("", List.of())), queue, new ClickMetrics(registry, queue));

    private static Click click(long linkId) {
        return new Click(linkId, Instant.parse("2030-01-01T23:59:59.999999999Z"),
                InetAddress.ofLiteral("192.0.2.1"), "agent-hush", "https://User@Ref.example/hush?q=hush");
    }

    private double dropped() {
        return registry.get("shortener.clicks.dropped").tag("reason", "queue_full").counter().count();
    }

    @Test
    @DisplayName("FR-37, FR-40, NFR-9, NFR-10: a queued click holds no raw personal data and stays in its day")
    void queuesReducedClicks() {
        recorder.record(click(7));
        assertThat(registry.get("shortener.click.queue.depth").gauge().value()).isEqualTo(1);
        assertThat(queue.takeBatch()).singleElement().satisfies(event -> {
            assertThat(event.linkId()).isEqualTo(7);
            assertThat(event.clickedAt()).isEqualTo("2030-01-01T23:59:59.999999Z");
            assertThat(event.referrerHost()).isEqualTo("ref.example");
            assertThat(event.toString()).doesNotContain("hush", "192.0.2.1", "User");
        });
    }

    @Test
    @DisplayName("FR-39, M-38: a full queue drops and counts new clicks, and does not grow")
    void dropsWhenFull() {
        for (int i = 1; i <= 13; i++) {
            recorder.record(click(i));
        }
        assertThat(queue.size()).isEqualTo(10);
        assertThat(dropped()).isEqualTo(3);
        assertThat(queue.takeBatch()).extracting(ClickEvent::linkId).containsExactly(1L, 2L, 3L, 4L, 5L);
        recorder.record(click(14));
        assertThat(dropped()).isEqualTo(3);
    }

    @Test
    @DisplayName("FR-39: concurrent clicks are each either queued or counted as dropped")
    void staysBoundedUnderConcurrency() {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 1_000; i++) {
                executor.submit(() -> recorder.record(click(1)));
            }
        }
        assertThat(queue.size()).isEqualTo(10);
        assertThat(dropped()).isEqualTo(990);
    }

    @Test
    @DisplayName("FR-38: waiting ends early for a full batch or a wake-up, and otherwise after the limit")
    void waitsForBatch() throws Exception {
        Instant start = Instant.now();
        queue.awaitBatch(Duration.ofMillis(50));
        assertThat(Duration.between(start, Instant.now())).isGreaterThanOrEqualTo(Duration.ofMillis(49));

        start = Instant.now();
        queue.wakeUp();
        queue.awaitBatch(LONG);
        Thread waiting = Thread.startVirtualThread(() -> {
            try {
                queue.awaitBatch(LONG);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        for (int i = 0; i < 5; i++) {
            recorder.record(click(i));
        }
        assertThat(waiting.join(LONG)).isTrue();
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(10));
    }
}
