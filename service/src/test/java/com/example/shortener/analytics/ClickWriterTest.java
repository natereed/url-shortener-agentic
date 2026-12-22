package com.example.shortener.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.TestProperties;
import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.config.ShortenerProperties.Clicks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

@ExtendWith(OutputCaptureExtension.class)
class ClickWriterTest {

    private static final Duration NEVER = Duration.ofHours(1);
    private static final Duration SOON = Duration.ofMillis(20);
    private static final Duration LONG = Duration.ofSeconds(20);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final List<List<ClickEvent>> stored = new CopyOnWriteArrayList<>();
    private ClickQueue queue;
    private ClickWriter writer;

    /** Queues hold 100 clicks, and batches 5. */
    private void create(Duration flushInterval, Duration drainLimit, ClickStore store) {
        ShortenerProperties properties = TestProperties.with(
                new Clicks(100, 5, flushInterval, 3, Duration.ofMillis(1), drainLimit));
        queue = new ClickQueue(properties);
        writer = new ClickWriter(queue, store, new ClickMetrics(registry, queue), properties);
    }

    @AfterEach
    void stopWriter() {
        writer.stop();
    }

    private void add(int clicks) {
        for (int i = 0; i < clicks; i++) {
            assertThat(queue.offer(new ClickEvent(i, Instant.EPOCH, null, i))).isTrue();
        }
    }

    private double written() {
        return registry.get("shortener.clicks.written").counter().count();
    }

    private double dropped(String reason) {
        return registry.get("shortener.clicks.dropped").tag("reason", reason).counter().count();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        Instant deadline = Instant.now().plus(LONG);
        while (!condition.getAsBoolean()) {
            assertThat(Instant.now()).as("timed out").isBefore(deadline);
            Thread.sleep(5);
        }
    }

    @Test
    @DisplayName("FR-38: full batches are written at once, and the rest after the flush interval")
    void writesBatches() throws Exception {
        create(NEVER, LONG, stored::add);
        writer.start();
        add(5);
        await(() -> written() == 5);
        assertThat(stored).singleElement().satisfies(batch -> assertThat(batch).hasSize(5));
        add(2);
        Thread.sleep(50);
        assertThat(written()).isEqualTo(5);
        writer.stop();

        create(SOON, LONG, stored::add);
        writer.start();
        add(2);
        await(() -> stored.stream().mapToInt(List::size).sum() == 9);
        assertThat(dropped("insert_failed")).isZero();
    }

    @Test
    @DisplayName("NFR-14: a failed batch is retried and counted once")
    void retries() throws Exception {
        CountDownLatch failures = new CountDownLatch(2);
        create(SOON, LONG, batch -> {
            if (failures.getCount() > 0) {
                failures.countDown();
                throw new IllegalStateException();
            }
            stored.add(batch);
        });
        writer.start();
        add(1);
        await(() -> written() == 1);
        assertThat(stored).hasSize(1);
        assertThat(dropped("insert_failed")).isZero();
    }

    @Test
    @DisplayName("NFR-14, M-55: a batch that keeps failing is dropped, counted and logged without values")
    void dropsFailingBatch(CapturedOutput output) throws Exception {
        List<Long> attempts = new CopyOnWriteArrayList<>();
        create(NEVER, LONG, batch -> {
            if (attempts.size() < 3) {
                attempts.add(batch.getFirst().linkId());
                throw new IllegalStateException("row value hush");
            }
            stored.add(batch);
        });
        writer.start();
        add(10);
        await(() -> written() == 5);
        assertThat(attempts).hasSize(3);
        assertThat(dropped("insert_failed")).isEqualTo(5);
        assertThat(output.getAll()).contains("Dropped 5 clicks", "IllegalStateException").doesNotContain("hush");
    }

    @Test
    @DisplayName("NFR-13: stopping writes everything that is queued, without waiting for the flush interval")
    void drains() {
        create(NEVER, LONG, stored::add);
        writer.start();
        assertThat(writer.isRunning()).isTrue();
        add(12);
        writer.stop();
        assertThat(writer.isRunning()).isFalse();
        assertThat(queue.size()).isZero();
        assertThat(written()).isEqualTo(12);
        assertThat(dropped("shutdown")).isZero();
    }

    @Test
    @DisplayName("NFR-13: at the shutdown limit the remaining clicks are counted once and logged")
    void givesUpAtLimit(CapturedOutput output) throws Exception {
        CountDownLatch inserting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        create(NEVER, Duration.ofMillis(100), batch -> {
            inserting.countDown();
            // Ignores the interrupt, like a driver that is waiting for the database.
            boolean released = false;
            while (!released) {
                try {
                    released = release.await(LONG.toSeconds(), TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    // Keep waiting.
                }
            }
            finished.countDown();
        });
        writer.start();
        add(12);
        assertThat(inserting.await(LONG.toSeconds(), TimeUnit.SECONDS)).isTrue();
        writer.stop();
        assertThat(dropped("shutdown")).isEqualTo(12);
        assertThat(output.getAll()).contains("Dropped 12 clicks");

        release.countDown();
        assertThat(finished.await(LONG.toSeconds(), TimeUnit.SECONDS)).isTrue();
        Thread.sleep(50);
        assertThat(written()).isZero();
        assertThat(dropped("shutdown")).isEqualTo(12);
    }

    @Test
    @DisplayName("NFR-13: the writer stops after the web server, and can be started again")
    void lifecycle() throws Exception {
        create(SOON, LONG, stored::add);
        assertThat(writer.getPhase()).isLessThan(WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE)
                .isLessThan(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE);
        writer.start();
        writer.stop();
        writer.start();
        add(1);
        await(() -> written() == 1);
    }
}
