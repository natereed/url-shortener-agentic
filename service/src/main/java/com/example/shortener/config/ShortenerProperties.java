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
        Operator operator,
        Duration defaultLinkExpiry,
        Duration idempotencyRetention,
        DataSize requestBodyLimit,
        List<String> trustedProxies,
        IdleExpiry idleExpiry,
        Create create,
        Clicks clicks,
        Stats stats,
        RateLimit rateLimit,
        Database database) {

    private static final int MIN_SALT_LENGTH = 32;

    public ShortenerProperties {
        publicBaseUrl = checkBaseUrl(required(publicBaseUrl, "SHORTENER_PUBLIC_BASE_URL"));
        required(visitorHashSalt, "SHORTENER_VISITOR_HASH_SALT");
        require(visitorHashSalt.length() >= MIN_SALT_LENGTH,
                "SHORTENER_VISITOR_HASH_SALT must have at least " + MIN_SALT_LENGTH + " characters");
        apiKeys = apiKeys == null ? "" : apiKeys;
        operator = operator == null ? new Operator(null, null) : operator;
        require(defaultLinkExpiry == null || defaultLinkExpiry.isPositive(), "default-link-expiry must be positive");
        positive(idempotencyRetention, "idempotency-retention");
        require(requestBodyLimit != null && requestBodyLimit.toBytes() > 0, "request-body-limit must be positive");
        trustedProxies = trustedProxies == null ? List.of() : List.copyOf(trustedProxies);
        // An empty value leaves out the whole group. This way its own check names the setting.
        idleExpiry = idleExpiry == null ? new IdleExpiry(null) : idleExpiry;
        require(create != null && clicks != null && stats != null && rateLimit != null && database != null,
                "shortener configuration is incomplete");
    }

    /**
     * @param keys the operators' name:key entries; empty means that nobody can block or unblock
     * @param unblockTimeout how long unblocking an API key may take, idle links included
     */
    public record Operator(String keys, Duration unblockTimeout) {
        public Operator {
            keys = keys == null ? "" : keys;
            wholeSeconds(unblockTimeout, "operator.unblock-timeout (SHORTENER_OPERATOR_UNBLOCK_TIMEOUT)");
        }

        @Override
        public String toString() {
            return "Operator[redacted]";
        }
    }

    /** @param gracePeriod how long a link still works after its idle deadline, while visits are being stored */
    public record IdleExpiry(Duration gracePeriod) {
        private static final Duration MIN = Duration.ofMinutes(1);
        private static final Duration MAX = Duration.ofDays(30);

        public IdleExpiry {
            require(gracePeriod != null && gracePeriod.compareTo(MIN) >= 0 && gracePeriod.compareTo(MAX) <= 0,
                    "idle-expiry.grace-period (SHORTENER_IDLE_EXPIRY_GRACE_PERIOD) must be from 1 minute to 30 days, "
                            + "with a unit, such as 10m");
        }
    }

    public record Create(Duration transactionTimeout, int maxConcurrent) {
        public Create {
            wholeSeconds(transactionTimeout, "create.transaction-timeout");
            require(maxConcurrent > 0, "create.max-concurrent must be positive");
        }
    }

    /** @param drainLimit how long shutdown waits for queued clicks, and for visits, to be written */
    public record Clicks(int queueCapacity, int batchSize, Duration flushInterval, int insertAttempts,
            Duration retryDelay, Duration drainLimit) {
        public Clicks {
            require(queueCapacity > 0, "clicks.queue-capacity must be positive");
            require(batchSize > 0 && batchSize <= queueCapacity,
                    "clicks.batch-size must be positive and at most clicks.queue-capacity");
            positive(flushInterval, "clicks.flush-interval");
            require(insertAttempts > 0, "clicks.insert-attempts must be positive");
            positive(retryDelay, "clicks.retry-delay");
            positive(drainLimit, "clicks.drain-limit");
        }
    }

    /** @param queryTimeout the limit for all the queries of one request together */
    public record Stats(int maxConcurrent, int maxConcurrentPerKey, Duration permitTimeout, Duration queryTimeout) {
        public Stats {
            require(maxConcurrent > 0 && maxConcurrentPerKey > 0, "stats concurrency limits must be positive");
            positive(permitTimeout, "stats.permit-timeout");
            wholeSeconds(queryTimeout, "stats.query-timeout");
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
