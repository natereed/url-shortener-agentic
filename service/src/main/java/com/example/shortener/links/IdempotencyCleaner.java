package com.example.shortener.links;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Removes expired idempotency records. Lookups ignore them anyway, so this only saves space. */
@Component
class IdempotencyCleaner {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyCleaner.class);

    /** Small enough that one batch finishes well within the query timeout. */
    static final int BATCH_SIZE = 1_000;

    private final IdempotencyRepository repository;
    private final Clock clock;

    IdempotencyCleaner(IdempotencyRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /** Each batch commits on its own, so a failure keeps the progress made before it. */
    @Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    void clean() {
        Instant now = clock.instant();
        long total = 0;
        try {
            int deleted;
            do {
                deleted = repository.deleteExpired(now, BATCH_SIZE);
                total += deleted;
            } while (deleted > 0);
            log.info("Deleted {} expired idempotency records", total);
        } catch (RuntimeException e) {
            log.warn("Could not delete expired idempotency records after deleting {}: {}", total,
                    e.getClass().getSimpleName());
        }
    }
}
