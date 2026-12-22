package com.example.shortener;

import com.example.shortener.config.ShortenerProperties;
import java.time.Duration;
import java.util.List;
import org.springframework.util.unit.DataSize;

/** Valid configuration for unit tests. */
public final class TestProperties {

    private TestProperties() {
    }

    public static ShortenerProperties with(String apiKeys, List<String> trustedProxies) {
        Duration second = Duration.ofSeconds(1);
        return new ShortenerProperties("https://sho.rt/", "test-salt-0123456789abcdef0123456789", apiKeys, null,
                Duration.ofHours(24), DataSize.ofKilobytes(16), trustedProxies,
                new ShortenerProperties.Create(second, 1),
                new ShortenerProperties.RateLimit(1, 1, 1),
                new ShortenerProperties.Database("jdbc:postgresql://db/x", "user", "password", 1,
                        second, second, second, second));
    }
}
