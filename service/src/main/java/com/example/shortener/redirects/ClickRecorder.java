package com.example.shortener.redirects;

/** Records clicks for analytics. It is called while the visitor waits, so it must not block. */
@FunctionalInterface
public interface ClickRecorder {

    void record(Click click);
}
