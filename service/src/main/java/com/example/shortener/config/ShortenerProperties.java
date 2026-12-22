package com.example.shortener.config;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * The service's configuration. The constructors check it at startup by hand rather
 * than with Bean Validation, whose failure report would print rejected secrets.
 */
@ConfigurationProperties("shortener")
public record ShortenerProperties(
        String publicBaseUrl,
        String visitorHashSalt,
        String apiKeys,
        Duration defaultLinkExpiry,
        Duration idempotencyRetention,
        DataSize requestBodyLimit,
        List<String> trustedProxies,
        Create create,
        RateLimit rateLimit,
        Database database) {

    private static final int MIN_SALT_LENGTH = 32;

    public ShortenerProperties {
        publicBaseUrl = checkBaseUrl(required(publicBaseUrl, "SHORTENER_PUBLIC_BASE_URL"));
        required(visitorHashSalt, "SHORTENER_VISITOR_HASH_SALT");
        require(visitorHashSalt.length() >= MIN_SALT_LENGTH,
                "SHORTENER_VISITOR_HASH_SALT must have at least " + MIN_SALT_LENGTH + " characters");
        apiKeys = apiKeys == null ? "" : apiKeys;
        require(defaultLinkExpiry == null || defaultLinkExpiry.isPositive(), "default-link-expiry must be positive");
        positive(idempotencyRetention, "idempotency-retention");
        require(requestBodyLimit != null && requestBodyLimit.toBytes() > 0, "request-body-limit must be positive");
        trustedProxies = trustedProxies == null ? List.of() : List.copyOf(trustedProxies);
        require(create != null && rateLimit != null && database != null, "shortener configuration is incomplete");
    }

    public record Create(Duration transactionTimeout, int maxConcurrent) {
        public Create {
            wholeSeconds(transactionTimeout, "create.transaction-timeout");
            require(maxConcurrent > 0, "create.max-concurrent must be positive");
        }
    }

    public record RateLimit(int apiKeyPerMinute, int redirectPerMinute, int maxClientBuckets) {
        public RateLimit {
            require(apiKeyPerMinute > 0 && redirectPerMinute > 0 && maxClientBuckets > 0,
                    "rate-limit values must be positive");
        }
    }

    public record Database(
            String url,
            String username,
            String password,
            int poolSize,
            Duration poolTimeout,
            Duration connectTimeout,
            Duration socketTimeout,
            Duration queryTimeout) {
        public Database {
            required(url, "SHORTENER_DB_URL");
            required(username, "SHORTENER_DB_USERNAME");
            required(password, "SHORTENER_DB_PASSWORD");
            require(poolSize > 0, "database.pool-size must be positive");
            positive(poolTimeout, "database.pool-timeout");
            wholeSeconds(connectTimeout, "database.connect-timeout");
            wholeSeconds(socketTimeout, "database.socket-timeout");
            wholeSeconds(queryTimeout, "database.query-timeout");
        }

        @Override
        public String toString() {
            return "Database[redacted]";
        }
    }

    @Override
    public String toString() {
        return "ShortenerProperties[publicBaseUrl=" + publicBaseUrl + ", secrets redacted]";
    }

    /** The host visitors use to reach this service. */
    public String publicHost() {
        return URI.create(publicBaseUrl).getHost();
    }

    private static String checkBaseUrl(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("SHORTENER_PUBLIC_BASE_URL is not a valid URL");
        }
        require(("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                        && uri.getHost() != null && uri.getUserInfo() == null
                        && uri.getQuery() == null && uri.getFragment() == null,
                "SHORTENER_PUBLIC_BASE_URL must be an http or https URL with a host and no user, query or fragment");
        return value.replaceAll("/+$", "");
    }

    private static String required(String value, String variable) {
        require(value != null && !value.isBlank(), variable + " must be set");
        return value;
    }

    private static void positive(Duration value, String name) {
        require(value != null && value.isPositive(), name + " must be positive");
    }

    /** For settings that JDBC only accepts in seconds, where a fraction would round to "no timeout". */
    private static void wholeSeconds(Duration value, String name) {
        require(value != null && value.toSeconds() >= 1, name + " must be at least one second");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
