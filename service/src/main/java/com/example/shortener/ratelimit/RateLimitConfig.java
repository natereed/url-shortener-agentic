package com.example.shortener.ratelimit;

import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.security.ClientIpResolver;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.Filter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class RateLimitConfig {

    @Bean
    ApiKeyLimitFilter apiKeyLimitFilter(ShortenerProperties properties, MeterRegistry metrics) {
        // The keys are configured, so their buckets need no bound.
        return new ApiKeyLimitFilter(new RateLimiter("api_key", properties.rateLimit().apiKeyPerMinute(),
                Integer.MAX_VALUE, System::nanoTime, metrics));
    }

    @Bean
    RedirectLimitFilter redirectLimitFilter(ShortenerProperties properties, ClientIpResolver clientIps,
            MeterRegistry metrics) {
        return new RedirectLimitFilter(new RateLimiter("redirect", properties.rateLimit().redirectPerMinute(),
                properties.rateLimit().maxClientBuckets(), System::nanoTime, metrics), clientIps);
    }

    // The security chains run these filters, so the web server must not run them as well.

    @Bean
    FilterRegistrationBean<ApiKeyLimitFilter> apiKeyLimitRegistration(ApiKeyLimitFilter filter) {
        return disabled(filter);
    }

    @Bean
    FilterRegistrationBean<RedirectLimitFilter> redirectLimitRegistration(RedirectLimitFilter filter) {
        return disabled(filter);
    }

    private static <T extends Filter> FilterRegistrationBean<T> disabled(T filter) {
        FilterRegistrationBean<T> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }
}
