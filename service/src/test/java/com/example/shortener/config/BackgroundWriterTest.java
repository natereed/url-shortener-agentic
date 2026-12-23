package com.example.shortener.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

class BackgroundWriterTest {

    @Test
    @DisplayName("CR-31, NFR-13: writers drain at the same time, so they share one drain limit")
    void stopsTogether() {
        CyclicBarrier bothStopping = new CyclicBarrier(2);
        Writer first = new Writer(bothStopping);
        Writer second = new Writer(bothStopping);
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("first", Writer.class, () -> first);
            context.registerBean("second", Writer.class, () -> second);
            context.refresh();
        }
        assertThat(first.metOther).isTrue();
        assertThat(second.metOther).isTrue();
    }

    /** Can only stop while the other one is stopping too. */
    private static final class Writer implements BackgroundWriter {
        private final CyclicBarrier bothStopping;
        private volatile boolean running;
        private volatile boolean metOther;

        Writer(CyclicBarrier bothStopping) {
            this.bothStopping = bothStopping;
        }

        @Override
        public void start() {
            running = true;
        }

        @Override
        public void stop() {
            try {
                bothStopping.await(5, TimeUnit.SECONDS);
                metOther = true;
            } catch (Exception e) {
                metOther = false;
            }
            running = false;
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }
}
