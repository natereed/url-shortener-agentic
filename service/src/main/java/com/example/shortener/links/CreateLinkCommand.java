package com.example.shortener.links;

/**
 * The submitted values of a create request. A value that is present but not a string
 * is kept as its JSON text and marked in {@code wrongType}.
 */
public record CreateLinkCommand(Value url, Value alias, Value expiresAt) {

    public record Value(String text, boolean wrongType) {
        public static final Value ABSENT = new Value(null, false);

        boolean isAbsent() {
            return text == null;
        }
    }

    /** Identifies the request body when an idempotency key is reused. */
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
