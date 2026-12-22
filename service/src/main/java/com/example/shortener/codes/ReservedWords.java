package com.example.shortener.codes;

import java.util.Locale;
import java.util.Set;

/** Words that can never be codes, because they name current or possible routes. */
public final class ReservedWords {

    private static final Set<String> WORDS = Set.of(
            "api", "actuator", "health", "metrics", "docs", "swagger-ui", "v3",
            "static", "admin", "login", "error", "webjars");

    private ReservedWords() {
    }

    public static boolean contains(String code) {
        return WORDS.contains(code.toLowerCase(Locale.ROOT));
    }
}
