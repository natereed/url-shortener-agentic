package com.example.shortener.config;

import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;

/**
 * Writes to the database what redirects left in memory. All writers stop after the web server, and at
 * the same time, so that together they need no longer than one drain limit.
 */
public interface BackgroundWriter extends SmartLifecycle {

    /** Higher phases stop first, so no request can add anything once the writers stop. */
    @Override
    default int getPhase() {
        return WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE - 1024;
    }

    /** Returns at once. Spring stops the components of a phase one by one, but waits for all of them together. */
    @Override
    default void stop(Runnable callback) {
        Thread.ofPlatform().name("stop-" + getClass().getSimpleName()).start(() -> {
            try {
                stop();
            } finally {
                callback.run();
            }
        });
    }
}
