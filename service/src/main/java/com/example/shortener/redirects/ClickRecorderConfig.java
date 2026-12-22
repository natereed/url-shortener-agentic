package com.example.shortener.redirects;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;

@Configuration(proxyBeanMethods = false)
class ClickRecorderConfig {

    /** Used until the analytics stage defines a recorder. Any other ClickRecorder bean replaces it. */
    @Bean
    @Fallback
    ClickRecorder noOpClickRecorder() {
        return click -> { };
    }
}
