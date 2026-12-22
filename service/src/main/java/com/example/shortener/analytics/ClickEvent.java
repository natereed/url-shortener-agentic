package com.example.shortener.analytics;

import java.time.Instant;

/**
 * A click as it is queued and stored, without raw personal data.
 *
 * @param referrerHost null for a direct click
 */
record ClickEvent(long linkId, Instant clickedAt, String referrerHost, long visitorHash) {
}
