package com.example.shortener.links;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.shortener.IntegrationTest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Asks the reads behind the redirect, the details and the duplicate check about the same link at the
 * same moment. It passes the time to them, because a test clock would need an application of its own.
 */
class LinkStateTest extends IntegrationTest {

    private static final Instant EXPIRY = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS);

    @Autowired
    private LinkRepository links;

    @Test
    @DisplayName("CR-6, CR-7, R-3: just before its expiry a link is active everywhere")
    void beforeExpiry() {
        String url = link(EXPIRY);
        assertState(url, EXPIRY.minus(1, ChronoUnit.MICROS), LinkState.ACTIVE);
        // Less than the database can store, so it must not be rounded up to the expiry.
        assertState(url, EXPIRY.minusNanos(1), LinkState.ACTIVE);
    }

    @Test
    @DisplayName("CR-6, CR-7, R-3: from the exact moment of its expiry a link is expired everywhere")
    void fromExpiry() {
        String url = link(EXPIRY);
        assertState(url, EXPIRY, LinkState.EXPIRED);
        assertState(url, EXPIRY.plus(1, ChronoUnit.MICROS), LinkState.EXPIRED);
    }

    @Test
    @DisplayName("CR-6: a link without an expiry stays active everywhere")
    void withoutExpiry() {
        assertState(link(null), EXPIRY.plus(36_500, ChronoUnit.DAYS), LinkState.ACTIVE);
    }

    @Test
    @DisplayName("CR-6: a deleted link is deleted everywhere, before and after its expiry")
    void deleted() {
        String url = link(EXPIRY);
        links.softDelete(owner(), code(url), Instant.now());
        assertState(url, EXPIRY.minus(1, ChronoUnit.MICROS), LinkState.DELETED);
        assertState(url, EXPIRY, LinkState.DELETED);
    }

    /** Creates a link and returns its URL, which has no fragment and so is also its normalized form. */
    private String link(Instant expiresAt) {
        String url = uniqueUrl();
        String code = newLink(ALICE, url);
        jdbc.sql("UPDATE links SET expires_at = CAST(:expires AS timestamptz) WHERE code = :code")
                .param("expires", LinkRepository.utc(expiresAt)).param("code", code).update();
        return url;
    }

    private void assertState(String url, Instant now, LinkState expected) {
        String code = code(url);
        assertThat(links.findByCode(code, now)).as("redirect at %s", now)
                .map(Link::state).contains(expected);
        assertThat(links.findOwned(owner(), code, now)).as("details at %s", now)
                .map(Link::state).contains(expected);
        assertThat(links.findActiveDuplicate(owner(), Hashes.sha256(url), "", now)).as("duplicate check at %s", now)
                .map(Link::code).isEqualTo(expected == LinkState.ACTIVE ? Optional.of(code) : Optional.empty());
    }

    private String code(String url) {
        return jdbc.sql("SELECT code FROM links WHERE url = :url").param("url", url).query(String.class).single();
    }

    private long owner() {
        return jdbc.sql("SELECT id FROM api_keys WHERE name = 'alice'").query(Long.class).single();
    }
}
