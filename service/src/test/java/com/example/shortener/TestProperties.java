package com.example.shortener;

import com.example.shortener.config.ShortenerProperties;
import java.time.Duration;
import java.util.List;
import org.springframework.util.unit.DataSize;

/** Valid configuration for unit tests. */
public final class TestProperties {

    private static final String SALT = "test-salt-0123456789abcdef0123456789";

    private TestProperties() {
    }

    public static ShortenerProperties with(String apiKeys, List<String> trustedProxies) {
        return with(apiKeys, trustedProxies, SALT, new ShortenerProperties.Clicks(
                10, 5, Duration.ofSeconds(1), 3, Duration.ofMillis(1), Duration.ofSeconds(1)),
                new ShortenerProperties.Stats(4, 2, Duration.ofMillis(100), Duration.ofSeconds(1)));
    }

    public static ShortenerProperties withSalt(String salt) {
        ShortenerProperties defaults = with("", List.of());
        return with("", List.of(), salt, defaults.clicks(), defaults.stats());
    }

    public static ShortenerProperties with(ShortenerProperties.Clicks clicks) {
        return with("", List.of(), SALT, clicks, with("", List.of()).stats());
    }

    public static ShortenerProperties withOperators(String operatorKeys) {
        ShortenerProperties defaults = with("", List.of());
        return with("", operatorKeys, List.of(), SALT, defaults.clicks(), defaults.stats());
    }

    private static ShortenerProperties with(String apiKeys, List<String> trustedProxies, String salt,
            ShortenerProperties.Clicks clicks, ShortenerProperties.Stats stats) {
        return with(apiKeys, "", trustedProxies, salt, clicks, stats);
    }

    private static ShortenerProperties with(String apiKeys, String operatorKeys, List<String> trustedProxies, String salt,
            ShortenerProperties.Clicks clicks, ShortenerProperties.Stats stats) {
        Duration second = Duration.ofSeconds(1);
        return new ShortenerProperties("https://sho.rt/", salt, apiKeys,
                new ShortenerProperties.Operator(operatorKeys, Duration.ofSeconds(1)), null,
                Duration.ofHours(24), DataSize.ofKilobytes(16), trustedProxies,
                new ShortenerProperties.IdleExpiry(Duration.ofMinutes(10)),
                new ShortenerProperties.Create(second, 1), clicks, stats,
                new ShortenerProperties.RateLimit(1, 1, 1),
                new ShortenerProperties.Database("jdbc:postgresql://db/x", "user", "password", 1,
                        second, second, second, second));
    }
}
