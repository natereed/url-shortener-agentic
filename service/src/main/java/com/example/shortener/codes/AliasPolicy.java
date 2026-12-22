package com.example.shortener.codes;

import java.util.Optional;
import java.util.regex.Pattern;

/** The shape shared by all codes, and the extra rules for custom aliases. */
public final class AliasPolicy {

    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_-]{3,32}");

    private AliasPolicy() {
    }

    /** Whether a value could be a code at all. If not, there is no need to look it up. */
    public static boolean isCode(String value) {
        return CODE.matcher(value).matches();
    }

    /** Returns why the alias is not allowed, or empty if it is. */
    public static Optional<String> violation(String alias) {
        if (!isCode(alias)) {
            return Optional.of("must be 3 to 32 letters, digits, hyphens or underscores");
        }
        if (ReservedWords.contains(alias)) {
            return Optional.of("is a reserved word");
        }
        return Optional.empty();
    }
}
