package com.example.shortener.links;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.stereotype.Component;

/**
 * Holds the visits that are not stored yet, between the redirects and the {@link VisitWriter}. Only a
 * link's latest visit matters, so there is one entry for each link, however often it is visited. No
 * visit is ever dropped to save space, because that could expire a link in use.
 */
@Component
class VisitTracker {

    /** @param since the earliest visit that is not stored, which shows how late the writer is */
    private record Waiting(Instant since, Instant latest) {
    }

    private final ConcurrentMap<Long, Waiting> waiting = new ConcurrentHashMap<>();

    /** Notes a visit without waiting for the database. */
    void record(long linkId, Instant visitedAt) {
        waiting.merge(linkId, new Waiting(visitedAt, visitedAt), (old, added) -> new Waiting(
                old.since().isBefore(visitedAt) ? old.since() : visitedAt,
                old.latest().isAfter(visitedAt) ? old.latest() : visitedAt));
    }

    List<Visit> waiting() {
        return waiting.entrySet().stream()
                .map(entry -> new Visit(entry.getKey(), entry.getValue().latest()))
                .toList();
    }

    /** Forgets a visit that was dealt with, unless the link was visited again since. */
    void remove(Visit visit) {
        waiting.computeIfPresent(visit.linkId(), (id, entry) -> entry.latest().isAfter(visit.visitedAt())
                ? new Waiting(entry.latest(), entry.latest())
                : null);
    }

    int size() {
        return waiting.size();
    }

    Optional<Instant> oldest() {
        return waiting.values().stream().map(Waiting::since).min(Instant::compareTo);
    }
}
