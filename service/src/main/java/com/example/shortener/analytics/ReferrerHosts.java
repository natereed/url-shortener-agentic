package com.example.shortener.analytics;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Pattern;

/** Reduces a Referer header to its host. */
final class ReferrerHosts {

    /** The width of the database column. A longer value would make its whole batch fail. */
    private static final int MAX_LENGTH = 255;
    private static final Pattern HOST = Pattern.compile("[a-z0-9.-]+|\\[[0-9a-f:.]+]");

    private ReferrerHosts() {
    }

    /** Returns the lower-case host, or null if there is no referrer or it is not a valid URL with a host. */
    static String hostOf(String referrer) {
        if (referrer == null) {
            return null;
        }
        String host;
        try {
            host = new URI(referrer).getHost();
        } catch (URISyntaxException e) {
            return null;
        }
        if (host == null || host.length() > MAX_LENGTH) {
            return null;
        }
        host = host.toLowerCase(Locale.ROOT);
        return HOST.matcher(host).matches() ? host : null;
    }
}
