package com.example.shortener.links;

import java.time.Instant;

public record Link(
        long id, String code, String url, Instant createdAt, Instant expiresAt, Instant deletedAt) {

    public enum Status { ACTIVE, EXPIRED, DELETED }

    /** Deleted takes precedence over expired. */
    public Status status(Instant now) {
        if (deletedAt != null) {
            return Status.DELETED;
        }
        return expiresAt != null && !expiresAt.isAfter(now) ? Status.EXPIRED : Status.ACTIVE;
    }
}
