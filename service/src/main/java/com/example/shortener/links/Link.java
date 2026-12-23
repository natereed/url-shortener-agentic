package com.example.shortener.links;

import java.time.Instant;

/** A link as it was read, with its state at the time given to the query. */
public record Link(long id, String code, String url, Instant createdAt, Instant expiresAt, LinkState state) {
}
