package com.example.shortener.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Turns exceptions from later filters, such as a database failure during authentication,
 * into problem details. It runs just inside the HTTP metrics filter, so the metric has
 * the right status.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class FilterProblemFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException {
        try {
            chain.doFilter(request, response);
        } catch (Exception e) {
            Problems.from(e).write(request, response);
        }
    }
}
