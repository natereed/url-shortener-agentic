package com.example.shortener.security;

import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Makes the database's keys match the configured ones, before the web server starts.
 * A changed key keeps its name's links, and a name that is no longer listed is revoked.
 */
@Component
class ApiKeyProvisioner implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyProvisioner.class);

    private final ApiKeys keys;
    private final ApiKeyRepository repository;
    private final TransactionOperations transaction;
    private final Clock clock;

    ApiKeyProvisioner(ApiKeys keys, ApiKeyRepository repository, TransactionOperations transaction, Clock clock) {
        this.keys = keys;
        this.repository = repository;
        this.transaction = transaction;
        this.clock = clock;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (keys.hashesByName().isEmpty()) {
            log.warn("SHORTENER_API_KEYS is empty, so API keys are unchanged");
            return;
        }
        transaction.executeWithoutResult(status -> {
            Instant now = clock.instant();
            repository.lockProvisioning();
            int revoked = repository.revokeAllExcept(keys.hashesByName().keySet(), now);
            keys.hashesByName().forEach(repository::releaseFromOtherNames);
            keys.hashesByName().forEach((name, hash) -> repository.save(name, hash, now));
            log.info("Provisioned {} API keys and revoked {}", keys.hashesByName().size(), revoked);
        });
    }
}
