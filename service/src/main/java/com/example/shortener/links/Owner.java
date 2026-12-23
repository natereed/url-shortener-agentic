package com.example.shortener.links;

import java.util.regex.Pattern;

/** The API key that owns links. The name is safe to log; the key itself is never kept. */
public record Owner(long id, String name) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,100}");

    /** Whether a value could be the name of a key at all. If not, there is no need to look it up. */
    public static boolean isName(String value) {
        return NAME.matcher(value).matches();
    }
}
