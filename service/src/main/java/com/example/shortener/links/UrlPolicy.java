package com.example.shortener.links;

import com.example.shortener.config.ShortenerProperties;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Validates long URLs and normalizes them for the duplicate check. It works on the
 * text alone and never resolves or contacts the host.
 */
@Component
public class UrlPolicy {

    static final int MAX_LENGTH = 2048;

    private static final Pattern AUTHORITY = Pattern.compile("(\\[[^\\]]*]|[^:\\[\\]]*)(?::([0-9]*))?");
    private static final Pattern HOST_NAME =
            Pattern.compile("(?=.{1,254}$)[A-Za-z0-9_-]{1,63}(?:\\.[A-Za-z0-9_-]{1,63})*\\.?");

    private final String ownHost;

    @Autowired
    UrlPolicy(ShortenerProperties properties) {
        this(properties.publicHost());
    }

    UrlPolicy(String ownHost) {
        this.ownHost = comparableHost(ownHost);
    }

    /**
     * A valid URL. Only the host may be logged.
     *
     * @param normalized the URL without its fragment, normalized
     * @param fragment exactly as submitted, from the first '#' onwards, or empty if there is none
     */
    public record ValidUrl(String normalized, String fragment, String host) {
    }

    /** Why a URL is not acceptable. The message never quotes the URL. */
    public static class InvalidUrlException extends Exception {
        InvalidUrlException(String message) {
            super(message, null, false, false);
        }
    }

    public ValidUrl check(String url) throws InvalidUrlException {
        if (url.length() > MAX_LENGTH) {
            throw new InvalidUrlException("must be at most " + MAX_LENGTH + " characters");
        }
        if (!url.chars().allMatch(c -> c > ' ' && c < 0x7f && c != '\\')) {
            throw new InvalidUrlException(
                    "must contain only printable ASCII characters, without spaces or backslashes");
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new InvalidUrlException("must be a valid absolute URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new InvalidUrlException("must use the http or https scheme");
        }
        String authority = uri.getRawAuthority();
        if (authority == null) {
            throw new InvalidUrlException("must have a host");
        }
        if (authority.contains("@")) {
            throw new InvalidUrlException("must not contain user information");
        }
        Matcher matcher = AUTHORITY.matcher(authority);
        if (!matcher.matches()) {
            throw new InvalidUrlException("must have a valid host and port");
        }
        String host = matcher.group(1).toLowerCase(Locale.ROOT);
        checkHost(host);
        String port = checkPort(matcher.group(2));
        if (comparableHost(host).equals(ownHost)) {
            throw new InvalidUrlException("must not point to this service");
        }

        boolean defaultPort = port.isEmpty() || port.equals(scheme.equals("http") ? "80" : "443");
        int restStart = url.indexOf("://") + 3 + authority.length();
        int fragmentStart = url.indexOf('#') < 0 ? url.length() : url.indexOf('#');
        String rest = url.substring(restStart, fragmentStart);
        return new ValidUrl(scheme + "://" + host + (defaultPort ? "" : ":" + port) + rest,
                url.substring(fragmentStart), host);
    }

    private static void checkHost(String host) throws InvalidUrlException {
        if (host.isEmpty()) {
            throw new InvalidUrlException("must have a host");
        }
        if (host.contains("%")) {
            throw new InvalidUrlException("must not have a percent sign in the host");
        }
        if (host.startsWith("[")) {
            try {
                InetAddress.ofLiteral(host.substring(1, host.length() - 1));
            } catch (IllegalArgumentException e) {
                throw new InvalidUrlException("must have a valid host");
            }
            if (!host.contains(":")) {
                throw new InvalidUrlException("must have a valid host");
            }
        } else if (!HOST_NAME.matcher(host).matches()) {
            throw new InvalidUrlException("must have a valid host");
        }
    }

    /** Returns the port without leading zeros, or an empty string if there is none. */
    private static String checkPort(String port) throws InvalidUrlException {
        if (port == null || port.isEmpty()) {
            return "";
        }
        String digits = port.replaceFirst("^0+", "");
        if (digits.isEmpty() || digits.length() > 5 || Integer.parseInt(digits) > 65_535) {
            throw new InvalidUrlException("must have a valid port");
        }
        return digits;
    }

    /** Lower case, without a trailing dot, and with one spelling for each IPv6 address. */
    private static String comparableHost(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.startsWith("[")) {
            return InetAddress.ofLiteral(lower.substring(1, lower.length() - 1)).getHostAddress();
        }
        return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }
}
