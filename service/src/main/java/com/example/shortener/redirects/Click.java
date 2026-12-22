package com.example.shortener.redirects;

import java.net.InetAddress;
import java.time.Instant;

/**
 * A followed link, as seen by the redirect. It holds raw personal data, so a
 * {@link ClickRecorder} must reduce it to a referrer host and a visitor hash before it
 * queues, stores or logs anything.
 *
 * @param userAgent the raw header, or null
 * @param referrer the raw header, or null
 */
public record Click(long linkId, Instant clickedAt, InetAddress clientIp, String userAgent, String referrer) {

    @Override
    public String toString() {
        return "Click[linkId=" + linkId + ", personal data redacted]";
    }
}
