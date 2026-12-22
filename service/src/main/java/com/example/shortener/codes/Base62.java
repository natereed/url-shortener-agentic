package com.example.shortener.codes;

/** Base62 with digits in the order 0-9, A-Z, a-z. */
public final class Base62 {

    private static final String DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    private Base62() {
    }

    public static String encode(long value) {
        if (value < 0) {
            throw new IllegalArgumentException("value must not be negative");
        }
        StringBuilder reversed = new StringBuilder();
        do {
            reversed.append(DIGITS.charAt((int) (value % 62)));
            value /= 62;
        } while (value > 0);
        return reversed.reverse().toString();
    }
}
