package com.example.shortener.links;

import java.time.Clock;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Removes expired idempotency records. Lookups ignore them anyway, so this only saves space. */
@Component
class IdempotencyCleaner {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyCleaner.class);

    private final IdempotencyRepository repository;
    private final Clock clock;

    IdempotencyCleaner(IdempotencyRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    void clean() {
        try {
            log.info("Deleted {} expired idempotency records", repository.deleteExpired(clock.instant()));
        } catch (RuntimeException e) {
            log.warn("Could not delete expired idempotency records: {}", e.getClass().getSimpleName());
        }
    }
}
