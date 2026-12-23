package com.example.shortener.links;

/** A request that is well-formed but cannot be carried out. */
public class LinkException extends RuntimeException {

    public enum Reason {
        NOT_FOUND, KEY_NOT_FOUND, GONE, ALIAS_TAKEN, IDEMPOTENCY_IN_PROGRESS, IDEMPOTENCY_KEY_REUSED, BUSY
    }

    private final Reason reason;

    public LinkException(Reason reason) {
        // These are expected outcomes, so no stack trace is recorded.
        super(reason.name(), null, false, false);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
