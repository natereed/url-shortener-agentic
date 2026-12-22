package com.example.shortener.api;

import java.util.UUID;
import java.util.regex.Pattern;

final class RequestIds {

    static final String HEADER = "X-Request-Id";

    private static final Pattern ACCEPTED = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private RequestIds() {
    }

    /** Keeps the caller's id if it is short and safe to log, and otherwise generates one. */
    static String choose(String submitted) {
        return submitted != null && ACCEPTED.matcher(submitted).matches()
                ? submitted : UUID.randomUUID().toString();
    }
}
