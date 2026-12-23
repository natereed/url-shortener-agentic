package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.TestClock;
import com.example.shortener.TestProperties;
import com.example.shortener.config.ShortenerProperties.Clicks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class VisitWriterTest {

    private static final Instant T = Instant.parse("2030-01-01T00:00:00Z");
    private static final Duration LONG = Duration.ofSeconds(20);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final TestClock clock = new TestClock();
    private final VisitTracker tracker = new VisitTracker();
    private final List<Visit> stored = new CopyOnWriteArrayList<>();
    private VisitWriter writer;

    private VisitWriter create(Duration drainLimit, VisitStore store) {
        clock.set(T);
        writer = new VisitWriter(tracker, store, new VisitMetrics(registry, tracker, clock),
                TestProperties.with(new Clicks(10, 5, LONG, 1, LONG, drainLimit)));
        return writer;
    }

    @AfterEach
    void stop() {
        writer.stop();
    }

    private VisitStore.Result storeAll(List<Visit> visits) {
        stored.addAll(visits);
        return new VisitStore.Result(visits.stream().map(Visit::linkId).collect(Collectors.toSet()), visits.size(), 0);
    }

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }

    @Test
    @DisplayName("CR-15, CR-16, R-7: 10,000 visits to a link wait as one entry, which is the latest visit")
    void keepsLatest() {
        create(LONG, this::storeAll);
        for (int i = 0; i < 10_000; i++) {
            tracker.record(1, T.plusSeconds(i));
        }
        tracker.record(1, T);
        assertThat(tracker.waiting()).containsExactly(new Visit(1, T.plusSeconds(9_999)));
        writer.storeWaiting();
        assertThat(stored).containsExactly(new Visit(1, T.plusSeconds(9_999)));
        assertThat(tracker.size()).isZero();
        assertThat(registry.get("shortener.visits.stored").counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("CR-15: a visit that arrives while an earlier one is being stored is stored next")
    void keepsVisitsMadeMeanwhile() {
        create(LONG, visits -> {
            if (stored.isEmpty()) {
                tracker.record(1, T.plusSeconds(5));
            }
            return storeAll(visits);
        });
        tracker.record(1, T);
        writer.storeWaiting();
        assertThat(tracker.waiting()).containsExactly(new Visit(1, T.plusSeconds(5)));
        writer.storeWaiting();
        assertThat(stored).containsExactly(new Visit(1, T), new Visit(1, T.plusSeconds(5)));
    }

    @Test
    @DisplayName("CR-30, CR-50: visits outlast any number of failures, which the age of the oldest visit shows")
    void retriesWithoutLimit(CapturedOutput output) {
        List<Integer> failures = new ArrayList<>();
        create(LONG, visits -> {
            if (failures.size() < 100) {
                failures.add(1);
                throw new IllegalStateException("row value hush");
            }
            return storeAll(visits);
        });
        for (int i = 0; i < 100; i++) {
            tracker.record(1, clock.instant());
            writer.storeWaiting();
            clock.advance(Duration.ofSeconds(1));
        }
        assertThat(gauge("shortener.visits.waiting")).isEqualTo(1);
        assertThat(registry.get("shortener.visits.oldest.age").timeGauge().value(TimeUnit.SECONDS))
                .as("the link is visited all the time, but nothing was stored since the first visit").isEqualTo(100);
        writer.storeWaiting();
        assertThat(stored).containsExactly(new Visit(1, T.plusSeconds(99)));
        assertThat(registry.get("shortener.visits.oldest.age").timeGauge().value(TimeUnit.SECONDS)).isZero();
        assertThat(output.getAll()).containsOnlyOnce("Could not store visits").contains("being stored again")
                .doesNotContain("hush");
    }

    @Test
    @DisplayName("CR-30: a failing group does not hold up the others, and unhandled links are tried again")
    void groupsAreIndependent() {
        create(LONG, visits -> {
            assertThat(visits).hasSizeLessThanOrEqualTo(VisitWriter.GROUP_SIZE);
            if (visits.stream().anyMatch(visit -> visit.linkId() == 1)) {
                throw new IllegalStateException();
            }
            List<Visit> free = visits.stream().filter(visit -> visit.linkId() != 2).toList();
            return storeAll(free);
        });
        for (long id = 1; id <= 2L * VisitWriter.GROUP_SIZE + 1; id++) {
            tracker.record(id, T);
        }
        writer.storeWaiting();
        assertThat(stored).isNotEmpty();
        assertThat(tracker.size()).isEqualTo(2 * VisitWriter.GROUP_SIZE + 1 - stored.size());
        assertThat(tracker.waiting()).extracting(Visit::linkId).contains(1L, 2L);
    }

    @Test
    @DisplayName("CR-20: a visit that came too late is counted and not tried again")
    void dropsRejected() {
        create(LONG, visits -> new VisitStore.Result(Set.of(1L), 0, 1));
        tracker.record(1, T);
        writer.storeWaiting();
        assertThat(tracker.size()).isZero();
        assertThat(registry.get("shortener.visits.rejected").counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("CR-30, R-14: the thread survives a failure and stores the visits in a later round")
    void threadSurvivesFailure() throws Exception {
        CountDownLatch attempts = new CountDownLatch(2);
        create(LONG, visits -> {
            attempts.countDown();
            if (attempts.getCount() > 0) {
                throw new IllegalStateException();
            }
            return storeAll(visits);
        });
        tracker.record(1, T);
        writer.start();
        assertThat(attempts.await(LONG.toSeconds(), TimeUnit.SECONDS)).isTrue();
        writer.stop();
        assertThat(stored).containsExactly(new Visit(1, T));
    }

    @Test
    @DisplayName("CR-31: stopping stores what is waiting, and the writer can be started again")
    void drains() {
        create(LONG, this::storeAll);
        for (int round = 1; round <= 2; round++) {
            writer.start();
            tracker.record(round, T);
            writer.stop();
            assertThat(writer.isRunning()).isFalse();
            assertThat(stored).hasSize(round);
        }
    }

    @Test
    @DisplayName("CR-31: stopping gives up at the drain limit and reports how many links are affected")
    void givesUpAtLimit(CapturedOutput output) {
        CountDownLatch release = new CountDownLatch(1);
        create(Duration.ofMillis(50), visits -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException();
        });
        tracker.record(1, T);
        tracker.record(2, T);
        writer.start();
        writer.stop();
        assertThat(output.getAll()).contains("latest visits to 2 links were not stored");
    }
}
