package com.example.shortener.links;

import java.math.BigDecimal;

/**
 * The submitted values of a create request. A value that is present but not a string
 * is kept as its JSON text and marked in {@code wrongType}.
 */
public record CreateLinkCommand(Value url, Value alias, Value expiresAt, NumberValue idleExpiryDays) {

    public record Value(String text, boolean wrongType) {
        public static final Value ABSENT = new Value(null, false);

        boolean isAbsent() {
            return text == null;
        }
    }

    /** @param number null if the value is absent or has the wrong type */
    public record NumberValue(BigDecimal number, boolean wrongType) {
        public static final NumberValue ABSENT = new NumberValue(null, false);
        public static final NumberValue WRONG_TYPE = new NumberValue(null, true);

        boolean isAbsent() {
            return number == null && !wrongType;
        }
    }

    /**
     * Identifies the request body when an idempotency key is reused. It leaves out idleExpiryDays, which
     * is compared on its own, so that it still matches the records of version 1.0.
     */
    byte[] fingerprint() {
        return Hashes.sha256OfAll(
                url.text, Boolean.toString(url.wrongType),
                alias.text, Boolean.toString(alias.wrongType),
                expiresAt.text, Boolean.toString(expiresAt.wrongType));
    }

    @Override
    public String toString() {
        return "CreateLinkCommand[redacted]";
    }
}
