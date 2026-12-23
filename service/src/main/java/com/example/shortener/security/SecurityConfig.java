package com.example.shortener.security;

import com.example.shortener.api.BodyLimitFilter;
import com.example.shortener.api.Problem;
import com.example.shortener.api.ProblemType;
import com.example.shortener.config.ShortenerProperties;
import com.example.shortener.ratelimit.ApiKeyLimitFilter;
import com.example.shortener.ratelimit.RedirectLimitFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.firewall.HttpFirewall;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.firewall.StrictHttpFirewall;

@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    /**
     * Operator operations: authenticate, then read the body. Comes first, because the management chain
     * claims every path under /api/v1. It has no rate limit, so that a flood cannot hold up a block.
     */
    @Bean
    @Order(1)
    SecurityFilterChain operatorChain(HttpSecurity http, OperatorKeys keys, ShortenerProperties properties)
            throws Exception {
        return stateless(http, (request, response, exception) -> OperatorKeyFilter.refuse(request, response))
                .securityMatcher("/api/v1/operator/**")
                .addFilterBefore(new OperatorKeyFilter(keys), AnonymousAuthenticationFilter.class)
                .addFilterBefore(new BodyLimitFilter((int) properties.requestBodyLimit().toBytes()),
                        AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
                .build();
    }

    /** Management operations: authenticate, then limit the key's rate, then read the body. */
    @Bean
    @Order(2)
    SecurityFilterChain managementChain(HttpSecurity http, ApiKeyRepository keys, ApiKeyLimitFilter limit,
            ShortenerProperties properties) throws Exception {
        return stateless(http, respondWith(ProblemType.UNAUTHORIZED))
                .securityMatcher("/api/v1/**")
                .addFilterBefore(new ApiKeyFilter(keys), AnonymousAuthenticationFilter.class)
                .addFilterBefore(limit, AnonymousAuthenticationFilter.class)
                .addFilterBefore(new BodyLimitFilter((int) properties.requestBodyLimit().toBytes()),
                        AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
                .build();
    }

    /** Everything else is public, except that only two Actuator endpoints exist for callers. */
    @Bean
    @Order(3)
    SecurityFilterChain publicChain(HttpSecurity http, RedirectLimitFilter limit) throws Exception {
        return stateless(http, respondWith(ProblemType.NOT_FOUND))
                .addFilterBefore(limit, AuthorizationFilter.class)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/actuator/health", "/actuator/health/liveness",
                                "/actuator/health/readiness", "/actuator/prometheus").permitAll()
                        .requestMatchers("/actuator/*/**").denyAll()
                        .anyRequest().permitAll())
                .build();
    }

    private static HttpSecurity stateless(HttpSecurity http, AuthenticationEntryPoint entryPoint) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable) // No cookies are used.
                .logout(AbstractHttpConfigurer::disable) // It would take over the code "logout".
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(entryPoint));
    }

    private static AuthenticationEntryPoint respondWith(ProblemType type) {
        return (request, response, exception) -> Problem.of(type).write(request, response);
    }

    /**
     * Lets through characters that are odd but harmless, so that they get the usual 404 and
     * 405. Security rules and controllers match paths in the same way, so these cannot
     * lead them to different conclusions. Path tricks such as "//" and "%2F" stay blocked.
     */
    @Bean
    HttpFirewall httpFirewall() {
        StrictHttpFirewall firewall = new StrictHttpFirewall();
        firewall.setAllowSemicolon(true);
        firewall.setAllowUrlEncodedPercent(true);
        firewall.setAllowUrlEncodedCarriageReturn(true);
        firewall.setAllowUrlEncodedLineFeed(true);
        firewall.setAllowUrlEncodedLineSeparator(true);
        firewall.setAllowUrlEncodedParagraphSeparator(true);
        firewall.setUnsafeAllowAnyHttpMethod(true);
        return firewall;
    }

    @Bean
    RequestRejectedHandler requestRejectedHandler() {
        return (request, response, exception) ->
                Problem.of(ProblemType.MALFORMED_REQUEST).write(request, response);
    }
}
