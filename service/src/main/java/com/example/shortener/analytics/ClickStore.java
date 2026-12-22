package com.example.shortener.analytics;

import java.util.List;

@FunctionalInterface
interface ClickStore {

    /** Stores all the clicks or, if it throws, none of them. */
    void insert(List<ClickEvent> clicks);
}
