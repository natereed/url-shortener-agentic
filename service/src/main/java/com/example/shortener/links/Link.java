package com.example.shortener.links;

import java.time.Instant;

/**
 * A link as it was read, with its state at the time given to the query.
 *
 * @param expiresAt the fixed expiry, or null
 * @param idleExpiryDays null if the link never expires through lack of use
 * @param idleExpiresAt when the link expires if it is not visited again; null without idle expiry
 */
public record Link(long id, String code, String url, Instant createdAt, Instant expiresAt,
        Integer idleExpiryDays, Instant idleExpiresAt, LinkState state) {
}
